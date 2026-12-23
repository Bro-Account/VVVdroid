package com.vvvdroid.app

import android.util.Log
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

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
    private val closeRetryExecutor = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "VVVdroid-close-retry").apply { isDaemon = true }
    }

    // Process-wide ownership: only this attachment may be queried, and a new
    // open closes it on the same worker before attaching the next catalog.
    @Volatile
    private var owned: OwnedCatalog? = null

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
        /** VIRTUAL_FILES row behind a virtual-view entry (null elsewhere). */
        val virtualFileId: Long? = null,
        /** Virtual folder a virtual-view folder row opens (null for files). */
        val virtualFolderId: Long? = null,
    )

    /** One node of the catalog's second, user-made folder tree. */
    data class VirtualFolder(
        val id: Long,
        val name: String,
        val fatherId: Long?,
        /** Physical PATHS row this node mirrors, if any. */
        val physPathId: Long?,
    )

    init {
        System.loadLibrary("vvvdroid")
    }

    /** Identity token for one attachment. Native pointer reuse can never make
     *  a stale UI session look current after a later open. */
    class CatalogSession internal constructor(val nativeHandle: Long)

    data class OpenedCatalog(
        val session: CatalogSession,
        val version: String,
        val readOnly: Boolean,
        val volumes: List<Volume>,
    )

    sealed interface OpenResult {
        data class Success(val catalog: OpenedCatalog) : OpenResult
        data class Failure(
            val error: Throwable,
            val privateCopyRetained: Boolean,
            val nativeCleanupPending: Boolean,
        ) : OpenResult
    }

    private data class OwnedCatalog(
        val session: CatalogSession,
        val privateCopyPath: String?,
    )

    /** True when [session] is still the process-wide current attachment. */
    fun isCurrent(session: CatalogSession): Boolean = owned?.session === session

    private fun requireCurrent(session: CatalogSession) {
        check(owned?.session === session) { "catalog is no longer current" }
    }

    /** Must only be called on [dispatcher]. Leaves [catalog] owned on failure. */
    private fun closeOwned(catalog: OwnedCatalog): Boolean {
        if (owned?.session !== catalog.session) return true
        return try {
            closeCatalog(catalog.session.nativeHandle)
            owned = null
            catalog.privateCopyPath?.let { path -> File(path).delete() }
            true
        } catch (e: Throwable) {
            Log.e("VVVdroid", "Could not close catalog; retaining handle for retry", e)
            false
        }
    }

    private fun scheduleCloseRetry(catalog: OwnedCatalog, attempt: Int = 0) {
        val delayMs = 250L shl attempt.coerceAtMost(4)
        closeRetryExecutor.schedule({
            dbExecutor.execute {
                if (owned?.session !== catalog.session) return@execute
                if (!closeOwned(catalog)) {
                    // Keep ownership reachable and retry for the lifetime of
                    // the process; a later open also attempts the close first.
                    scheduleCloseRetry(catalog, attempt + 1)
                }
            }
        }, delayMs, TimeUnit.MILLISECONDS)
    }

    /**
     * Opens and initializes a catalog on [dispatcher]. The previous owned
     * attachment is closed first, so rapid requests cannot overlap. The
     * callback also runs there; failures retain an attached handle and its
     * private copy safely until a retry succeeds.
     */
    fun openCatalogAsync(
        target: CatalogTarget,
        firebirdHome: String,
        privateCopyPath: String? = null,
        onOpened: (OpenResult) -> Unit,
    ) {
        dbExecutor.execute {
            val result = try {
                val previous = owned
                if (previous != null && !closeOwned(previous)) {
                    scheduleCloseRetry(previous)
                    OpenResult.Failure(
                        IllegalStateException("The previous catalog could not be closed."),
                        privateCopyRetained = false,
                        nativeCleanupPending = true,
                    )
                } else {
                    val nativeHandle = when (target) {
                        is CatalogTarget.Local ->
                            openCatalog(target.path, firebirdHome, ATTACH_PLAIN)
                        is CatalogTarget.Server -> openServerCatalog(
                            target.connectionString, firebirdHome,
                            target.user, target.password,
                        )
                    }
                    val session = CatalogSession(nativeHandle)
                    val current = OwnedCatalog(session, privateCopyPath)
                    owned = current
                    try {
                        initializationError(nativeHandle)?.let { throw IllegalStateException(it) }
                        val opened = OpenedCatalog(
                            session = session,
                            version = dbVersion(nativeHandle),
                            readOnly = dbReadOnly(nativeHandle),
                            volumes = volumes(session),
                        )
                        OpenResult.Success(opened)
                    } catch (e: Throwable) {
                        val retained = !closeOwned(current)
                        if (retained) scheduleCloseRetry(current)
                        OpenResult.Failure(
                            e,
                            privateCopyRetained = retained && current.privateCopyPath != null,
                            nativeCleanupPending = retained,
                        )
                    }
                }
            } catch (e: Throwable) {
                // openCatalog only throws before returning an owned handle.
                OpenResult.Failure(
                    e,
                    privateCopyRetained = false,
                    nativeCleanupPending = false,
                )
            }
            try {
                onOpened(result)
            } catch (e: Throwable) {
                Log.e("VVVdroid", "Catalog open callback failed", e)
            }
        }
    }

    /**
     * Closes the process-owned attachment on [dispatcher], after earlier
     * database calls finish. A stale handle never closes a newer catalog.
     * [onClosed] receives false on detach failure; ownership is retained and
     * retried instead of being lost.
     */
    fun closeCatalogAsync(session: CatalogSession, onClosed: (Boolean) -> Unit = {}) {
        dbExecutor.execute {
            val current = owned
            val closed = if (current == null || current.session !== session) {
                true
            } else {
                val ok = closeOwned(current)
                if (!ok) scheduleCloseRetry(current)
                ok
            }
            try {
                onClosed(closed)
            } catch (e: Throwable) {
                Log.e("VVVdroid", "Catalog close callback failed", e)
            }
        }
    }

    /**
     * Must be called on [dispatcher]. Returns an owned handle even when attach
     * or transaction startup failed; [initializationError] carries the reason.
     *
     * [attachMode] mirrors the desktop's mode flip, which travels in the
     * attach DPB (see vvvdroid_jni.cpp): the engine rewrites the header's
     * read-only flag as part of the attach, needing exclusive access.
     */
    external fun openCatalog(dbPath: String, firebirdHome: String, attachMode: Int): Long

    /** Attaches a remote catalog with credentials (plain attach: the
     *  read-only-mode DPB item is never sent to a server). */
    external fun openServerCatalog(
        connectionString: String,
        firebirdHome: String,
        user: String,
        password: String,
    ): Long

    /** Plain attach: the header's read-only flag governs (viewing only). */
    const val ATTACH_PLAIN = 0

    /** Force read-write: the scanner's RO→RW header flip. */
    const val ATTACH_READ_WRITE = 1

    /** Force read-only: restores the flag after a scan. */
    const val ATTACH_READ_ONLY = 2

    /** Attach/transaction error retained on a returned handle, if any. */
    external fun initializationError(handle: Long): String?

    /** Must be called on [dispatcher]. */
    external fun closeCatalog(handle: Long)

    // -- Write bridge (cataloging round) --------------------------------------
    // Every call must run on [dispatcher] like all other native calls.

    /** Starts the scanner's write transaction on the attached catalog. */
    external fun beginWrite(handle: Long)

    /** Commits the write transaction. */
    external fun commitWrite(handle: Long)

    /** Rolls the write transaction back. */
    external fun rollbackWrite(handle: Long)

    /**
     * Runs parameterized DML on the write transaction and returns
     * [inserts, updates, deletes] from the engine's statement info.
     * [types] carries one binding character per placeholder:
     * 's' string, 'i' 64-bit integer, 't' "YYYY-MM-DD HH:MM:SS" timestamp,
     * 'n' SQL NULL.
     */
    external fun executeUpdate(
        handle: Long,
        sql: String,
        params: Array<String?>,
        types: String,
    ): IntArray

    /**
     * Prepares [sql] once on the write transaction and returns a statement
     * index for repeated [executePrepared] calls — the scanner's per-row
     * path, avoiding a prepare/describe per row. Statements are freed
     * automatically on commit, rollback and close.
     */
    external fun prepareUpdate(handle: Long, sql: String, types: String): Int

    /** Executes a prepared statement with fresh parameter values. */
    external fun executePrepared(
        handle: Long,
        statement: Int,
        params: Array<String?>,
    ): IntArray

    /** Raw-handle string query for tooling that manages its own attachment
     *  (the scan probe); deliberately bypasses the process-wide session
     *  checks. The SQL must follow nativeQuery's all-character contract. */
    fun queryHandle(handle: Long, sql: String): List<List<String?>> =
        nativeQuery(handle, sql).map { it.toList() }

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

    fun volumes(session: CatalogSession): List<Volume> {
        requireCurrent(session)
        val handle = session.nativeHandle
        val base = listVolumes(handle).map { row ->
            Volume(
                id = row[0]?.toLongOrNull() ?: 0L,
                name = row[1].orEmpty(),
                description = row[2],
                physicalPath = row[3],
                // Catalog timestamps have second precision in the UI; the
                // SQL CAST adds Firebird's fractional ".0000" suffix.
                catalogDate = row[4]?.take(19),
                lastUpdateDate = row[5]?.take(19),
            )
        }
        // TOTAL_SPACE/FREE_SPACE arrived with schema 25; older catalogs lack
        // the columns, so don't even issue that query for them.
        val version = dbVersion(handle).trim().toIntOrNull()
        if (version == null || version < 25) return base

        val spaces = query(
            session,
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
    data class PathNode(
        val id: Long,
        val volumeId: Long,
        val name: String,
        val fatherId: Long?,
    )

    /** One file or folder found by [search]. Folder hits carry [id] = PATH_ID
     *  and the path of their parent in [folderPath]. */
    data class SearchHit(
        val id: Long,
        val name: String,
        val size: Long?,
        val date: String?,
        val ext: String?,
        val volumeName: String,
        val folderPath: String,
        val isFolder: Boolean = false,
        val locationId: Long = -1,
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
    fun query(session: CatalogSession, sql: String): List<List<String?>> {
        requireCurrent(session)
        return nativeQuery(session.nativeHandle, sql).map { it.toList() }
    }

    /** PATH_ID of a volume's synthetic root folder (empty name, no parent). */
    fun rootPathId(session: CatalogSession, volumeId: Long): Long {
        requireCurrent(session)
        return query(
            session,
            "SELECT CAST(PATH_ID AS VARCHAR(20)) FROM PATHS " +
                    "WHERE VOLUME_ID = $volumeId AND FATHER_ID IS NULL"
        ).first()[0]!!.toLong()
    }

    /** Files, folders and total file bytes of one volume (the details dialog). */
    data class ObjectCounts(val files: Long, val folders: Long, val size: Long)

    /**
     * Counts the objects of [volumeId]: plain files plus real folders.
     * Same query shape as the desktop's volume information: one recursive
     * walk of the volume's path tree joined to FILES. Folder rows in FILES
     * carry their own PATHS id in PATH_FILE_ID, so files = rows - folders.
     * Root rows have no FILES row of their own and only seed the walk.
     */
    fun objectCounts(session: CatalogSession, volumeId: Long): ObjectCounts {
        requireCurrent(session)
        val row = query(
            session,
            "WITH RECURSIVE TREE (PATH_ID) AS (" +
                    "  SELECT PATH_ID FROM PATHS " +
                    "  WHERE VOLUME_ID = $volumeId AND FATHER_ID IS NULL" +
                    "  UNION ALL" +
                    "  SELECT P.PATH_ID FROM PATHS P JOIN TREE T ON P.FATHER_ID = T.PATH_ID" +
                    ") " +
                    "SELECT CAST(COUNT(*) AS VARCHAR(20)), " +
                    "CAST(COUNT(F.PATH_FILE_ID) AS VARCHAR(20)), " +
                    "CAST(COALESCE(SUM(F.FILE_SIZE), 0) AS VARCHAR(20)) " +
                    "FROM TREE T JOIN FILES F ON F.PATH_ID = T.PATH_ID"
        ).first()
        val folders = row[1]!!.toLong()
        return ObjectCounts(
            files = row[0]!!.toLong() - folders,
            folders = folders,
            size = row[2]?.toLongOrNull() ?: 0L,
        )
    }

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
        session: CatalogSession,
        volumeId: Long,
        parentId: Long,
        includeFolderSizes: Boolean = true,
    ): List<Entry> {
        requireCurrent(session)
        val folderRows = query(
            session,
            "SELECT CAST(PATH_ID AS VARCHAR(20)), CAST(PATH_NAME AS VARCHAR(1000)) " +
                    "FROM PATHS WHERE VOLUME_ID = $volumeId AND FATHER_ID = $parentId " +
                    "ORDER BY UPPER(PATH_NAME)"
        )
        val sizes = if (includeFolderSizes) {
            childFolderSizes(session, volumeId, parentId)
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
            session,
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

    private const val VIRTUAL_FOLDER_COLUMNS =
        "SELECT CAST(PATH_ID AS VARCHAR(20)), CAST(PATH AS VARCHAR(1000)), " +
                "CAST(FATHER_ID AS VARCHAR(20)), CAST(PHYS_PATH_ID AS VARCHAR(20)) " +
                "FROM VIRTUAL_PATHS"

    /**
     * Roots ([fatherId] null) or children of one node of the virtual folder
     * tree. Same query as the desktop's virtual view (`UPPER(PATH)` order).
     */
    fun virtualFolders(session: CatalogSession, fatherId: Long?): List<VirtualFolder> {
        requireCurrent(session)
        val filter = if (fatherId == null) "FATHER_ID IS NULL" else "FATHER_ID = $fatherId"
        return query(
            session,
            "$VIRTUAL_FOLDER_COLUMNS WHERE $filter ORDER BY UPPER(PATH)"
        ).map(::virtualFolderOf)
    }

    /** One node of the virtual tree, or null when it no longer exists. */
    fun virtualFolder(session: CatalogSession, id: Long): VirtualFolder? {
        requireCurrent(session)
        return query(
            session,
            "$VIRTUAL_FOLDER_COLUMNS WHERE PATH_ID = $id"
        ).firstOrNull()?.let(::virtualFolderOf)
    }

    /** Stored description of one file, or null. */
    fun fileDescription(session: CatalogSession, fileId: Long): String? {
        requireCurrent(session)
        return query(
            session,
            "SELECT FILE_DESCRIPTION FROM FILES WHERE FILE_ID = $fileId"
        ).firstOrNull()?.get(0)
    }

    private fun virtualFolderOf(row: List<String?>) = VirtualFolder(
        id = row[0]!!.toLong(),
        name = row[1].orEmpty(),
        fatherId = row[2]?.toLongOrNull(),
        physPathId = row[3]?.toLongOrNull(),
    )

    /**
     * Contents of one virtual folder: subfolders of the virtual tree, then
     * the VIRTUAL_FILES entries joined to their physical FILES row.
     *
     * A folder entry is one whose VIRTUAL_PATH_FILE_ID is set (the same rule
     * as the desktop's IsFolder): it opens that mirrored virtual folder.
     * Duplicate folder rows - same-named physical folders from different
     * volumes - collapse to the first one, exactly like the desktop list.
     */
    fun virtualEntries(session: CatalogSession, folderId: Long): List<Entry> {
        requireCurrent(session)
        val subfolders = query(
            session,
            "SELECT CAST(PATH_ID AS VARCHAR(20)), CAST(PATH AS VARCHAR(1000)) " +
                    "FROM VIRTUAL_PATHS WHERE FATHER_ID = $folderId ORDER BY UPPER(PATH)"
        ).map {
            Entry(
                id = it[0]!!.toLong(),
                name = it[1].orEmpty(),
                isFolder = true,
                size = null,
                date = null,
                ext = null,
                virtualFolderId = it[0]!!.toLong(),
            )
        }
        // Every virtual folder also has a marker row in its father's
        // VIRTUAL_FILES list (desktop shows it in the list pane, the tree
        // separately). The single Android list already shows the tree
        // children, so those marker rows would only duplicate them.
        val childIds = subfolders.mapTo(mutableSetOf()) { it.id }
        val rows = query(
            session,
            "SELECT CAST(VF.FILE_ID AS VARCHAR(20)), " +
                    "CAST(VF.PHYSICAL_FILE_ID AS VARCHAR(20)), " +
                    "CAST(VF.VIRTUAL_PATH_FILE_ID AS VARCHAR(20)), " +
                    "CAST(F.FILE_NAME AS VARCHAR(1000)), " +
                    "CAST(F.FILE_SIZE AS VARCHAR(20)), " +
                    "CAST(F.FILE_DATETIME AS VARCHAR(32)), F.FILE_EXT " +
                    "FROM VIRTUAL_FILES VF INNER JOIN FILES F " +
                    "ON VF.PHYSICAL_FILE_ID = F.FILE_ID " +
                    "WHERE VF.VIRTUAL_PATH_ID = $folderId " +
                    "ORDER BY UPPER(F.FILE_NAME), VF.VIRTUAL_PATH_FILE_ID DESC"
        )
        val entries = mutableListOf<Entry>()
        var previousFolderName: String? = null
        for (row in rows) {
            val target = row[2]?.toLongOrNull()
            val isFolder = target != null
            if (isFolder && target in childIds) continue
            val name = row[3].orEmpty()
            if (isFolder && name == previousFolderName) continue
            previousFolderName = if (isFolder) name else null
            entries += Entry(
                id = if (isFolder) target!! else row[1]?.toLongOrNull() ?: continue,
                name = name,
                isFolder = isFolder,
                size = row[4]?.toLongOrNull(),
                date = row[5]?.take(19),
                ext = row[6]?.takeIf { it.isNotBlank() },
                virtualFileId = row[0]?.toLongOrNull(),
                virtualFolderId = target,
            )
        }
        // Folders first like every other listing; both parts keep the
        // query's name order.
        val (entryFolders, files) = entries.partition { it.isFolder }
        return subfolders + entryFolders + files
    }

    /** Recursive byte size of each direct child folder of [parentId]. The
     *  result contains only roots that have at least one joined FILES row;
     *  callers use 0 B for the rest (empty folders or a NULL size). */
    private fun childFolderSizes(
        session: CatalogSession,
        volumeId: Long,
        parentId: Long,
    ): Map<Long, Long> = query(
        session,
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
    fun audioMetadata(session: CatalogSession, fileId: Long): AudioMetadata? {
        requireCurrent(session)
        val row = query(
            session,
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
     * Resolves path rows per hit instead of loading every PATHS row: on a
     * multi-million-file catalog the whole-table map is the search's
     * biggest allocation and can get the process killed. The cache keeps
     * each distinct path (and its ancestors) to one primary-key lookup.
     */
    private class PathResolver(private val session: CatalogSession) {
        private val cache = HashMap<Long, PathNode?>()

        private companion object {
            /** IN-list size per lookup: one statement stays small. */
            const val CHUNK = 400
        }

        /**
         * Resolves [ids] and their ancestor chains in batched primary-key
         * lookups: one query per tree level (plus one per [CHUNK] ids)
         * instead of one query per node, which matters when a page carries
         * hits from hundreds of folders. Missing ids are cached as absent
         * so [node] does not query them again.
         */
        fun prefetch(ids: Collection<Long>) {
            var pending = ids.toSet() - cache.keys
            var guard = 0
            while (pending.isNotEmpty() && guard++ < 1024) {
                val fathers = HashSet<Long>()
                for (chunk in pending.chunked(CHUNK)) {
                    val found = query(
                        session,
                        "SELECT CAST(PATH_ID AS VARCHAR(20)), " +
                                "CAST(VOLUME_ID AS VARCHAR(20)), " +
                                "CAST(PATH_NAME AS VARCHAR(1000)), " +
                                "CAST(FATHER_ID AS VARCHAR(20)) " +
                                "FROM PATHS WHERE PATH_ID IN (${chunk.joinToString(",")})"
                    )
                    for (row in found) {
                        val id = row[0]!!.toLong()
                        val fatherId = row[3]?.toLongOrNull()
                        cache[id] = PathNode(
                            id = id,
                            volumeId = row[1]!!.toLong(),
                            name = row[2].orEmpty(),
                            fatherId = fatherId,
                        )
                        if (fatherId != null) fathers.add(fatherId)
                    }
                    for (id in chunk) if (!cache.containsKey(id)) cache[id] = null
                }
                pending = fathers.filter { !cache.containsKey(it) }.toSet()
            }
        }

        fun node(id: Long): PathNode? {
            if (cache.containsKey(id)) return cache[id]
            val found = query(
                session,
                "SELECT CAST(PATH_ID AS VARCHAR(20)), CAST(VOLUME_ID AS VARCHAR(20)), " +
                        "CAST(PATH_NAME AS VARCHAR(1000)), CAST(FATHER_ID AS VARCHAR(20)) " +
                        "FROM PATHS WHERE PATH_ID = $id"
            ).firstOrNull()?.let { row ->
                PathNode(
                    id = id,
                    volumeId = row[1]!!.toLong(),
                    name = row[2].orEmpty(),
                    fatherId = row[3]?.toLongOrNull(),
                )
            }
            cache[id] = found
            return found
        }

        /** "folder / subfolder" for a path id, without the volume root. */
        fun folderPath(pathId: Long): String {
            val parts = ArrayDeque<String>()
            var node = node(pathId)
            var guard = 0
            while (node != null && guard++ < 1024) {
                if (node.name.isNotBlank()) parts.addFirst(node.name)
                node = node.fatherId?.let { node(it) }
            }
            return parts.joinToString(" / ")
        }

        /** The parent's display path: a folder hit's name is the folder itself. */
        fun parentFolderPath(pathId: Long): String =
            node(pathId)?.fatherId?.let { folderPath(it) }.orEmpty()

        /** Root first, then each child down to [pathId] (for navigating to a
         *  search hit). */
        fun chain(pathId: Long): List<PathNode> {
            val out = ArrayDeque<PathNode>()
            var node = node(pathId)
            var guard = 0
            while (node != null && guard++ < 1024) {
                out.addFirst(node)
                node = node.fatherId?.let { node(it) }
            }
            return out.toList()
        }
    }

    /** Ancestor chain of [pathId], root first (inclusive), for navigation. */
    fun pathChain(session: CatalogSession, pathId: Long): List<PathNode> {
        requireCurrent(session)
        return PathResolver(session).chain(pathId)
    }

    /** How the term is matched against the name, like the desktop's
     *  filename radio box (equal / starts with / contains). */
    enum class SearchMode { CONTAINS, STARTS_WITH, EXACT }

    /** Position of one page's last hit in the search order (location path,
     *  `UPPER(NAME)`, kind, id; kind 0 = file, 1 = folder): the next page
     *  starts strictly after it. Keyset paging - unlike OFFSET - cannot
     *  duplicate or skip rows when the catalog changes between requests. */
    data class SearchKey(
        val locationId: Long,
        val upperName: String,
        val kind: Int,
        val id: Long,
    )

    /** One search page and, when it was full, the key for the next one. */
    data class SearchPage(val hits: List<SearchHit>, val next: SearchKey?)

    /**
     * File and folder name search across all volumes. [term] is inserted as a
     * SQL string literal (single quotes doubled), never concatenated
     * unescaped; the keyset values also come from the engine itself, so its
     * UPPER() is the one that orders both pages. [after] continues a previous
     * page.
     */
    fun search(
        session: CatalogSession,
        term: String,
        limit: Int = 500,
        mode: SearchMode = SearchMode.CONTAINS,
        after: SearchKey? = null,
        volumeId: Long? = null,
        folderPathId: Long? = null,
        virtualFolderId: Long? = null,
    ): SearchPage {
        requireCurrent(session)
        val needle = term.trim().take(200)
        if (needle.isEmpty()) return SearchPage(emptyList(), null)
        val escaped = needle.replace("'", "''")
        // All modes compare the engine's UPPER() with the escaped literal;
        // CONTAINING treats % and _ literally, STARTS WITH and = do so by
        // nature - no wildcard escaping needed anywhere.
        fun matchOf(column: String): String = when (mode) {
            SearchMode.CONTAINS -> "UPPER($column) CONTAINING UPPER('$escaped')"
            SearchMode.STARTS_WITH -> "UPPER($column) STARTING WITH UPPER('$escaped')"
            SearchMode.EXACT -> "UPPER($column) = UPPER('$escaped')"
        }
        val afterCond = after?.let {
            val name = it.upperName.replace("'", "''")
            "(LOC_ID > ${it.locationId} OR (LOC_ID = ${it.locationId} AND " +
                    "(UPPER(NAME) > '$name' OR (UPPER(NAME) = '$name' AND " +
                    "(KIND > ${it.kind} OR (KIND = ${it.kind} AND ID > ${it.id}))))))"
        }
        // Scope: a folder means its whole subtree (a search that missed
        // subfolders would surprise), a volume means every path it owns. A
        // virtual folder is its virtual subtree: entries are reached through
        // VIRTUAL_FILES, so only file hits are produced there (the physical
        // folder branch has no meaning inside a user-made tree).
        val scopeCte = when {
            folderPathId != null ->
                "WITH RECURSIVE SUB (PATH_ID) AS (" +
                        "SELECT PATH_ID FROM PATHS WHERE PATH_ID = $folderPathId " +
                        "UNION ALL " +
                        "SELECT P.PATH_ID FROM PATHS P JOIN SUB S ON P.FATHER_ID = S.PATH_ID" +
                        ") "
            virtualFolderId != null ->
                "WITH RECURSIVE VSUB (PATH_ID) AS (" +
                        "SELECT PATH_ID FROM VIRTUAL_PATHS WHERE PATH_ID = $virtualFolderId " +
                        "UNION ALL " +
                        "SELECT VP.PATH_ID FROM VIRTUAL_PATHS VP " +
                        "JOIN VSUB VS ON VP.FATHER_ID = VS.PATH_ID" +
                        ") "
            else -> ""
        }
        // The folder's volume lets a scoped plan drive from the volume index;
        // every subtree path is in that volume anyway.
        val folderVolumeId = if (folderPathId != null) {
            query(
                session,
                "SELECT CAST(VOLUME_ID AS VARCHAR(20)) FROM PATHS WHERE PATH_ID = $folderPathId"
            ).firstOrNull()?.get(0)?.toLongOrNull()
        } else null
        val scoped = volumeId != null || folderPathId != null
        val fileFrom = when {
            virtualFolderId != null ->
                "FROM VIRTUAL_FILES VF JOIN FILES F ON VF.PHYSICAL_FILE_ID = F.FILE_ID "
            scoped -> "FROM FILES F JOIN PATHS P ON P.PATH_ID = F.PATH_ID "
            else -> "FROM FILES F "
        }
        val fileScope = when {
            virtualFolderId != null ->
                "AND VF.VIRTUAL_PATH_ID IN (SELECT PATH_ID FROM VSUB) "
            folderPathId != null -> "AND P.PATH_ID IN (SELECT PATH_ID FROM SUB) " +
                    (folderVolumeId?.let { "AND P.VOLUME_ID = $it " } ?: "")
            volumeId != null -> "AND P.VOLUME_ID = $volumeId "
            else -> ""
        }
        val folderScope = when {
            folderPathId != null -> "AND P.PATH_ID IN (SELECT PATH_ID FROM SUB) "
            volumeId != null -> "AND P.VOLUME_ID = $volumeId "
            else -> ""
        }
        // CONTAINS cannot use the name index, so a scoped search scans from
        // PATHS (volume index) and probes FILES by path instead of reading
        // every file and filtering afterwards. The optimizer does not pick
        // this by itself (it scans FILES in all scoped tests). The virtual
        // scope is already driven by VIRTUAL_FILES' own indexes.
        val filePlan = if (mode == SearchMode.CONTAINS && scoped) {
            " PLAN JOIN (P INDEX (FK_PATHS_VOLUMES), F INDEX (FK_FILES_PATHS))"
        } else ""
        // FILES carries folder rows too (PATH_FILE_ID points at their PATHS
        // entry). Kept inside the FILES branch, that marker makes the
        // optimizer prefer the FK index over the computed name index, which
        // turns a prefix range scan into a full table scan; for prefix and
        // exact matches it is therefore applied outside the union.
        val markerOutside = mode != SearchMode.CONTAINS
        val fileRows = if (markerOutside) "" else "F.PATH_FILE_ID IS NULL AND "
        val outerConds = buildList {
            afterCond?.let { add(it) }
            if (markerOutside) add("(KIND = 1 OR FILE_PATH_ID IS NULL)")
        }
        val outerWhere = if (outerConds.isEmpty()) "" else
            "WHERE ${outerConds.joinToString(" AND ")} "

        // One ordered stream of files and folders so keyset paging stays
        // stable across both kinds. LOC_ID is the folder the hit lives in
        // (a folder hit sits in its parent), so results group by folder in
        // path order - the catalog's depth-first order, which also keeps
        // each volume together. The volume name is resolved per hit
        // afterwards instead of joining VOLUMES into the scan: a per-row
        // volume join cost about a third of the query time on a test
        // catalog.
        //
        // In the virtual scope the same file can be reached through several
        // folders of the subtree, so its rows are DISTINCT; the physical
        // folder branch is left out (only file hits make sense there).
        val fileSelect = if (virtualFolderId != null) "SELECT DISTINCT " else "SELECT "
        val folderBranch = if (virtualFolderId != null) "" else
            "UNION ALL " +
                    "SELECT P.PATH_ID AS ID, P.PATH_NAME AS NAME, " +
                    "CAST(NULL AS BIGINT) AS SIZE, CAST(NULL AS TIMESTAMP) AS DT, " +
                    "CAST(NULL AS VARCHAR(10)) AS EXT, P.PATH_ID AS PATH_ID, 1 AS KIND, " +
                    "P.FATHER_ID AS LOC_ID, CAST(NULL AS BIGINT) AS FILE_PATH_ID " +
                    "FROM PATHS P " +
                    "WHERE P.FATHER_ID IS NOT NULL " +
                    "AND ${matchOf("P.PATH_NAME")} $folderScope"
        val rows = query(
            session,
            scopeCte +
                    "SELECT FIRST $limit CAST(ID AS VARCHAR(20)), " +
                    "CAST(NAME AS VARCHAR(1000)), CAST(SIZE AS VARCHAR(20)), " +
                    "CAST(DT AS VARCHAR(32)), EXT, CAST(PATH_ID AS VARCHAR(20)), " +
                    "CAST(KIND AS VARCHAR(4)), UPPER(NAME), CAST(LOC_ID AS VARCHAR(20)) FROM (" +
                    fileSelect + "F.FILE_ID AS ID, F.FILE_NAME AS NAME, F.FILE_SIZE AS SIZE, " +
                    "F.FILE_DATETIME AS DT, F.FILE_EXT AS EXT, F.PATH_ID AS PATH_ID, " +
                    "0 AS KIND, F.PATH_ID AS LOC_ID, F.PATH_FILE_ID AS FILE_PATH_ID " +
                    fileFrom +
                    "WHERE $fileRows ${matchOf("F.FILE_NAME")} $fileScope" +
                    filePlan +
                    folderBranch +
                    ") Q " +
                    outerWhere +
                    "ORDER BY LOC_ID, UPPER(NAME), KIND, ID"
        )
        if (rows.isEmpty()) return SearchPage(emptyList(), null)

        val paths = PathResolver(session)
        // One batched lookup per tree level instead of a query per hit.
        paths.prefetch(rows.map { it[5]!!.toLong() })
        val volumeNames = volumes(session).associate { it.id to it.name }

        val hits = rows.map { row ->
            val pathId = row[5]!!.toLong()
            val isFolder = row[6]?.toIntOrNull() == 1
            val node = paths.node(pathId)
            SearchHit(
                id = row[0]!!.toLong(),
                name = row[1].orEmpty(),
                size = row[2]?.toLongOrNull(),
                date = row[3]?.take(19),
                ext = row[4]?.takeIf { it.isNotBlank() },
                volumeName = node?.let { volumeNames[it.volumeId] }.orEmpty(),
                folderPath = if (isFolder) {
                    paths.parentFolderPath(pathId)
                } else {
                    paths.folderPath(pathId)
                },
                isFolder = isFolder,
                locationId = row[8]!!.toLong(),
            )
        }
        val next = if (rows.size >= limit) {
            SearchKey(
                locationId = rows.last()[8]!!.toLong(),
                upperName = rows.last()[7].orEmpty(),
                kind = rows.last()[6]?.toIntOrNull() ?: 0,
                id = rows.last()[0]!!.toLong(),
            )
        } else null
        return SearchPage(hits, next)
    }
}
