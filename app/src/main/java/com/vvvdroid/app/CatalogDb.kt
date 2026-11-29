package com.vvvdroid.app

import android.util.Log
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import java.util.concurrent.Executors

/**
 * JNI bridge to the Firebird C API (libfbclient.so).
 *
 * Catalogs are attached with read-only transactions, so no garbage
 * collection or record-version writes are triggered by us.
 *
 * Firebird attachments and their transaction are not safe for concurrent
 * calls. Every database operation therefore runs on one worker. A close is
 * queued behind any query already running: cancelling a Kotlin coroutine
 * cannot interrupt a native Firebird call, so detaching immediately would
 * race that call and could leave it using a freed native handle.
 */
object CatalogDb {

    private val dbExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "VVVdroid-db").apply { isDaemon = true }
    }

    /** Dispatcher for calls that use an attached catalog handle. */
    val dispatcher: CoroutineDispatcher = dbExecutor.asCoroutineDispatcher()

    data class Volume(
        val id: Long,
        val name: String,
        val description: String?,
        val physicalPath: String?,
        val catalogDate: String?,
        val lastUpdateDate: String?,
        // Filesystem capacity captured at catalog/update time (schema 25).
        // Null for older catalogs, unavailable drives, or partial snapshots.
        val totalSpace: Long? = null,
        val freeSpace: Long? = null,
    ) {
        val usedSpace: Long?
            get() = if (totalSpace != null && freeSpace != null) totalSpace - freeSpace else null

        val usedPercent: Int?
            get() {
                val total = totalSpace ?: return null
                val used = usedSpace ?: return null
                if (total <= 0) return null
                return (used.toDouble() * 100.0 / total + 0.5).toInt()
            }
    }

    /** One row in a folder listing. */
    data class Entry(
        val id: Long,
        val name: String,
        val isFolder: Boolean,
        val size: Long?,
        val date: String?,
        val ext: String?,
    )

    init {
        System.loadLibrary("vvvdroid")
    }

    data class OpenedCatalog(
        val handle: Long,
        val version: String,
        val readOnly: Boolean,
        val volumes: List<Volume>,
    )

    /**
     * Opens and initializes a catalog on [dispatcher]. The callback also runs
     * there. Failures after attach close the native handle before reporting.
     */
    fun openCatalogAsync(
        dbPath: String,
        firebirdHome: String,
        onOpened: (Result<OpenedCatalog>) -> Unit,
    ) {
        dbExecutor.execute {
            var handle = 0L
            try {
                handle = openCatalog(dbPath, firebirdHome)
                val opened = OpenedCatalog(
                    handle = handle,
                    version = dbVersion(handle),
                    readOnly = dbReadOnly(handle),
                    volumes = volumes(handle),
                )
                onOpened(Result.success(opened))
            } catch (e: Throwable) {
                if (handle != 0L) {
                    try { closeCatalog(handle) } catch (closeError: Throwable) {
                        Log.e("VVVdroid", "Could not close partially opened catalog", closeError)
                    }
                }
                onOpened(Result.failure(e))
            }
        }
    }

    /**
     * Detaches on [dispatcher], after earlier database calls have finished.
     * [onClosed] runs only after the native handle and private copy are safe
     * to release; it must not call back into an attached catalog.
     */
    fun closeCatalogAsync(handle: Long, onClosed: () -> Unit = {}) {
        dbExecutor.execute {
            try {
                closeCatalog(handle)
                onClosed()
            } catch (e: Throwable) {
                // Do not report success or delete a private copy if detach
                // failed. Process teardown is the final native safety net.
                Log.e("VVVdroid", "Could not close catalog", e)
            }
        }
    }

    /** Must be called on [dispatcher]. Throws IllegalStateException on failure. */
    external fun openCatalog(dbPath: String, firebirdHome: String): Long

    /** Must be called on [dispatcher]. */
    external fun closeCatalog(handle: Long)

    /** Returns all volumes; each row = [id, name, description, physicalPath, catalogDate, lastUpdateDate]. */
    external fun listVolumes(handle: Long): Array<Array<String?>>

    /**
     * Returns the DB_VERSION of the catalog: 23-25 are readable (the desktop
     * upgrades older schemas; 25 adds nullable VOLUMES.TOTAL_SPACE/FREE_SPACE).
     * The app displays whatever it finds and never enforces a fixed number.
     */
    external fun dbVersion(handle: Long): String

    /**
     * True when the catalog's header page carries the persistent read-only
     * flag (hdr_read_only): the engine then provably writes nothing at all.
     * False = read-write catalog: opening it may modify the file
     * (transaction-inventory updates, garbage collection) and file syncers
     * would re-transfer it. A catalog can be flagged read-only once on the
     * PC, e.g. `gfix -mode read_only catalog.vvv`.
     */
    external fun dbReadOnly(handle: Long): Boolean

    /**
     * Header page of a catalog file, read directly (no engine attach).
     *
     * Needed because attaching a read-write catalog already modifies it: the
     * read-only flag has to be known *before* deciding how to open the file.
     */
    data class HeaderInfo(
        val flags: Int,
        val pageSize: Int,
        val odsMajor: Int,
        val odsMinor: Int,
    ) {
        /** hdr_read_only (0x20): the engine provably writes nothing at all. */
        val readOnly: Boolean get() = (flags and 0x20) != 0

        val format: String get() = "ODS $odsMajor.$odsMinor"
    }

    private external fun nativeHeader(path: String): IntArray

    /**
     * Returns the header info when [path] is a Firebird database, null when
     * the file is missing, unreadable, or not a database.
     */
    fun header(path: String): HeaderInfo? {
        val v = nativeHeader(path)
        if (v.size < 5 || v[0] != 1) return null
        return HeaderInfo(flags = v[1], pageSize = v[2], odsMajor = v[3], odsMinor = v[4])
    }

    fun volumes(handle: Long): List<Volume> {
        val base = listVolumes(handle).map { row ->
            Volume(
                id = row[0]?.toLongOrNull() ?: 0L,
                name = row[1].orEmpty(),
                description = row[2],
                physicalPath = row[3],
                catalogDate = row[4],
                lastUpdateDate = row[5],
            )
        }
        // TOTAL_SPACE/FREE_SPACE arrived with schema 25; older catalogs lack
        // the columns, so don't even issue that query for them.
        val version = dbVersion(handle).trim().toIntOrNull()
        if (version == null || version < 25) return base

        val spaces = query(
            handle,
            "SELECT CAST(VOLUME_ID AS VARCHAR(20)), CAST(TOTAL_SPACE AS VARCHAR(20)), " +
                    "CAST(FREE_SPACE AS VARCHAR(20)) FROM VOLUMES"
        ).associate { row ->
            row[0]!!.toLong() to (row[1]?.toLongOrNull() to row[2]?.toLongOrNull())
        }
        return base.map { volume ->
            val space = spaces[volume.id]
            volume.copy(totalSpace = space?.first, freeSpace = space?.second)
        }
    }

    /** One path row, used to rebuild display paths for search results. */
    data class PathNode(val volumeId: Long, val name: String, val fatherId: Long?)

    /** One file found by [search]. */
    data class SearchHit(
        val id: Long,
        val name: String,
        val size: Long?,
        val date: String?,
        val ext: String?,
        val volumeName: String,
        val folderPath: String,
    )

    /** Tags stored by the desktop catalog scanner in FILES_AUDIO_METADATA. */
    data class AudioMetadata(
        val title: String?,
        val artist: String?,
        val album: String?,
        val year: Int?,
        val comment: String?,
        val number: Int?,
        val genre: String?,
        val bitrate: Int?,
        val sampleRate: Int?,
        val channels: Int?,
        val lengthSeconds: Int?,
    )

    private external fun nativeQuery(handle: Long, sql: String): Array<Array<String?>>

    /** Generic string query (see nativeQuery); SQL is built only from ids. */
    fun query(handle: Long, sql: String): List<List<String?>> =
        nativeQuery(handle, sql).map { it.toList() }

    /** PATH_ID of a volume's synthetic root folder (empty name, no parent). */
    fun rootPathId(handle: Long, volumeId: Long): Long =
        query(
            handle,
            "SELECT CAST(PATH_ID AS VARCHAR(20)) FROM PATHS " +
                    "WHERE VOLUME_ID = $volumeId AND FATHER_ID IS NULL"
        ).first()[0]!!.toLong()

    /**
     * Contents of one folder: sub-folders first, then files.
     *
     * Every folder also has a row in FILES whose PATH_FILE_ID points to its
     * own PATHS.PATH_ID, so those rows are excluded from the file query;
     * folder names come from PATHS (the authoritative tree).
     *
     * When [includeFolderSizes] is true, one recursive CTE computes the size
     * of every direct child at once (same query shape as eVVVolved). Calling
     * SP_GET_PHYS_FOLDER_SIZE_RECURSE once per child would scan FILES once per
     * child because FILES.PATH_ID has no index.
     */
    fun entries(
        handle: Long,
        volumeId: Long,
        parentId: Long,
        includeFolderSizes: Boolean = true,
    ): List<Entry> {
        val folderRows = query(
            handle,
            "SELECT CAST(PATH_ID AS VARCHAR(20)), CAST(PATH_NAME AS VARCHAR(1000)) " +
                    "FROM PATHS WHERE VOLUME_ID = $volumeId AND FATHER_ID = $parentId " +
                    "ORDER BY UPPER(PATH_NAME)"
        )
        val sizes = if (includeFolderSizes) {
            childFolderSizes(handle, volumeId, parentId)
        } else {
            emptyMap()
        }
        val folders = folderRows.map {
            Entry(
                id = it[0]!!.toLong(),
                name = it[1].orEmpty(),
                isFolder = true,
                size = if (includeFolderSizes) sizes[it[0]!!.toLong()] ?: 0L else null,
                date = null,
                ext = null,
            )
        }

        val files = query(
            handle,
            "SELECT CAST(FILE_ID AS VARCHAR(20)), CAST(FILE_NAME AS VARCHAR(1000)), " +
                    "CAST(FILE_SIZE AS VARCHAR(20)), CAST(FILE_DATETIME AS VARCHAR(32)), FILE_EXT " +
                    "FROM FILES WHERE PATH_ID = $parentId AND PATH_FILE_ID IS NULL " +
                    "ORDER BY UPPER(FILE_NAME)"
        ).map {
            Entry(
                id = it[0]!!.toLong(),
                name = it[1].orEmpty(),
                isFolder = false,
                size = it[2]?.toLongOrNull(),
                date = it[3]?.take(19),
                ext = it[4]?.takeIf { e -> e.isNotBlank() },
            )
        }
        return folders + files
    }

    /** Recursive byte size of each direct child folder of [parentId]. The
     *  result contains only roots that have at least one joined FILES row;
     *  callers use 0 B for the rest (empty folders or a NULL size). */
    private fun childFolderSizes(handle: Long, volumeId: Long, parentId: Long): Map<Long, Long> =
        query(
            handle,
            "WITH RECURSIVE TREE (ROOT_ID, PATH_ID) AS (" +
                    "  SELECT P.PATH_ID, P.PATH_ID FROM PATHS P " +
                    "  WHERE P.VOLUME_ID = $volumeId AND P.FATHER_ID = $parentId " +
                    "  UNION ALL " +
                    "  SELECT T.ROOT_ID, P.PATH_ID FROM PATHS P " +
                    "  JOIN TREE T ON P.FATHER_ID = T.PATH_ID" +
                    ") " +
                    "SELECT CAST(T.ROOT_ID AS VARCHAR(20)), " +
                    "CAST(CAST(COALESCE(SUM(F.FILE_SIZE), 0) AS BIGINT) AS VARCHAR(20)) " +
                    "FROM TREE T JOIN FILES F ON F.PATH_ID = T.PATH_ID " +
                    "GROUP BY T.ROOT_ID"
        ).associate { row ->
            row[0]!!.toLong() to (row[1]?.toLongOrNull() ?: 0L)
        }

    /** Audio tags for [fileId], or null when the catalog has no metadata row.
     *  Zero numeric values mean "not recorded" except length, which the
     *  desktop dialog always displays. */
    fun audioMetadata(handle: Long, fileId: Long): AudioMetadata? {
        val row = query(
            handle,
            "SELECT TRACK_TITLE, TRACK_ARTIST, TRACK_ALBUM, " +
                    "CAST(TRACK_YEAR AS VARCHAR(20)), TRACK_COMMENT, " +
                    "CAST(TRACK_NUMBER AS VARCHAR(20)), TRACK_GENRE, " +
                    "CAST(TRACK_BITRATE AS VARCHAR(20)), " +
                    "CAST(TRACK_SAMPLE_RATE AS VARCHAR(20)), " +
                    "CAST(TRACK_CHANNELS AS VARCHAR(20)), " +
                    "CAST(TRACK_LENGTH AS VARCHAR(20)) " +
                    "FROM FILES_AUDIO_METADATA WHERE FILE_ID = $fileId"
        ).firstOrNull() ?: return null

        fun text(index: Int): String? = row[index]?.takeIf { it.isNotBlank() }
        fun number(index: Int): Int? = row[index]?.toIntOrNull()
        fun nonzero(index: Int): Int? = number(index)?.takeIf { it != 0 }

        return AudioMetadata(
            title = text(0),
            artist = text(1),
            album = text(2),
            year = nonzero(3),
            comment = text(4),
            number = nonzero(5),
            genre = text(6),
            bitrate = nonzero(7),
            sampleRate = nonzero(8),
            channels = nonzero(9),
            lengthSeconds = number(10),
        )
    }

    /**
     * All PATHS rows keyed by id. Loaded once per search: 4k paths for the
     * test catalog, cheap compared to the result query.
     */
    private fun pathIndex(handle: Long): Map<Long, PathNode> =
        query(
            handle,
            "SELECT CAST(PATH_ID AS VARCHAR(20)), CAST(VOLUME_ID AS VARCHAR(20)), " +
                    "CAST(PATH_NAME AS VARCHAR(1000)), CAST(FATHER_ID AS VARCHAR(20)) " +
                    "FROM PATHS"
        ).associate { row ->
            row[0]!!.toLong() to PathNode(
                volumeId = row[1]!!.toLong(),
                name = row[2].orEmpty(),
                fatherId = row[3]?.toLongOrNull(),
            )
        }

    /** "folder / subfolder" for a path id, without the volume root. */
    private fun folderPath(index: Map<Long, PathNode>, pathId: Long): String {
        val parts = ArrayDeque<String>()
        var node = index[pathId]
        var guard = 0
        while (node != null && guard++ < 1024) {
            if (node.name.isNotBlank()) parts.addFirst(node.name)
            node = node.fatherId?.let(index::get)
        }
        return parts.joinToString(" / ")
    }

    /**
     * File-name search across all volumes. [term] is inserted as a SQL string
     * literal (single quotes doubled), never concatenated unescaped.
     * Returns at most [limit] hits; callers show a "first N" hint.
     */
    fun search(handle: Long, term: String, limit: Int = 500): List<SearchHit> {
        val needle = term.trim().take(200)
        if (needle.isEmpty()) return emptyList()
        val escaped = needle.replace("'", "''")

        val rows = query(
            handle,
            "SELECT FIRST $limit CAST(FILE_ID AS VARCHAR(20)), " +
                    "CAST(FILE_NAME AS VARCHAR(1000)), CAST(FILE_SIZE AS VARCHAR(20)), " +
                    "CAST(FILE_DATETIME AS VARCHAR(32)), FILE_EXT, CAST(PATH_ID AS VARCHAR(20)) " +
                    "FROM FILES WHERE PATH_FILE_ID IS NULL " +
                    "AND UPPER(FILE_NAME) CONTAINING UPPER('$escaped') " +
                    "ORDER BY UPPER(FILE_NAME)"
        )
        if (rows.isEmpty()) return emptyList()

        val paths = pathIndex(handle)
        val volumeNames = volumes(handle).associate { it.id to it.name }

        return rows.map { row ->
            val pathId = row[5]!!.toLong()
            val node = paths[pathId]
            SearchHit(
                id = row[0]!!.toLong(),
                name = row[1].orEmpty(),
                size = row[2]?.toLongOrNull(),
                date = row[3]?.take(19),
                ext = row[4]?.takeIf { it.isNotBlank() },
                volumeName = node?.let { volumeNames[it.volumeId] }.orEmpty(),
                folderPath = folderPath(paths, pathId),
            )
        }
    }
}
