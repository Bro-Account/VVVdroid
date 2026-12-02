package com.vvvdroid.app

import android.app.Activity
import android.os.StatFs
import android.util.Log
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * The cataloging engine (0.8-dev round): scans a folder tree into a new
 * volume of an existing catalog, with the desktop's CatalogVolume semantics
 * (see `local\VVVdroid-NOTES.md` §3.2):
 *
 * - the whole scan is one write transaction on the flipped (read-write)
 *   attachment, committed at the end;
 * - ids come from the catalog's generators, never MAX+1;
 * - each folder is a PATHS row (name = last path component, FATHER_ID of
 *   its parent) plus its own FILES row (no extension, size 0, the folder's
 *   mtime, PATH_ID of the parent, PATH_FILE_ID of its own PATHS row);
 * - each file is a FILES row with name, extension (blank when longer than
 *   30 chars), size and mtime; symlinks are stored with size 0 and never
 *   followed;
 * - the volume row records the folder path, the scan time and, on schema-25
 *   catalogs, a total/free space snapshot;
 * - index statistics are refreshed through SP_SET_STATISTICS_TABLE when
 *   the catalog has that procedure, and the header's read-only flag is
 *   restored afterwards whatever happened.
 *
 * Safety: the RO→RW flip needs exclusive access — the caller must run this
 * on [CatalogDb.dispatcher] and must guarantee that this process holds no
 * other attachment to the catalog. Cross-process protection does not exist
 * (the flock PLT stub is a no-op on Android), so a scan assumes it is the
 * only writer; the future UI must say so before starting one.
 */
object CatalogScanner {

    class ScanCancelledException : Exception("scan cancelled")

    data class ScanResult(
        val volumeId: Long,
        val volumeName: String,
        val addedFolders: Int,
        val addedFiles: Int,
    )

    /** Generators are non-transactional, so ids are taken in blocks: one
     *  GEN_ID round trip per [ID_BLOCK] rows instead of per row. */
    private const val ID_BLOCK = 256

    /** Desktop rule: an extension longer than this is a meaningless
     *  temporary-file suffix and is dropped. */
    private const val MAX_EXTENSION = 30

    private val timeFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
        .withZone(ZoneId.systemDefault())

    private fun formatTime(millis: Long): String =
        timeFormat.format(Instant.ofEpochMilli(millis))

    private fun extensionOf(file: File): String {
        val name = file.name
        val dot = name.lastIndexOf('.')
        if (dot < 0 || dot == name.length - 1) return ""
        val ext = name.substring(dot + 1)
        return if (ext.length > MAX_EXTENSION) "" else ext
    }

    /** Block-allocating source of generator-backed ids (never MAX+1).
     *  GEN_ID(g, N) returns the value AFTER adding N, so the usable block
     *  is [end-N+1 .. end]; starting at end-N would re-issue an id the
     *  generator already handed out (caught as a PK violation by the
     *  catalog's constraints, aborting the scan with a rollback). */
    private class IdSource(private val handle: Long, private val generator: String) {
        private var next = 0L
        private var end = -1L

        fun get(): Long {
            if (next > end) {
                end = CatalogDb.queryHandle(
                    handle,
                    "SELECT CAST(GEN_ID($generator, $ID_BLOCK) AS VARCHAR(20)) FROM RDB\$DATABASE"
                ).first()[0]!!.toLong()
                next = end - ID_BLOCK + 1
            }
            return next++
        }
    }

