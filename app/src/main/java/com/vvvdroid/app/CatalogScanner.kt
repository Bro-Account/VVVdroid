package com.vvvdroid.app

import android.app.Activity
import android.os.StatFs
import android.util.Log
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * The cataloging engine (0.8-dev round): scans a folder tree into a new
 * volume of an existing catalog, or re-scans an existing volume, with the
 * desktop's semantics (see `local\VVVdroid-NOTES.md` §3.2):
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
 *   catalogs, a total/free space snapshot; an update refreshes the path,
 *   the update date and the snapshot;
 * - an update diffs against the stored rows (name-keyed): new entries are
 *   added, size or mtime changes beyond 10 seconds update the row, missing
 *   entries are deleted through the catalog's own
 *   SP_DELETE_PHYSICAL_FILE/FOLDER procedures, descriptions stay put;
 * - audio files (by TagLib's extension list, the desktop's gate) can
 *   carry a FILES_AUDIO_METADATA row with whatever tags the platform
 *   extractors find, stored exactly like the desktop's
 *   fb_files_audio_metadata.cpp (empty/zero fields NULL, quotes
 *   doubled, 100/500-char caps); an update re-reads changed files,
 *   keeps the rows of unchanged ones and drops rows whose tags
 *   vanished — all behind the caller's audio-metadata switch;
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
        val unreadableFolders: Int = 0,
    )

    data class UpdateResult(
        val volumeId: Long,
        val addedFolders: Int,
        val addedFiles: Int,
        val updatedFiles: Int,
        val deletedFiles: Int,
        val deletedFolders: Int,
        val unchangedFiles: Int,
        val unreadableFolders: Int = 0,
    )

    /** Generators are non-transactional, so ids are taken in blocks: one
     *  GEN_ID round trip per [ID_BLOCK] rows instead of per row. */
    private const val ID_BLOCK = 256

    /** Desktop rule: an extension longer than this is a meaningless
     *  temporary-file suffix and is dropped. */
    private const val MAX_EXTENSION = 30

    /** Desktop rule: a stored mtime counts as changed only when it differs
     *  by more than this. */
    private val MTIME_TOLERANCE = Duration.ofSeconds(10)

    /** Tables whose statistics the desktop refreshes after cataloging
     *  (usPhysical) and after updating (usAll). */
    private val PHYSICAL_STATISTICS_TABLES =
        listOf("VOLUMES", "PATHS", "FILES", "FILES_AUDIO_METADATA")
    private val ALL_STATISTICS_TABLES =
        PHYSICAL_STATISTICS_TABLES + listOf("VIRTUAL_PATHS", "VIRTUAL_FILES")

    private val timeFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
        .withZone(ZoneId.systemDefault())
    private val storedFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

    private fun formatTime(millis: Long): String =
        timeFormat.format(Instant.ofEpochMilli(millis))

    private fun diskTime(millis: Long): LocalDateTime =
        Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()).toLocalDateTime()

    private fun parseStoredTime(text: String?): LocalDateTime? = try {
        if (text.isNullOrBlank()) null else LocalDateTime.parse(text.take(19), storedFormat)
    } catch (_: Throwable) {
        null
    }

    private fun extensionOf(name: String): String {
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

    private class Counters {
        var folders = 0
        var files = 0
        var updated = 0
        var deletedFiles = 0
        var deletedFolders = 0
        var unchanged = 0
        var unreadable = 0
    }

    /** Everything a walk needs; the update-mode statements are only present
     *  when re-scanning. */
    private class WalkContext(
        val handle: Long,
        val volumeId: Long,
        val paths: IdSource,
        val files: IdSource,
        val subfolderStmt: Int,
        val fileStmt: Int,
        val folderRowStmt: Int,
        val counters: Counters,
        val isCancelled: () -> Boolean,
        val onProgress: (String, Int, Int) -> Unit,
        /** The optional audio-metadata switch (the desktop's
         *  CatalogAudioMetadata setting). */
        val audioMetadata: Boolean = false,
        val updateFileStmt: Int? = null,
        val deleteFileStmt: Int? = null,
        val deleteFolderStmt: Int? = null,
    ) {
        val updateMode: Boolean get() = updateFileStmt != null
    }

    /** Android-only exclusions: folders no app may ever list, so scanning
     *  them would store misleading "empty folder" rows. Everything else is
     *  cataloged exactly like on the desktop (recycle bins included). */
    private val EXCLUDED_CHILDREN = setOf("data", "obb")

    /**
     * Attaches the catalog for writing, runs [block] inside one write
     * transaction and commits it.
     *
     * Local catalog: the attach is the RO→RW flip and the read-only flag is
     * restored afterwards - on success, on failure and on cancellation
     * alike. Before committing, the path is verified to still resolve to
     * the same file it did at attach time: a sync agent replacing it
     * mid-scan would otherwise silently discard the scan's writes - or
     * worse, interleave with them.
     *
     * Server catalog ([server] non-null): a plain authenticated attach -
     * the read-only flag belongs to the server's database and is never
     * flipped from the client. A read-only catalog is refused before any
     * write with a clear message; there is no local file to guard or
     * restore.
     *
     * Must run on [CatalogDb.dispatcher]; nothing else may be attached.
     */
    private inline fun <T> withWritableCatalog(
        fbHome: String,
        catalogPath: String,
        server: CatalogTarget.Server? = null,
        block: (handle: Long) -> T,
    ): T {
        val identity = if (server == null) fileIdentity(catalogPath) else null
        var result: T? = null
        var failure: Throwable? = null
        val handle = if (server == null) {
            CatalogDb.openCatalog(catalogPath, fbHome, CatalogDb.ATTACH_READ_WRITE)
        } else {
            CatalogDb.openServerCatalog(catalogPath, fbHome, server.user, server.password)
        }
        try {
            CatalogDb.initializationError(handle)?.let { throw IllegalStateException(it) }
            if (server != null && CatalogDb.dbReadOnly(handle)) {
                throw IllegalStateException(
                    "the catalog is read-only on the server; clear the flag there " +
                            "first (gfix -mode read_write)"
                )
            }
            CatalogDb.beginWrite(handle)
            try {
                result = block(handle)
                if (identity != null && fileIdentity(catalogPath) != identity) {
                    throw IllegalStateException(
                        "the catalog file was replaced while scanning (a sync " +
                                "copy arrived?); nothing was written — reopen it and try again"
                    )
                }
                CatalogDb.commitWrite(handle)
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
        if (server == null) {
            try {
                restoreReadOnly(fbHome, catalogPath)
            } catch (e: Throwable) {
                if (failure == null) failure = e
            }
        }
        failure?.let { throw it }
        return result!!
    }

    /** Device + inode of a path, or null when unavailable. Our own writes
     *  keep the inode, so a mismatch means the file was replaced. */
    private fun fileIdentity(path: String): Pair<Long, Long>? = try {
        val dev = java.nio.file.Files.getAttribute(java.nio.file.Paths.get(path), "unix:dev") as Long
        val ino = java.nio.file.Files.getAttribute(java.nio.file.Paths.get(path), "unix:ino") as Long
        dev to ino
    } catch (_: Throwable) {
        null
    }

    /**
     * Scans [folderPath] into a new volume named [volumeName] of the catalog
     * at [catalogPath] (a local file, or a server connection string with
     * [server] set). Throws on any failure (nothing is committed then); a
     * local read-only flag is restored in every case. [isCancelled] is
     * polled per entry and aborts with [ScanCancelledException] (rolled
     * back).
     */
    fun catalogVolume(
        fbHome: String,
        catalogPath: String,
        folderPath: String,
        volumeName: String,
        withAudioMetadata: Boolean = true,
        isCancelled: () -> Boolean = { false },
        onProgress: (folder: String, folders: Int, files: Int) -> Unit = { _, _, _ -> },
        server: CatalogTarget.Server? = null,
    ): ScanResult {
        val root = File(folderPath)
        if (!root.isDirectory) throw IllegalArgumentException("not a folder: $folderPath")

        return withWritableCatalog(fbHome, catalogPath, server) { handle ->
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

            val ctx = WalkContext(
                handle = handle,
                volumeId = volumeId,
                paths = paths,
                files = files,
                subfolderStmt = CatalogDb.prepareUpdate(
                    handle,
                    "INSERT INTO PATHS (PATH_ID, VOLUME_ID, PATH_NAME, FATHER_ID) " +
                            "VALUES (?, ?, ?, ?)",
                    "iisi",
                ),
                fileStmt = CatalogDb.prepareUpdate(
                    handle,
                    "INSERT INTO FILES (FILE_ID, FILE_DATETIME, FILE_NAME, FILE_EXT, " +
                            "FILE_SIZE, PATH_FILE_ID, PATH_ID) " +
                            "VALUES (?, ?, ?, ?, ?, NULL, ?)",
                    "itssii",
                ),
                folderRowStmt = CatalogDb.prepareUpdate(
                    handle,
                    "INSERT INTO FILES (FILE_ID, FILE_DATETIME, FILE_NAME, FILE_EXT, " +
                            "FILE_SIZE, PATH_FILE_ID, PATH_ID) " +
                            "VALUES (?, ?, ?, ?, ?, ?, ?)",
                    "itssiii",
                ),
                counters = Counters(),
                isCancelled = isCancelled,
                onProgress = onProgress,
                audioMetadata = withAudioMetadata,
            )
            walk(ctx, root, rootId, updateMode = false)
            refreshStatistics(handle, PHYSICAL_STATISTICS_TABLES)
            ScanResult(
                volumeId, volumeName, ctx.counters.folders, ctx.counters.files,
                ctx.counters.unreadable,
            )
        }
    }

    /**
     * Re-scans the volume [volumeId] at its current folder [folderPath]
     * (desktop semantics: name-keyed diff with size/mtime(±10s) updates,
     * deletes via the catalog's own procedures, descriptions untouched).
     * The volume's stored path, update date and space snapshot are
     * refreshed. Throws when the volume or the catalog's delete procedures
     * are missing; nothing is committed then.
     */
    fun updateVolume(
        fbHome: String,
        catalogPath: String,
        volumeId: Long,
        folderPath: String,
        withAudioMetadata: Boolean = true,
        isCancelled: () -> Boolean = { false },
        onProgress: (folder: String, folders: Int, files: Int) -> Unit = { _, _, _ -> },
        server: CatalogTarget.Server? = null,
    ): UpdateResult {
        val root = File(folderPath)
        if (!root.isDirectory) throw IllegalArgumentException("not a folder: $folderPath")

        return withWritableCatalog(fbHome, catalogPath, server) { handle ->
            val rootId = CatalogDb.queryHandle(
                handle,
                "SELECT CAST(PATH_ID AS VARCHAR(20)) FROM PATHS " +
                        "WHERE VOLUME_ID = $volumeId AND FATHER_ID IS NULL"
            ).firstOrNull()?.getOrNull(0)?.toLongOrNull()
                ?: throw IllegalArgumentException(
                    "volume $volumeId has no root folder in this catalog"
                )
            requireDeleteProcedures(handle)

            val version = CatalogDb.dbVersion(handle).trim().toIntOrNull() ?: 0
            val ctx = WalkContext(
                handle = handle,
                volumeId = volumeId,
                paths = IdSource(handle, "GEN_PATHS_ID"),
                files = IdSource(handle, "GEN_FILES_ID"),
                subfolderStmt = CatalogDb.prepareUpdate(
                    handle,
                    "INSERT INTO PATHS (PATH_ID, VOLUME_ID, PATH_NAME, FATHER_ID) " +
                            "VALUES (?, ?, ?, ?)",
                    "iisi",
                ),
                fileStmt = CatalogDb.prepareUpdate(
                    handle,
                    "INSERT INTO FILES (FILE_ID, FILE_DATETIME, FILE_NAME, FILE_EXT, " +
                            "FILE_SIZE, PATH_FILE_ID, PATH_ID) " +
                            "VALUES (?, ?, ?, ?, ?, NULL, ?)",
                    "itssii",
                ),
                folderRowStmt = CatalogDb.prepareUpdate(
                    handle,
                    "INSERT INTO FILES (FILE_ID, FILE_DATETIME, FILE_NAME, FILE_EXT, " +
                            "FILE_SIZE, PATH_FILE_ID, PATH_ID) " +
                            "VALUES (?, ?, ?, ?, ?, ?, ?)",
                    "itssiii",
                ),
                counters = Counters(),
                isCancelled = isCancelled,
                onProgress = onProgress,
                audioMetadata = withAudioMetadata,
                updateFileStmt = CatalogDb.prepareUpdate(
                    handle,
                    "UPDATE FILES SET FILE_DATETIME = ?, FILE_SIZE = ? WHERE FILE_ID = ?",
                    "tii",
                ),
                deleteFileStmt = CatalogDb.prepareUpdate(
                    handle,
                    "EXECUTE PROCEDURE SP_DELETE_PHYSICAL_FILE(?)",
                    "i",
                ),
                deleteFolderStmt = CatalogDb.prepareUpdate(
                    handle,
                    "EXECUTE PROCEDURE SP_DELETE_PHYSICAL_FOLDER(?)",
                    "i",
                ),
            )
            walk(ctx, root, rootId, updateMode = true)

            // usAll per the desktop's UpdateVolume; missing (virtual) tables
            // are filtered inside
            refreshStatistics(handle, ALL_STATISTICS_TABLES)
            updateVolumeRow(handle, version, volumeId, folderPath)
            with(ctx.counters) {
                UpdateResult(
                    volumeId, folders, files, updated,
                    deletedFiles, deletedFolders, unchanged, unreadable,
                )
            }
        }
    }

    /**
     * Depth-first walk, shared by cataloging and updating: every disk entry
     * is a file row (or a symlink, stored size 0 and never followed) unless
     * it is a real directory; subfolders are walked after the files,
     * mirroring the desktop's wxDIR_FILES-then-wxDIR_DIRS order. The
     * per-folder decisions live in [planFolder] (unit-tested); this function
     * executes them against the catalog.
     */
    private fun walk(ctx: WalkContext, folder: File, folderId: Long, updateMode: Boolean) {
        if (ctx.isCancelled()) throw ScanCancelledException()
        ctx.onProgress(folder.path, ctx.counters.folders, ctx.counters.files)

        val stored = if (updateMode) loadFolderMap(ctx.handle, folderId) else emptyMap()
        // Android/data and Android/obb cannot be listed by any app: they are
        // never cataloged, and stored entries under them (a desktop scan)
        // are kept - the update cannot see inside, so it cannot claim they
        // are gone.
        val excluded = if (folder.name == "Android") EXCLUDED_CHILDREN else emptySet()
        var diskChildren = folder.listFiles()?.map { diskEntry(it) }
        if (excluded.isNotEmpty() && diskChildren != null) {
            diskChildren = diskChildren.filterNot {
                it.name in excluded && it.isDirectory && !it.isSymlink
            }
        }
        val plan = planFolder(
            diskChildren,
            if (excluded.isEmpty()) stored else stored.filterKeys { it !in excluded },
            MTIME_TOLERANCE,
        )
        if (plan.unreadable) {
            // Report it and change nothing: the plan is empty, so the
            // stored entries of an unreadable folder survive.
            ctx.counters.unreadable++
            return
        }

        for (filePlan in plan.files) {
            if (ctx.isCancelled()) throw ScanCancelledException()
            val disk = when (filePlan) {
                is FilePlan.Insert -> filePlan.disk
                is FilePlan.Update -> filePlan.disk
                is FilePlan.Keep -> filePlan.disk
            }
            val audio = ctx.audioMetadata &&
                    AudioMetadataReader.isAudioExtension(extensionOf(disk.name))
            when (filePlan) {
                is FilePlan.Insert -> {
                    ctx.counters.files++
                    val fileId = insertFileRow(ctx, disk, folderId)
                    if (audio) {
                        AudioMetadataReader.read(disk.path)?.let {
                            insertAudioMetadata(ctx.handle, fileId, it)
                        }
                    }
                }
                is FilePlan.Update -> {
                    if (audio) {
                        updateAudioMetadata(
                            ctx.handle, disk.path, filePlan.stored, fileChanged = true
                        )
                    }
                    CatalogDb.executePrepared(
                        ctx.handle, ctx.updateFileStmt!!,
                        arrayOf(
                            storedFormat.format(disk.modified),
                            (if (disk.isSymlink) 0L else disk.size).toString(),
                            filePlan.stored.fileId.toString(),
                        ),
                    )
                    ctx.counters.updated++
                }
                is FilePlan.Keep -> {
                    val metadataUpdated = audio &&
                            updateAudioMetadata(
                                ctx.handle, disk.path, filePlan.stored, fileChanged = false
                            )
                    // the desktop counts a metadata-only refresh as an
                    // updated file
                    if (metadataUpdated) ctx.counters.updated++
                    else ctx.counters.unchanged++
                }
            }
        }

        for (item in plan.folders) {
            if (ctx.isCancelled()) throw ScanCancelledException()
            when (item) {
                is FolderPlanItem.Insert -> {
                    // brand-new folder: PATHS row + its own FILES row, then
                    // its children are cataloged (nothing stored to diff)
                    val subId = ctx.paths.get()
                    ctx.counters.folders++
                    CatalogDb.executePrepared(
                        ctx.handle, ctx.subfolderStmt,
                        arrayOf(
                            subId.toString(), ctx.volumeId.toString(),
                            item.disk.name, folderId.toString(),
                        ),
                    )
                    CatalogDb.executePrepared(
                        ctx.handle, ctx.folderRowStmt,
                        arrayOf(
                            ctx.files.get().toString(),
                            storedFormat.format(item.disk.modified),
                            item.disk.name,
                            "",
                            "0",
                            subId.toString(),
                            folderId.toString(),
                        ),
                    )
                    walk(ctx, File(item.disk.path), subId, updateMode = false)
                }
                is FolderPlanItem.Recurse -> {
                    // existing folder: re-scan its children against the
                    // stored rows of its own path id
                    walk(ctx, File(item.disk.path), item.stored.pathId!!, updateMode = true)
                }
                is FolderPlanItem.FileBecameFolder -> {
                    // a stored file row where the disk now has a real
                    // folder: fresh path row, no folder FILES row (desktop
                    // parity), the old row stays
                    val subId = ctx.paths.get()
                    CatalogDb.executePrepared(
                        ctx.handle, ctx.subfolderStmt,
                        arrayOf(
                            subId.toString(), ctx.volumeId.toString(),
                            item.disk.name, folderId.toString(),
                        ),
                    )
                    walk(ctx, File(item.disk.path), subId, updateMode = false)
                }
            }
        }

        // everything stored under this folder that the disk no longer has
        for (entry in plan.deletions) {
            if (entry.isFolder) {
                CatalogDb.executePrepared(
                    ctx.handle, ctx.deleteFolderStmt!!,
                    arrayOf(entry.pathId.toString()),
                )
                ctx.counters.deletedFolders++
            } else {
                CatalogDb.executePrepared(
                    ctx.handle, ctx.deleteFileStmt!!,
                    arrayOf(entry.fileId.toString()),
                )
                ctx.counters.deletedFiles++
            }
        }
    }

    /** Snapshot of one disk entry for the planner. Symlinks keep their
     *  target's isDirectory/size from File (the planner treats them as
     *  files, size 0, never followed). */
    private fun diskEntry(file: File) = DiskEntry(
        name = file.name,
        path = file.path,
        isDirectory = file.isDirectory,
        isSymlink = Files.isSymbolicLink(file.toPath()),
        size = file.length(),
        modified = diskTime(file.lastModified()),
    )

    private fun insertFileRow(ctx: WalkContext, disk: DiskEntry, folderId: Long): Long {
        val fileId = ctx.files.get()
        CatalogDb.executePrepared(
            ctx.handle, ctx.fileStmt,
            arrayOf(
                fileId.toString(),
                storedFormat.format(disk.modified),
                disk.name,
                extensionOf(disk.name),
                (if (disk.isSymlink) 0L else disk.size).toString(),
                folderId.toString(),
            ),
        )
        return fileId
    }

    /** All rows stored under one folder, keyed by name (desktop:
     *  ReadFolderFilesFromDB, including the FILES_AUDIO_METADATA join the
     *  update diff needs). Folder rows carry their own PATHS id. */
    private fun loadFolderMap(handle: Long, folderId: Long): MutableMap<String, StoredEntry> {
        val rows = CatalogDb.queryHandle(
            handle,
            "SELECT CAST(F.FILE_ID AS VARCHAR(20)), CAST(F.FILE_NAME AS VARCHAR(1000)), " +
                    "CAST(F.FILE_DATETIME AS VARCHAR(32)), CAST(F.FILE_SIZE AS VARCHAR(20)), " +
                    "CAST(F.PATH_FILE_ID AS VARCHAR(20)), CAST(M.FILE_ID AS VARCHAR(20)) " +
                    "FROM FILES F LEFT JOIN FILES_AUDIO_METADATA M ON M.FILE_ID = F.FILE_ID " +
                    "WHERE F.PATH_ID = $folderId"
        )
        val map = HashMap<String, StoredEntry>(rows.size * 2)
        for (row in rows) {
            val pathId = row[4]?.toLongOrNull()
            map[row[1].orEmpty()] = StoredEntry(
                fileId = row[0]!!.toLong(),
                isFolder = pathId != null,
                pathId = pathId,
                storedSize = row[3]?.toLongOrNull(),
                storedTime = parseStoredTime(row[2]),
                hasAudioMetadata = row[5] != null,
            )
        }
        return map
    }

    /** The desktop stores FILES_AUDIO_METADATA as per-row literal SQL
     *  (fb_files_audio_metadata.cpp): empty strings and zeros become NULL,
     *  strings are clipped to the column width and single quotes doubled.
     *  Mirrored verbatim; the extraction cost dwarfs the parse cost. */
    private fun metadataString(value: String?): String =
        if (value.isNullOrEmpty()) "NULL" else "'" + value.replace("'", "''") + "'"

    private fun metadataLong(value: Int?): String =
        if (value == null || value == 0) "NULL" else value.toString()

    private fun insertAudioMetadata(handle: Long, fileId: Long, tags: AudioTags) {
        CatalogDb.executeUpdate(
            handle,
            "INSERT INTO FILES_AUDIO_METADATA (FILE_ID, TRACK_TITLE, TRACK_ARTIST, " +
                    "TRACK_ALBUM, TRACK_YEAR, TRACK_COMMENT, TRACK_NUMBER, TRACK_GENRE, " +
                    "TRACK_BITRATE, TRACK_SAMPLE_RATE, TRACK_CHANNELS, TRACK_LENGTH) " +
                    "VALUES ($fileId, " +
                    metadataString(tags.title?.take(100)) + ", " +
                    metadataString(tags.artist?.take(100)) + ", " +
                    metadataString(tags.album?.take(100)) + ", " +
                    metadataLong(tags.year) + ", " +
                    metadataString(tags.comment?.take(500)) + ", " +
                    metadataLong(tags.number) + ", " +
                    metadataString(tags.genre?.take(100)) + ", " +
                    metadataLong(tags.bitrate) + ", " +
                    metadataLong(tags.sampleRate) + ", " +
                    metadataLong(tags.channels) + ", " +
                    metadataLong(tags.lengthSeconds) + ")",
            arrayOf<String?>(),
            "",
        )
    }

    private fun deleteAudioMetadata(handle: Long, fileId: Long) {
        CatalogDb.executeUpdate(
            handle,
            "DELETE FROM FILES_AUDIO_METADATA WHERE FILE_ID = $fileId",
            arrayOf<String?>(),
            "",
        )
    }

    /** Desktop CCatalogVolumeFunctions::UpdateAudioMetadata: an unchanged
     *  file with a row needs no disk access; a changed file is re-read and
     *  its row replaced; a file whose tags vanished loses its row. A
     *  metadata-only refresh counts as an updated file. */
    private fun updateAudioMetadata(
        handle: Long,
        path: String,
        entry: StoredEntry,
        fileChanged: Boolean,
    ): Boolean {
        if (entry.hasAudioMetadata && !fileChanged) return false
        val tags = AudioMetadataReader.read(path)
        if (tags != null) {
            if (entry.hasAudioMetadata) deleteAudioMetadata(handle, entry.fileId)
            insertAudioMetadata(handle, entry.fileId, tags)
            return true
        }
        // Tags may have been removed from a previously cataloged file.
        if (entry.hasAudioMetadata) {
            deleteAudioMetadata(handle, entry.fileId)
            return true
        }
        return false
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
        val snapshot = spaceSnapshot(version, physicalPath)
        val now = formatTime(System.currentTimeMillis())
        if (snapshot != null) {
            CatalogDb.executeUpdate(
                handle,
                "INSERT INTO VOLUMES (VOLUME_ID, VOLUME_NAME, PHYSICAL_PATH, " +
                        "CATALOG_DATE, TOTAL_SPACE, FREE_SPACE) VALUES (?, ?, ?, ?, ?, ?)",
                arrayOf(
                    volumeId.toString(), name, physicalPath, now,
                    snapshot.first.toString(), snapshot.second.toString(),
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

    /** Refreshes the stored path, the update date and (schema 25) the space
     *  snapshot of a re-scanned volume; the name and descriptions stay. */
    private fun updateVolumeRow(
        handle: Long,
        version: Int,
        volumeId: Long,
        physicalPath: String,
    ) {
        val snapshot = spaceSnapshot(version, physicalPath)
        val now = formatTime(System.currentTimeMillis())
        if (snapshot != null) {
            CatalogDb.executeUpdate(
                handle,
                "UPDATE VOLUMES SET PHYSICAL_PATH = ?, LAST_UPDATE_DATE = ?, " +
                        "TOTAL_SPACE = ?, FREE_SPACE = ? WHERE VOLUME_ID = ?",
                arrayOf(
                    physicalPath, now,
                    snapshot.first.toString(), snapshot.second.toString(),
                    volumeId.toString(),
                ),
                "stiii",
            )
        } else {
            CatalogDb.executeUpdate(
                handle,
                "UPDATE VOLUMES SET PHYSICAL_PATH = ?, LAST_UPDATE_DATE = ? " +
                        "WHERE VOLUME_ID = ?",
                arrayOf(physicalPath, now, volumeId.toString()),
                "sti",
            )
        }
    }

    private fun spaceSnapshot(version: Int, path: String): Pair<Long, Long>? {
        if (version < 25) return null
        return try {
            val stat = StatFs(path)
            val total = stat.totalBytes
            val free = stat.availableBytes
            if (total > 0 && free >= 0) total to free else null
        } catch (_: Throwable) {
            null
        }
    }

    /** Folder/file deletion goes through the catalog's own procedures
     *  (they clean up the subtree); a catalog that predates them cannot be
     *  updated safely — the desktop never faces this because it upgrades
     *  schemas on open. */
    private fun requireDeleteProcedures(handle: Long) {
        val found = CatalogDb.queryHandle(
            handle,
            "SELECT RDB\$PROCEDURE_NAME FROM RDB\$PROCEDURES WHERE " +
                    "RDB\$PROCEDURE_NAME IN ('SP_DELETE_PHYSICAL_FILE', " +
                    "'SP_DELETE_PHYSICAL_FOLDER')"
        ).map { it.first().orEmpty().trim() }.toSet()
        if ("SP_DELETE_PHYSICAL_FILE" !in found || "SP_DELETE_PHYSICAL_FOLDER" !in found) {
            throw IllegalStateException(
                "this catalog predates the folder/file delete procedures; " +
                        "open and re-save it once on the desktop first"
            )
        }
    }

    /** Desktop parity: recompute index statistics after a mass change
     *  (CFirebirdDB::UpdateStatistics). Tables that a catalog does not have
     *  (e.g. the virtual ones in old schemas) are skipped; so is the whole
     *  step when the procedure itself is missing. */
    private fun refreshStatistics(handle: Long, tables: List<String>) {
        val hasSp = CatalogDb.queryHandle(
            handle,
            "SELECT CAST(COUNT(*) AS VARCHAR(20)) FROM RDB\$PROCEDURES " +
                    "WHERE RDB\$PROCEDURE_NAME = 'SP_SET_STATISTICS_TABLE'"
        ).first()[0]!!.toLong() > 0
        if (!hasSp) return
        val present = CatalogDb.queryHandle(
            handle,
            "SELECT RDB\$RELATION_NAME FROM RDB\$RELATIONS WHERE " +
                    "RDB\$RELATION_NAME IN (${tables.joinToString(", ") { "'$it'" }})"
        ).map { it.first().orEmpty().trim() }.toSet()
        for (table in tables) {
            if (table !in present) continue
            try {
                CatalogDb.executeUpdate(
                    handle,
                    "EXECUTE PROCEDURE SP_SET_STATISTICS_TABLE(?)",
                    arrayOf(table),
                    "s",
                )
            } catch (e: Throwable) {
                // Statistics are an optimization: a client user on a server
                // may lack the ALTER privilege the procedure needs. The
                // scan's data is fine - never abort it for this.
                Log.w("VVVdroid", "statistics refresh skipped for $table: ${e.message}")
            }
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

    /**
     * Re-flags [catalogPath] read-only through the same attach that ends a
     * scan. Repairs a catalog left read-write by an interrupted scan or a
     * killed process; needs exclusive access like the flip itself. Must run
     * on [CatalogDb.dispatcher].
     */
    fun restoreReadOnlyFlag(fbHome: String, catalogPath: String) {
        restoreReadOnly(fbHome, catalogPath)
    }

    /**
     * Runs [block] inside one write transaction on the catalog at
     * [catalogPath] (a local file, or a server connection with [server]
     * set), with the same rules as a scan: a local catalog is flipped
     * read-write for the attach and re-flagged read-only afterwards, a
     * read-only server catalog is refused. Must run on
     * [CatalogDb.dispatcher] with no other attachment open.
     */
    fun runWriteTransaction(
        fbHome: String,
        catalogPath: String,
        server: CatalogTarget.Server? = null,
        block: (handle: Long) -> Unit,
    ) {
        withWritableCatalog(fbHome, catalogPath, server) { handle -> block(handle) }
    }

    // ------------------------------------------------------------------
    // Debug-only exercisers, driven by MainActivity's vvv.* launch extras.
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

        val read = readBackVolume(fbHome, copy.absolutePath, result?.volumeId ?: -1L)
        copy.delete()
        val md5After = md5Of(source)

        if (failure != null) {
            Log.e("VVVdroid", "scan test FAILED: ${failure.message}", failure)
        } else {
            val r = result!!
            Log.i(
                "VVVdroid",
                "scan test ok: volume=$volumeName id=${r.volumeId} addedFolders=${r.addedFolders} " +
                        "addedFiles=${r.addedFiles} | read-back paths=${read.pathCount} " +
                        "fileRows=${read.fileRowCount} plainFiles=${read.plainFileCount} " +
                        "root='${read.rootNames.joinToString()}' roRestored=${read.readOnly} " +
                        "catalogDate=${read.catalogDate}"
            )
        }
        logSourceUntouched(md5Before, md5After)
    }

    /**
     * Scans [folderPath] into a private copy (like the scan test), then
     * MUTATES the fixture like a user would (one file grows, one file and
     * one folder disappear, one new folder and one new file appear), runs
     * [updateVolume] and verifies the diff counts and the read-back —
     * including that no orphaned rows remain. The fixture is left
     * mutated; test scripts recreate it before every run. Must run on
     * [CatalogDb.dispatcher].
     */
    fun debugUpdateVolumeIntoCopy(
        activity: Activity,
        sourceCatalogPath: String,
        folderPath: String,
        volumeName: String,
    ) {
        val source = File(sourceCatalogPath)
        if (!source.isFile) {
            Log.e("VVVdroid", "update test: source not found: $sourceCatalogPath")
            return
        }
        val fbHome = try {
            ensureFirebirdHome(activity)
        } catch (e: Throwable) {
            Log.e("VVVdroid", "update test: ${e.message}")
            return
        }
        val root = File(folderPath)
        val md5Before = md5Of(source)
        val copy = File(activity.filesDir, "update-test.vvv")
        if (copy.exists()) copy.delete()
        source.copyTo(copy)

        var volumeId = -1L
        var failure: Throwable? = null
        try {
            val scanned = catalogVolume(fbHome, copy.absolutePath, folderPath, volumeName)
            volumeId = scanned.volumeId

            // mutate the fixture: b.txt grows, c.txt and sub2 disappear,
            // d.txt and sub3/x.txt appear; a.txt and a.tar.gz stay put
            File(root, "sub1/b.txt").appendText("changed\n")
            File(root, "sub1/sub2/c.txt").delete()
            File(root, "sub1/sub2").delete()
            File(root, "d.txt").writeText("new\n")
            File(root, "sub3").mkdirs()
            File(root, "sub3/x.txt").writeText("deep\n")

            val updated = updateVolume(fbHome, copy.absolutePath, volumeId, folderPath)
            Log.i(
                "VVVdroid",
                "update test counts: addedFolders=${updated.addedFolders} " +
                        "addedFiles=${updated.addedFiles} updated=${updated.updatedFiles} " +
                        "deletedFiles=${updated.deletedFiles} " +
                        "deletedFolders=${updated.deletedFolders} " +
                        "unchanged=${updated.unchangedFiles} " +
                        "(expected 1/2/1/0/1/2: a file inside a deleted folder dies " +
                        "with the folder, not as its own count — desktop parity)"
            )
        } catch (e: Throwable) {
            failure = e
        }

        // read-back through the normal viewing path
        val read = readBackVolume(fbHome, copy.absolutePath, volumeId)
        val orphanRows = try {
            CatalogDb.openCatalog(copy.absolutePath, fbHome, CatalogDb.ATTACH_PLAIN).let { h ->
                try {
                    CatalogDb.queryHandle(
                        h,
                        "SELECT CAST(COUNT(*) AS VARCHAR(20)) FROM FILES F WHERE NOT EXISTS " +
                                "(SELECT 1 FROM PATHS P WHERE P.PATH_ID = F.PATH_ID)"
                    ).first()[0]!!.toLong()
                } finally {
                    CatalogDb.closeCatalog(h)
                }
            }
        } catch (_: Throwable) {
            -1L
        }

        copy.delete()
        val md5After = md5Of(source)

        if (failure != null) {
            Log.e("VVVdroid", "update test FAILED: ${failure.message}", failure)
        } else {
            Log.i(
                "VVVdroid",
                "update test read-back: paths=${read.pathCount} fileRows=${read.fileRowCount} " +
                        "plainFiles=${read.plainFileCount} root='${read.rootNames.joinToString()}' " +
                        "roRestored=${read.readOnly} lastUpdate=${read.lastUpdateDate} " +
                        "orphanRows=$orphanRows (expected 0)"
            )
        }
        logSourceUntouched(md5Before, md5After)
    }

    private class ReadBack(
        val pathCount: Long,
        val fileRowCount: Long,
        val plainFileCount: Long,
        val rootNames: List<String>,
        val catalogDate: String,
        val lastUpdateDate: String,
        val readOnly: Boolean,
    )

    private fun readBackVolume(fbHome: String, catalogPath: String, volumeId: Long): ReadBack {
        var value = ReadBack(-1, -1, -1, listOf("<missing>"), "", "", false)
        var failure: Throwable? = null
        val handle = try {
            CatalogDb.openCatalog(catalogPath, fbHome, CatalogDb.ATTACH_PLAIN)
        } catch (e: Throwable) {
            failure = e
            0L
        }
        if (handle != 0L) {
            try {
                CatalogDb.initializationError(handle)?.let { throw IllegalStateException(it) }
                value = ReadBack(
                    pathCount = CatalogDb.queryHandle(
                        handle,
                        "SELECT CAST(COUNT(*) AS VARCHAR(20)) FROM PATHS " +
                                "WHERE VOLUME_ID = $volumeId"
                    ).first()[0]!!.toLong(),
                    fileRowCount = CatalogDb.queryHandle(
                        handle,
                        "SELECT CAST(COUNT(*) AS VARCHAR(20)) FROM FILES WHERE PATH_ID IN " +
                                "(SELECT PATH_ID FROM PATHS WHERE VOLUME_ID = $volumeId)"
                    ).first()[0]!!.toLong(),
                    plainFileCount = CatalogDb.queryHandle(
                        handle,
                        "SELECT CAST(COUNT(*) AS VARCHAR(20)) FROM FILES " +
                                "WHERE PATH_FILE_ID IS NULL AND PATH_ID IN " +
                                "(SELECT PATH_ID FROM PATHS WHERE VOLUME_ID = $volumeId)"
                    ).first()[0]!!.toLong(),
                    rootNames = CatalogDb.queryHandle(
                        handle,
                        "SELECT CAST(PATH_NAME AS VARCHAR(1000)) FROM PATHS " +
                                "WHERE VOLUME_ID = $volumeId AND FATHER_ID IS NULL"
                    ).map { it.first().orEmpty() },
                    catalogDate = CatalogDb.queryHandle(
                        handle,
                        "SELECT CAST(CATALOG_DATE AS VARCHAR(32)) FROM VOLUMES " +
                                "WHERE VOLUME_ID = $volumeId"
                    ).firstOrNull()?.first().orEmpty(),
                    lastUpdateDate = CatalogDb.queryHandle(
                        handle,
                        "SELECT CAST(LAST_UPDATE_DATE AS VARCHAR(32)) FROM VOLUMES " +
                                "WHERE VOLUME_ID = $volumeId"
                    ).firstOrNull()?.first().orEmpty(),
                    readOnly = CatalogDb.dbReadOnly(handle),
                )
            } catch (e: Throwable) {
                failure = e
            } finally {
                try { CatalogDb.closeCatalog(handle) } catch (_: Throwable) { }
            }
        }
        if (failure != null) {
            Log.e("VVVdroid", "read-back FAILED: ${failure.message}", failure)
        }
        return value
    }

    /**
     * Debug-only benchmark (0.8-dev round): scans a folder into a private
     * copy of a catalog three ways, logging files/sec for each —
     * 1. the folder as-is on shared storage (the realistic case),
     * 2. the same tree re-scanned unchanged (the update no-op path), and
     * 3. the tree copied into app-internal storage (isolating the FUSE
     *    overhead; the pure copy time is logged as the I/O baseline).
     * The catalog copy and the internal tree are deleted afterwards; the
     * source catalog and the original folder are never modified. Must run
     * on [CatalogDb.dispatcher].
     */
    fun debugBenchmark(activity: Activity, sourceCatalogPath: String, folderPath: String) {
        val source = File(sourceCatalogPath)
        if (!source.isFile) {
            Log.e("VVVdroid", "bench: source not found: $sourceCatalogPath")
            return
        }
        val root = File(folderPath)
        if (!root.isDirectory) {
            Log.e("VVVdroid", "bench: not a folder: $folderPath")
            return
        }
        val fbHome = try {
            ensureFirebirdHome(activity)
        } catch (e: Throwable) {
            Log.e("VVVdroid", "bench: ${e.message}")
            return
        }
        var fileCount = 0
        var folderCount = 0
        root.walkTopDown().forEach { f ->
            if (f.isFile) fileCount++ else folderCount++
        }
        folderCount-- // the root itself

        val md5Before = md5Of(source)
        val copy = File(activity.filesDir, "bench.vvv")
        if (copy.exists()) copy.delete()
        source.copyTo(copy)
        val internal = File(activity.filesDir, "bench-tree")
        internal.deleteRecursively()

        try {
            var t = System.currentTimeMillis()
            val fuse = catalogVolume(fbHome, copy.absolutePath, folderPath, "Bench-fuse")
            logRate("bench fuse scan", fileCount, folderCount, t, fuse.addedFiles)

            t = System.currentTimeMillis()
            val noop = updateVolume(fbHome, copy.absolutePath, fuse.volumeId, folderPath)
            logRate(
                "bench fuse no-op update", fileCount, folderCount, t, noop.unchangedFiles,
                extra = " unchanged=${noop.unchangedFiles}"
            )

            t = System.currentTimeMillis()
            if (!root.copyRecursively(internal, overwrite = true)) {
                Log.e("VVVdroid", "bench: could not copy the tree into app storage")
                return
            }
            logRate("bench internal tree copy", fileCount, folderCount, t, fileCount)

            t = System.currentTimeMillis()
            val internalScan = catalogVolume(
                fbHome, copy.absolutePath, internal.absolutePath, "Bench-internal"
            )
            logRate("bench internal scan", fileCount, folderCount, t, internalScan.addedFiles)
        } finally {
            copy.delete()
            internal.deleteRecursively()
        }
        logSourceUntouched(md5Before, md5Of(source))
    }

    private fun logRate(
        label: String,
        fileCount: Int,
        folderCount: Int,
        startedAt: Long,
        doneFiles: Int,
        extra: String = "",
    ) {
        val ms = (System.currentTimeMillis() - startedAt).coerceAtLeast(1)
        val perSecond = doneFiles * 1000.0 / ms
        Log.i(
            "VVVdroid",
            "$label: $fileCount files / $folderCount folders in $ms ms " +
                    "= ${"%.0f".format(perSecond)} files/s$extra"
        )
    }

    private fun logSourceUntouched(md5Before: String, md5After: String) {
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