    /**
     * Scans [folderPath] into a new volume named [volumeName] of the catalog
     * at [catalogPath]. Throws on any failure (nothing is committed then);
     * the read-only flag is restored in every case. [isCancelled] is polled
     * per entry and aborts with [ScanCancelledException] (rolled back).
     */
    fun catalogVolume(
        fbHome: String,
        catalogPath: String,
        folderPath: String,
        volumeName: String,
        isCancelled: () -> Boolean = { false },
        onProgress: (folder: String, folders: Int, files: Int) -> Unit = { _, _, _ -> },
    ): ScanResult {
        val root = File(folderPath)
        if (!root.isDirectory) throw IllegalArgumentException("not a folder: $folderPath")

        var result: ScanResult? = null
        var failure: Throwable? = null
        val handle = CatalogDb.openCatalog(catalogPath, fbHome, CatalogDb.ATTACH_READ_WRITE)
        try {
            CatalogDb.initializationError(handle)?.let { throw IllegalStateException(it) }
            CatalogDb.beginWrite(handle)
            val counters = intArrayOf(0, 0) // folders, files
            try {
                val version = CatalogDb.dbVersion(handle).trim().toIntOrNull() ?: 0
                val volumeId = IdSource(handle, "GEN_VOLUMES_ID").get()
                insertVolumeRow(handle, version, volumeId, volumeName, folderPath)

                // the volume's synthetic root row: name = last component of
                // the root path (empty for drive roots), no parent
                val paths = IdSource(handle, "GEN_PATHS_ID")
                val files = IdSource(handle, "GEN_FILES_ID")
                val rootId = paths.get()
                CatalogDb.executeUpdate(
                    handle,
                    "INSERT INTO PATHS (PATH_ID, VOLUME_ID, PATH_NAME, FATHER_ID) " +
                            "VALUES (?, ?, ?, NULL)",
                    arrayOf(rootId.toString(), volumeId.toString(), root.name),
                    "iis",
                )

                // row statements prepared once, re-executed per entry
                val subfolderStmt = CatalogDb.prepareUpdate(
                    handle,
                    "INSERT INTO PATHS (PATH_ID, VOLUME_ID, PATH_NAME, FATHER_ID) " +
                            "VALUES (?, ?, ?, ?)",
                    "iisi",
                )
                val fileStmt = CatalogDb.prepareUpdate(
                    handle,
                    "INSERT INTO FILES (FILE_ID, FILE_DATETIME, FILE_NAME, FILE_EXT, " +
                            "FILE_SIZE, PATH_FILE_ID, PATH_ID) " +
                            "VALUES (?, ?, ?, ?, ?, NULL, ?)",
                    "itssii",
                )
                val folderRowStmt = CatalogDb.prepareUpdate(
                    handle,
                    "INSERT INTO FILES (FILE_ID, FILE_DATETIME, FILE_NAME, FILE_EXT, " +
                            "FILE_SIZE, PATH_FILE_ID, PATH_ID) " +
                            "VALUES (?, ?, ?, ?, ?, ?, ?)",
                    "itssiii",
                )
                walk(
                    handle, root, volumeId, rootId, paths, files,
                    subfolderStmt, fileStmt, folderRowStmt,
                    counters, isCancelled, onProgress,
                )
                refreshStatistics(handle)
                CatalogDb.commitWrite(handle)
                result = ScanResult(volumeId, volumeName, counters[0], counters[1])
            } catch (e: Throwable) {
                try { CatalogDb.rollbackWrite(handle) } catch (_: Throwable) { }
                throw e
            }
        } catch (e: Throwable) {
            failure = e
        } finally {
            try {
                CatalogDb.closeCatalog(handle)
            } catch (e: Throwable) {
                if (failure == null) failure = e
            }
        }

        // the catalog must return to the read-only storage format whatever
        // happened — committed, rolled back or crashed
        try {
            restoreReadOnly(fbHome, catalogPath)
        } catch (e: Throwable) {
            if (failure == null) failure = e
        }
        failure?.let { throw it }
        return result!!
    }

    private fun walk(
        handle: Long,
        folder: File,
        volumeId: Long,
        folderId: Long,
        paths: IdSource,
        files: IdSource,
        subfolderStmt: Int,
        fileStmt: Int,
        folderRowStmt: Int,
        counters: IntArray,
        isCancelled: () -> Boolean,
        onProgress: (String, Int, Int) -> Unit,
    ) {
        if (isCancelled()) throw ScanCancelledException()
        onProgress(folder.path, counters[0], counters[1])

        // single pass, mirroring the desktop's wxDIR_FILES-then-wxDIR_DIRS
        // order: files (and symlinked folders, stored as files) first, then
        // the real subfolders are walked depth-first
        val children = folder.listFiles() ?: return // unreadable = empty
        val subfolders = ArrayList<File>(8)
        for (child in children) {
            if (isCancelled()) throw ScanCancelledException()
            val isLink = Files.isSymbolicLink(child.toPath())
            if (!isLink && child.isDirectory) {
                subfolders.add(child)
                continue
            }
            counters[1]++
            CatalogDb.executePrepared(
                handle, fileStmt,
                arrayOf(
                    files.get().toString(),
                    formatTime(child.lastModified()),
                    child.name,
                    extensionOf(child),
                    (if (isLink) 0L else child.length()).toString(),
                    folderId.toString(),
                ),
            )
        }

        for (sub in subfolders) {
            if (isCancelled()) throw ScanCancelledException()
            val subId = paths.get()
            counters[0]++
            // the subfolder's PATHS row ...
            CatalogDb.executePrepared(
                handle, subfolderStmt,
                arrayOf(subId.toString(), volumeId.toString(), sub.name, folderId.toString()),
            )
            // ... and its own FILES row: no extension, size 0, the folder's
            // mtime, hanging under the parent's path id, pointing at its own
            CatalogDb.executePrepared(
                handle, folderRowStmt,
                arrayOf(
                    files.get().toString(),
                    formatTime(sub.lastModified()),
                    sub.name,
                    "",
                    "0",
                    subId.toString(),
                    folderId.toString(),
                ),
            )
            walk(
                handle, sub, volumeId, subId, paths, files,
                subfolderStmt, fileStmt, folderRowStmt,
                counters, isCancelled, onProgress,
            )
        }
    }

    private fun insertVolumeRow(
        handle: Long,
        version: Int,
        volumeId: Long,
        name: String,
        physicalPath: String,
    ) {
        // schema 25 added TOTAL_SPACE/FREE_SPACE; older catalogs lack the
        // columns, so the snapshot is only written for them
        var total: Long? = null
        var free: Long? = null
        if (version >= 25) {
            try {
                val stat = StatFs(physicalPath)
                val t = stat.totalBytes
                val f = stat.availableBytes
                if (t > 0 && f >= 0) {
                    total = t
                    free = f
                }
            } catch (_: Throwable) {
            }
        }
        val now = formatTime(System.currentTimeMillis())
        if (total != null && free != null) {
            CatalogDb.executeUpdate(
                handle,
                "INSERT INTO VOLUMES (VOLUME_ID, VOLUME_NAME, PHYSICAL_PATH, " +
                        "CATALOG_DATE, TOTAL_SPACE, FREE_SPACE) VALUES (?, ?, ?, ?, ?, ?)",
                arrayOf(
                    volumeId.toString(), name, physicalPath, now,
                    total.toString(), free.toString(),
                ),
                "isstii",
            )
        } else {
            CatalogDb.executeUpdate(
                handle,
                "INSERT INTO VOLUMES (VOLUME_ID, VOLUME_NAME, PHYSICAL_PATH, " +
                        "CATALOG_DATE) VALUES (?, ?, ?, ?)",
                arrayOf(volumeId.toString(), name, physicalPath, now),
                "isst",
            )
        }
    }

    /** Desktop parity: recompute index statistics after a mass change
     *  (CFirebirdDB::UpdateStatistics, usPhysical). Very old catalogs may
     *  predate the procedure; the scan is fine without it. */
    private fun refreshStatistics(handle: Long) {
        val hasSp = CatalogDb.queryHandle(
            handle,
            "SELECT CAST(COUNT(*) AS VARCHAR(20)) FROM RDB\$PROCEDURES " +
                    "WHERE RDB\$PROCEDURE_NAME = 'SP_SET_STATISTICS_TABLE'"
        ).first()[0]!!.toLong() > 0
        if (!hasSp) return
        for (table in listOf("VOLUMES", "PATHS", "FILES", "FILES_AUDIO_METADATA")) {
            CatalogDb.executeUpdate(
                handle,
                "EXECUTE PROCEDURE SP_SET_STATISTICS_TABLE(?)",
                arrayOf(table),
                "s",
            )
        }
    }

    private fun restoreReadOnly(fbHome: String, catalogPath: String) {
        val rh = CatalogDb.openCatalog(catalogPath, fbHome, CatalogDb.ATTACH_READ_ONLY)
        try {
            CatalogDb.initializationError(rh)?.let { throw IllegalStateException(it) }
        } finally {
            CatalogDb.closeCatalog(rh)
        }
    }

    // ------------------------------------------------------------------
    // Debug-only exerciser, driven by MainActivity's vvv.scanFolder extra.
    // ------------------------------------------------------------------

    /**
     * Runs [catalogVolume] against a private copy of [sourceCatalogPath]
     * (the original is never modified; its MD5 is logged before and after
     * to prove it), then verifies the result through a plain read-only
     * attach: the volume row, the path/file row counts, the root listing
     * and the restored read-only flag. The copy is deleted afterwards.
     * Must run on [CatalogDb.dispatcher]; results go to the VVVdroid tag.
     */
    fun debugCatalogVolumeIntoCopy(
        activity: Activity,
        sourceCatalogPath: String,
        folderPath: String,
        volumeName: String,
    ) {
        val source = File(sourceCatalogPath)
        if (!source.isFile) {
            Log.e("VVVdroid", "scan test: source not found: $sourceCatalogPath")
            return
        }
        val fbHome = try {
            ensureFirebirdHome(activity)
        } catch (e: Throwable) {
            Log.e("VVVdroid", "scan test: ${e.message}")
            return
        }
        val md5Before = md5Of(source)
        val copy = File(activity.filesDir, "scan-test.vvv")
        if (copy.exists()) copy.delete()
        source.copyTo(copy)

        var result: ScanResult? = null
        var failure: Throwable? = null
        try {
            result = catalogVolume(fbHome, copy.absolutePath, folderPath, volumeName)
        } catch (e: Throwable) {
            failure = e
        }

        // read-back through the normal viewing path
        var volumeRow = listOf("<missing>", "", "", "")
        var pathCount = -1L
        var fileRowCount = -1L
        var plainFileCount = -1L
        var rootNames = listOf("<missing>")
        var roRestored = false
        var readFailure: Throwable? = null
        val handle = try {
            CatalogDb.openCatalog(copy.absolutePath, fbHome, CatalogDb.ATTACH_PLAIN)
        } catch (e: Throwable) {
            readFailure = e
            0L
        }
        if (handle != 0L) {
            try {
                CatalogDb.initializationError(handle)?.let { throw IllegalStateException(it) }
                val id = result?.volumeId ?: -1L
                volumeRow = CatalogDb.queryHandle(
                    handle,
                    "SELECT CAST(VOLUME_ID AS VARCHAR(20)), VOLUME_NAME, PHYSICAL_PATH, " +
                            "CAST(CATALOG_DATE AS VARCHAR(32)) FROM VOLUMES WHERE VOLUME_ID = $id"
                ).firstOrNull()?.map { it.orEmpty() } ?: volumeRow
                pathCount = CatalogDb.queryHandle(
                    handle,
                    "SELECT CAST(COUNT(*) AS VARCHAR(20)) FROM PATHS WHERE VOLUME_ID = $id"
                ).first()[0]!!.toLong()
                fileRowCount = CatalogDb.queryHandle(
                    handle,
                    "SELECT CAST(COUNT(*) AS VARCHAR(20)) FROM FILES WHERE PATH_ID IN " +
                            "(SELECT PATH_ID FROM PATHS WHERE VOLUME_ID = $id)"
                ).first()[0]!!.toLong()
                plainFileCount = CatalogDb.queryHandle(
                    handle,
                    "SELECT CAST(COUNT(*) AS VARCHAR(20)) FROM FILES WHERE PATH_FILE_ID IS NULL " +
                            "AND PATH_ID IN (SELECT PATH_ID FROM PATHS WHERE VOLUME_ID = $id)"
                ).first()[0]!!.toLong()
                rootNames = CatalogDb.queryHandle(
                    handle,
                    "SELECT CAST(PATH_NAME AS VARCHAR(1000)) FROM PATHS WHERE VOLUME_ID = $id " +
                            "AND FATHER_ID IS NULL"
                ).map { it.first().orEmpty() }
                roRestored = CatalogDb.dbReadOnly(handle)
            } catch (e: Throwable) {
                readFailure = e
            } finally {
                try { CatalogDb.closeCatalog(handle) } catch (_: Throwable) { }
            }
        }

        copy.delete()
        val md5After = md5Of(source)

        if (failure != null) {
            Log.e("VVVdroid", "scan test FAILED: ${failure.message}", failure)
        } else {
            val r = result!!
            Log.i(
                "VVVdroid",
                "scan test ok: volume=$volumeName id=${r.volumeId} addedFolders=${r.addedFolders} " +
                        "addedFiles=${r.addedFiles} | read-back paths=$pathCount fileRows=$fileRowCount " +
                        "plainFiles=$plainFileCount root='$rootNames' roRestored=$roRestored " +
                        "catalogDate=${volumeRow[3]}"
            )
        }
        if (readFailure != null) {
            Log.e("VVVdroid", "scan test read-back FAILED: ${readFailure.message}", readFailure)
        }
        Log.i(
            "VVVdroid",
            "scan test source untouched: md5 before=$md5Before after=$md5After unchanged=${
                md5Before == md5After && md5Before.isNotEmpty()
            }"
        )
    }

    private fun md5Of(file: File): String = try {
        val digest = MessageDigest.getInstance("MD5")
        file.inputStream().use { input ->
            val buf = ByteArray(1 shl 16)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        digest.digest().joinToString("") { "%02x".format(it) }
    } catch (_: Throwable) {
        ""
    }
}
