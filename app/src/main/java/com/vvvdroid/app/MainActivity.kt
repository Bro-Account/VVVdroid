package com.vvvdroid.app

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.provider.Settings
import android.system.Os
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.edit
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.UUID

class MainActivity : ComponentActivity() {

    private data class ViewRequest(val id: Long, val uri: Uri)

    /** A catalog handed over by another app (ACTION_VIEW), consumed by the UI. */
    private var pendingView by mutableStateOf<ViewRequest?>(null)
    private var nextViewId = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // Only the first activity in this process may remove all private
        // copies. A later activity can be a recreation while the previous
        // composition is still queuing its asynchronous native close.
        if (!cleanedOrphans) {
            cleanedOrphans = true
            val copies = File(filesDir, "catalogs").listFiles()
            for (f in copies.orEmpty()) if (f.isFile) f.delete()
        }
        // A VIEW intent is only new on a cold start; subsequent files from a
        // file manager arrive through onNewIntent.
        if (savedInstanceState == null) pendingView = viewRequest(intent)
        // Debug/automation entry points (used by scripts/emulator-test.ps1):
        //   adb shell am start -n com.vvvdroid.app/.MainActivity \
        //       -e vvv.catalog /sdcard/Download/x.vvv -e vvv.mode auto
        // modes: auto (ask when read-write), copy (always copy), inplace (never ask)
        setContent {
            App(
                activity = this,
                autoPath = intent?.getStringExtra(EXTRA_CATALOG),
                autoMode = intent?.getStringExtra(EXTRA_MODE) ?: MODE_AUTO,
                autoSearch = intent?.getStringExtra(EXTRA_SEARCH),
                autoProbe = intent?.getStringExtra(EXTRA_SCAN_PROBE),
                autoScanFolder = intent?.getStringExtra(EXTRA_SCAN_FOLDER),
                autoScanCatalog = intent?.getStringExtra(EXTRA_SCAN_CATALOG),
                autoScanName = intent?.getStringExtra(EXTRA_SCAN_NAME),
                autoUpdateFolder = intent?.getStringExtra(EXTRA_UPDATE_FOLDER),
                autoBenchFolder = intent?.getStringExtra(EXTRA_BENCH_FOLDER),
                viewUri = pendingView?.uri,
                viewEventId = pendingView?.id ?: -1L,
                onViewConsumed = { id ->
                    if (pendingView?.id == id) pendingView = null
                },
            )
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        viewRequest(intent)?.let { pendingView = it }
    }

    private fun viewRequest(intent: Intent?): ViewRequest? {
        val uri = intent?.takeIf { it.action == Intent.ACTION_VIEW }?.data ?: return null
        return ViewRequest(nextViewId++, uri)
    }

    companion object {
        private var cleanedOrphans = false
        const val EXTRA_CATALOG = "vvv.catalog"
        const val EXTRA_MODE = "vvv.mode"
        const val EXTRA_SEARCH = "vvv.search"
        // Debug-only automation hook; release builds ignore it.
        const val EXTRA_COPY_DELAY_MS = "vvv.copyDelayMs"
        // Debug-only cataloging bridge probe (0.8-dev round); see runScanProbe.
        const val EXTRA_SCAN_PROBE = "vvv.scanProbe"
        // Debug-only scan-engine exerciser (0.8-dev round); scans a folder
        // into a private copy of the catalog named by vvv.scanCatalog.
        const val EXTRA_SCAN_FOLDER = "vvv.scanFolder"
        const val EXTRA_SCAN_CATALOG = "vvv.scanCatalog"
        const val EXTRA_SCAN_NAME = "vvv.scanName"
        // Debug-only update-volume exerciser: re-scans (with mutations) a
        // volume created by vvv.scanFolder in a private copy of the catalog.
        const val EXTRA_UPDATE_FOLDER = "vvv.updateFolder"
        // Debug-only scan benchmark: times a FUSE scan, a no-op update and
        // an app-internal scan of the same tree.
        const val EXTRA_BENCH_FOLDER = "vvv.benchFolder"
        const val MODE_AUTO = "auto"
        const val MODE_COPY = "copy"
        const val MODE_INPLACE = "inplace"
    }
}

/** One level of the browse history (one screen per depth, KeePassDroid style). */
private sealed class Crumb(val title: String) {
    class Volume(val id: Long, val rootId: Long, title: String) : Crumb(title)
    class Folder(val volumeId: Long, val id: Long, title: String) : Crumb(title)
    class Virtual(val id: Long, title: String) : Crumb(title)
}

/** The virtual-folder name dialog: create under [fatherId] (null = root) or
 *  rename [renameId]. [siblingNames] are the names already present there. */
private data class VirtualEdit(
    val title: String,
    val initialName: String,
    val fatherId: Long?,
    val renameId: Long?,
    val siblingNames: Collection<String>,
)

/** Where the browser returns to after a catalog write reopens it, with an
 *  optional notice to show once the catalog is back. */
private data class BrowseRestore(
    val virtual: Boolean,
    val crumbs: List<Crumb>,
    val notice: String? = null,
)

/** What "Add to virtual folder…" will add: a physical file, a physical
 *  folder (PATH_ID), or a whole volume (with its root PATH_ID). */
private data class AddTarget(
    val kind: AddKind,
    val id: Long,
    val rootPathId: Long = -1,
    val label: String,
)

private enum class AddKind { FILE, FOLDER, VOLUME }

/** The description dialog: a file's or a volume's stored text. */
private data class DescriptionEdit(
    val kind: DescriptionKind,
    val id: Long,
    val title: String,
    val initial: String,
)

private enum class DescriptionKind { FILE, VOLUME }

/** What a search covers: everything, the current volume, the current
 *  folder and its subtree, or the current virtual folder's subtree. */
private enum class SearchScope { ALL, VOLUME, FOLDER, VIRTUAL }

/** The inputs of one executed search. The chips and the text field can
 *  change afterwards without re-running anything, so the results, paging
 *  and their captions stay tied to this snapshot until Search is pressed
 *  again. */
private data class SearchRun(
    val term: String,
    val mode: CatalogDb.SearchMode,
    val scope: SearchScope,
    val volumeId: Long?,
    val folderId: Long?,
    val virtualFolderId: Long? = null,
)

/** A catalog a provider exposes only as a stream (no resolvable path); it has
 *  to be copied into app storage before Firebird can open it. */
private class StreamSource(val uri: Uri, val name: String, val size: Long?)

/** One entry in the recent-catalog history: a local file ([path]), a
 *  stream-only provider ([uri]) or a server connection (the server fields;
 *  the password only when the user chose to remember it). */
private data class RecentCatalog(
    val path: String?,
    val uri: String?,
    val name: String,
    val lastOpened: Long,
    val serverHost: String? = null,
    val serverPort: String? = null,
    val serverDatabase: String? = null,
    val serverUser: String? = null,
    val serverPassword: String? = null,
) {
    val isServer: Boolean get() = serverHost != null && serverDatabase != null
    val serverKey: String?
        get() = if (isServer) {
            "server:$serverHost/${serverPort.orEmpty()}:$serverDatabase"
        } else null
    val location: String
        get() = path ?: uri ?: if (isServer) {
            "$serverHost${serverPort?.takeIf { it.isNotBlank() }?.let { "/$it" } ?: ""}:$serverDatabase"
        } else ""
}

private const val MAX_RECENT_CATALOGS = 5
private const val RECENT_PREFS = "recent_catalogs"
private const val SERVER_PREFS = "server_connection"
private const val SETTINGS_PREFS = "settings"

/** App asset holding the pristine empty schema-25 catalog (see
 *  CatalogScanner's class doc and local notes §3.2 for its provenance). */
private const val EMPTY_CATALOG_ASSET = "empty-catalog.vvv"

private fun loadRecent(prefs: SharedPreferences): List<RecentCatalog> {
    val raw = prefs.getString("entries", "[]").orEmpty()
    return try {
        val array = JSONArray(raw)
        (0 until array.length()).map { i ->
            val obj = array.getJSONObject(i)
            val path = obj.optString("path").takeIf { it.isNotBlank() }
            val uri = obj.optString("uri").takeIf { it.isNotBlank() }
            RecentCatalog(
                path = path,
                uri = uri,
                name = obj.optString("name").ifBlank {
                    path?.let { File(it).name }
                        ?: uri?.substringAfterLast('/')
                        ?: "Catalog"
                },
                lastOpened = obj.optLong("lastOpened"),
                serverHost = obj.optString("serverHost").takeIf { it.isNotBlank() },
                serverPort = obj.optString("serverPort").takeIf { it.isNotBlank() },
                serverDatabase = obj.optString("serverDatabase").takeIf { it.isNotBlank() },
                serverUser = obj.optString("serverUser").takeIf { it.isNotBlank() },
                serverPassword = obj.optString("serverPassword").takeIf { it.isNotBlank() },
            )
        }.filter { it.path != null || it.uri != null || it.isServer }
            .take(MAX_RECENT_CATALOGS)
    } catch (_: Exception) {
        emptyList()
    }
}

private fun saveRecent(prefs: SharedPreferences, entries: List<RecentCatalog>) {
    val array = JSONArray()
    for (entry in entries) {
        array.put(
            JSONObject()
                .put("path", entry.path ?: "")
                .put("uri", entry.uri ?: "")
                .put("name", entry.name)
                .put("lastOpened", entry.lastOpened)
                .put("serverHost", entry.serverHost ?: "")
                .put("serverPort", entry.serverPort ?: "")
                .put("serverDatabase", entry.serverDatabase ?: "")
                .put("serverUser", entry.serverUser ?: "")
                .put("serverPassword", entry.serverPassword ?: "")
        )
    }
    prefs.edit().putString("entries", array.toString()).apply()
}

/** Keeps a content:// history entry reopenable when the provider granted a
 *  persistable permission (SAF does; most file-manager VIEW intents do not). */
private fun persistReadPermission(context: Context, uri: Uri) {
    if (uri.scheme != "content") return
    try {
        context.contentResolver.takePersistableUriPermission(
            uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
        )
    } catch (_: SecurityException) {
        // The transient VIEW grant still works for this session; the history
        // entry may need to be picked again after the process is killed.
    }
}

/** Whether the app may read arbitrary files on shared storage. */
private fun hasStorageAccess(context: Context): Boolean {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        Environment.isExternalStorageManager()
    } else {
        ContextCompat.checkSelfPermission(
            context, Manifest.permission.READ_EXTERNAL_STORAGE
        ) == PackageManager.PERMISSION_GRANTED
    }
}

/** Opens the "All files access" settings screen for this app; falls back to
 *  the global list screen when the direct route is unavailable (some OEMs). */
private fun requestStorageAccess(activity: Activity): Boolean {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        val direct = Intent(
            Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
            Uri.parse("package:${activity.packageName}")
        )
        try {
            activity.startActivity(direct)
            return true
        } catch (_: Exception) {
            // fall through to the global screen
        }
        val global = Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
        try {
            activity.startActivity(global)
            return true
        } catch (_: Exception) {
            // fall through to the app details screen
        }
    }
    val appDetails = Intent(
        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.parse("package:${activity.packageName}")
    )
    return try {
        activity.startActivity(appDetails)
        true
    } catch (_: Exception) {
        false
    }
}

/** Debug-only delay used by lifecycle-test.ps1 to exercise a VIEW arriving
 *  during a copy. Release-signed builds always ignore the launch extra. */
private fun debugCopyDelayMs(activity: Activity): Long {
    val debuggable = (activity.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
    if (!debuggable) return 0L
    val delay = activity.intent?.getStringExtra(MainActivity.EXTRA_COPY_DELAY_MS)
        ?.toLongOrNull() ?: 0L
    return delay.coerceIn(0L, 10_000L)
}

/** Copies the Firebird runtime assets (conf, msg, tzdata) from the AAR to a
 *  private dir and points the FIREBIRD env var there (done once at startup). */
internal fun ensureFirebirdHome(context: Context): String {
    val dst = File(context.filesDir, "firebird")
    if (!dst.exists()) {
        dst.mkdirs()
        context.assets.list("firebird")?.forEach { name ->
            context.assets.open("firebird/$name").use { input ->
                File(dst, name).outputStream().use { output -> input.copyTo(output) }
            }
        }
    }
    return dst.absolutePath
}

/**
 * Debug-only cataloging bridge probe (0.8-dev round). Exercises the write
 * path end to end on a private copy in app storage:
 *
 * 1. RO→RW flip — attach with the DPB mode item; the engine rewrites the
 *    header's read-only flag (exclusive access; the probe holds the only
 *    attachment).
 * 2. One write transaction: a new PATHS id from `GEN_PATHS_ID` (never MAX+1)
 *    and a parameterized INSERT.
 * 3. Commit, then RW→RO restore through another explicit-mode attach.
 * 4. Read-back through a plain attach: the row exists and the header flag
 *    is back, so the copy is a well-formed read-only catalog again.
 *
 * The source catalog is only ever read; the copy is deleted afterwards
 * (and the read-only flag is restored even on failure). Launch with
 * `-e vvv.scanProbe <path>`; results go to the VVVdroid log tag.
 */
private fun runScanProbe(activity: Activity, sourcePath: String) {
    val source = File(sourcePath)
    if (!source.isFile) {
        Log.e("VVVdroid", "scan probe: source not found: $sourcePath")
        return
    }
    val fbHome = try {
        ensureFirebirdHome(activity)
    } catch (e: Throwable) {
        Log.e("VVVdroid", "scan probe: ${e.message}")
        return
    }
    val dst = File(activity.filesDir, "probe-scan.vvv")
    if (dst.exists()) dst.delete()
    source.copyTo(dst)

    var handle = 0L
    var genId = -1L
    var counts = IntArray(3)
    var totalPaths = -1L
    var rowById = listOf("<no row>", "", "")
    var readBack = -1L
    var roRestored = false
    var failure: Throwable? = null
    try {
        // 1. RO -> RW: the engine rewrites the header flag as part of this
        //    attach; nothing else is attached, so exclusivity holds.
        handle = CatalogDb.openCatalog(
            dst.absolutePath, fbHome, CatalogDb.ATTACH_READ_WRITE
        )
        CatalogDb.initializationError(handle)?.let { throw IllegalStateException(it) }

        // An existing volume id, so the row satisfies any foreign key.
        val volumeId = CatalogDb.queryHandle(
            handle, "SELECT CAST(MIN(VOLUME_ID) AS VARCHAR(20)) FROM VOLUMES"
        ).first()[0]!!.toLong()

        try {
            CatalogDb.beginWrite(handle)
            // 2. New PATHS id from the generator — never MAX+1 (generators
            //    are non-transactional, so the read transaction is fine).
            genId = CatalogDb.queryHandle(
                handle,
                "SELECT CAST(GEN_ID(GEN_PATHS_ID, 1) AS VARCHAR(20)) FROM RDB\$DATABASE"
            ).first()[0]!!.toLong()
            counts = CatalogDb.executeUpdate(
                handle,
                "INSERT INTO PATHS (PATH_ID, VOLUME_ID, PATH_NAME, FATHER_ID) " +
                        "VALUES (?, ?, ?, ?)",
                arrayOf(genId.toString(), volumeId.toString(), "VVVdroid scan probe", null),
                "iisn",
            )
            CatalogDb.commitWrite(handle)
        } catch (e: Throwable) {
            try { CatalogDb.rollbackWrite(handle) } catch (_: Throwable) { }
            throw e
        }
        CatalogDb.closeCatalog(handle)
        handle = 0

        // 3. RW -> RO restore (same exclusivity rules as the flip).
        handle = CatalogDb.openCatalog(
            dst.absolutePath, fbHome, CatalogDb.ATTACH_READ_ONLY
        )
        CatalogDb.initializationError(handle)?.let { throw IllegalStateException(it) }
        CatalogDb.closeCatalog(handle)
        handle = 0

        // 4. Read-back through a plain attach.
        handle = CatalogDb.openCatalog(
            dst.absolutePath, fbHome, CatalogDb.ATTACH_PLAIN
        )
        CatalogDb.initializationError(handle)?.let { throw IllegalStateException(it) }
        val totalPathsRead = CatalogDb.queryHandle(
            handle, "SELECT CAST(COUNT(*) AS VARCHAR(20)) FROM PATHS"
        ).first()[0]!!.toLong()
        totalPaths = totalPathsRead
        rowById = CatalogDb.queryHandle(
            handle,
            "SELECT CAST(PATH_ID AS VARCHAR(20)), CAST(VOLUME_ID AS VARCHAR(20)), " +
                    "CAST(PATH_NAME AS VARCHAR(100)) FROM PATHS WHERE PATH_ID = $genId"
        ).firstOrNull()?.map { it.orEmpty() } ?: listOf("<no row>", "", "")
        readBack = CatalogDb.queryHandle(
            handle,
            "SELECT CAST(COUNT(*) AS VARCHAR(20)) FROM PATHS " +
                    "WHERE PATH_NAME = 'VVVdroid scan probe'"
        ).first()[0]!!.toLong()
        roRestored = CatalogDb.dbReadOnly(handle)
        if (!roRestored) throw IllegalStateException("header flag was not restored")
        CatalogDb.closeCatalog(handle)
        handle = 0
    } catch (e: Throwable) {
        failure = e
    } finally {
        if (handle != 0L) {
            try { CatalogDb.closeCatalog(handle) } catch (_: Throwable) { }
        }
        if (failure != null) {
            // Never leave the copy behind read-write.
            try {
                val rh = CatalogDb.openCatalog(
                    dst.absolutePath, fbHome, CatalogDb.ATTACH_READ_ONLY
                )
                CatalogDb.initializationError(rh)?.let { throw IllegalStateException(it) }
                CatalogDb.closeCatalog(rh)
            } catch (_: Throwable) { }
        }
        dst.delete()
    }

    if (failure != null) {
        Log.e("VVVdroid", "scan probe FAILED: ${failure.message}", failure)
    } else {
        Log.i(
            "VVVdroid",
            "scan probe ok: genId=$genId inserts=${counts[0]} updates=${counts[1]} " +
                    "deletes=${counts[2]} totalPaths=$totalPaths rowById=${rowById.joinToString("/")} " +
                    "readBack=$readBack roRestored=$roRestored"
        )
    }
}

/** Best-effort mapping of a content:// URI to a real file for local
 *  providers. Handles DocumentsUI/externalstorage ("primary:…", "home:…"),
 *  SD-card volume ids ("1234-ABCD:…"), absolute document ids, and relative
 *  ids under primary storage (some sync apps expose their folder that way).
 *  Null means the provider only hands out a stream. */
private fun pathFromUri(context: Context, uri: Uri): String? {
    val docId = try {
        DocumentsContract.getDocumentId(uri)
    } catch (_: Exception) {
        null
    } ?: return null

    val primary = Environment.getExternalStorageDirectory()
    val candidates = mutableListOf<String>()
    when {
        docId.startsWith("/") -> candidates += docId
        docId.startsWith("raw:") -> candidates += docId.removePrefix("raw:")
        docId.startsWith("primary:") || docId.startsWith("home:") ->
            candidates += File(primary, docId.substringAfter(':')).path
        docId.matches(Regex("^[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}:.*")) ->
            candidates += "/storage/${docId.substringBefore(':')}/${docId.substringAfter(':')}"
        else -> {
            candidates += File(primary, docId).path
            candidates += docId
        }
    }
    return candidates.firstOrNull { File(it).isFile }
}

/** Real file behind [uri], if it has one: `file://` paths, `content://`
 *  document ids, and (as a last resort) the target path of the provider's
 *  file descriptor. Null means the provider only hands out a stream
 *  (cloud/pipe sources) or the file is not reachable. */
private fun localPathFor(context: Context, uri: Uri): String? {
    val path = when (uri.scheme) {
        "file" -> uri.path
        "content" -> pathFromUri(context, uri) ?: pathFromDescriptor(context, uri)
        else -> null
    } ?: return null
    return path.takeIf { File(it).isFile }
}

/** Recovers the underlying file of a local provider (FileProvider, media
 *  provider, file managers) from the descriptor it hands out: the target of
 *  `/proc/self/fd/<n>` is the real path. Pipes and sockets have no target. */
private fun pathFromDescriptor(context: Context, uri: Uri): String? {
    val pfd = try {
        context.contentResolver.openFileDescriptor(uri, "r")
    } catch (_: Exception) {
        null
    } ?: return null
    return pfd.use {
        val target = try {
            Os.readlink("/proc/self/fd/${it.fd}")
        } catch (_: Exception) {
            null
        }
        target?.removeSuffix(" (deleted)")?.takeIf { path -> File(path).isFile }
    }
}

/** Maximum number of search hits shown; the UI says when it is truncated. */
private const val SEARCH_LIMIT = 500

/** Binary multiples (IEC): KiB = 1024 B, MiB = 1024 KiB, etc. One decimal
 *  for scaled values, matching eVVVolved's HumanReadableFileSize(). */
private fun formatSize(bytes: Long): String {
    if (bytes < 1024) return String.format(Locale.getDefault(), "%,d B", bytes)

    val units = arrayOf("KiB", "MiB", "GiB", "TiB", "PiB")
    var value = bytes.toDouble()
    var unit = -1
    while (value >= 1024.0 && unit < units.lastIndex) {
        value /= 1024.0
        unit++
    }
    // Rounding to one decimal can push the value over the next unit; don't
    // print "1024.0 MiB" when "1.0 GiB" is the clearer representation.
    while (value >= 1023.95 && unit < units.lastIndex) {
        value /= 1024.0
        unit++
    }
    return String.format(Locale.getDefault(), "%.1f %s", value, units[unit])
}

/** Search duration in seconds, one decimal: "15.2 s". */
private fun formatSearchTime(millis: Long): String =
    String.format(Locale.getDefault(), "%.1f s", millis / 1000.0)

/** "1,234 files" / "1 folder": locale-grouped count with a plural. */
private fun countLabel(count: Long, singular: String): String {
    val number = String.format(Locale.getDefault(), "%,d", count)
    return "$number $singular" + if (count == 1L) "" else "s"
}

/** Track length as m:ss or h:mm:ss, matching the desktop's compact display. */
private fun formatDuration(seconds: Int): String {
    val s = seconds.coerceAtLeast(0)
    val h = s / 3600
    val m = (s % 3600) / 60
    val sec = s % 60
    return if (h > 0) {
        String.format(Locale.getDefault(), "%d:%02d:%02d", h, m, sec)
    } else {
        String.format(Locale.getDefault(), "%d:%02d", m, sec)
    }
}

/** Audio tag rows shared by the browse and search info dialogs. */
@Composable
private fun AudioMetadataRows(metadata: CatalogDb.AudioMetadata?) {
    val m = metadata ?: return
    m.channels?.let { Text("Channels: $it") }
    m.sampleRate?.let { Text("Sample rate: $it") }
    m.bitrate?.let { Text("Bitrate: $it") }
    m.lengthSeconds?.let { Text("Length: ${formatDuration(it)}") }
    m.genre?.let { Text("Genre: $it") }
    m.number?.let { Text("Number: $it") }
    m.comment?.let { Text("Comment: $it") }
    m.year?.let { Text("Year: $it") }
    m.title?.let { Text("Title: $it") }
    m.album?.let { Text("Album: $it") }
    m.artist?.let { Text("Artist: $it") }
}

/** Persistent, non-blocking explanation when broad storage access is off. */
@Composable
private fun StorageAccessWarning(
    hasAccess: Boolean,
    catalogOpen: Boolean,
    modifier: Modifier = Modifier,
) {
    if (hasAccess) return
    Text(
        if (catalogOpen) {
            "Storage access is off. This catalog remains attached and readable; " +
                    "reopening it may require access."
        } else {
            "Storage access is off. Pick… still works; manual paths need access."
        },
        color = MaterialTheme.colorScheme.error,
        fontSize = 12.sp,
        modifier = modifier,
    )
}

/** Catalog/update dates of a volume, one per row: the label column sizes
 *  itself to the widest label so both timestamps start at the same x. */
@Composable
private fun VolumeDateRows(volume: CatalogDb.Volume, fontSize: TextUnit = TextUnit.Unspecified) {
    val catalogDate = volume.catalogDate?.takeIf { it.isNotBlank() }
    val updateDate = volume.lastUpdateDate?.takeIf { it.isNotBlank() }
    if (catalogDate == null && updateDate == null) return
    Row {
        Column(Modifier.width(IntrinsicSize.Max)) {
            if (catalogDate != null) Text("cataloged", fontSize = fontSize)
            if (updateDate != null) Text("updated", fontSize = fontSize)
        }
        Spacer(Modifier.width(8.dp))
        Column {
            if (catalogDate != null) Text(catalogDate, fontSize = fontSize)
            if (updateDate != null) Text(updateDate, fontSize = fontSize)
        }
    }
}

/** "Space snapshot: X total · Y free · Z used (P%)" when the catalog
 *  recorded one (schema 25), or "". */
private fun volumeSpaceLine(volume: CatalogDb.Volume): String = buildString {
    val total = volume.totalSpace
    val free = volume.freeSpace
    if (total != null && free != null) {
        append("Space snapshot: ${formatSize(total)} total")
        append(" · ${formatSize(free)} free")
        volume.usedSpace?.let { append(" · ${formatSize(it)} used") }
        volume.usedPercent?.let { append(" ($it%)") }
    }
}

/** Volume details (long-press on a volume card, phone and tablet): the
 *  stored facts — including the catalog/update dates — and the re-scan
 *  entry point, so the dates can be checked before deciding to update. */
@Composable
private fun VolumeDetailsDialog(
    volume: CatalogDb.Volume,
    session: CatalogDb.CatalogSession?,
    onDismiss: () -> Unit,
    onUpdateVolume: () -> Unit,
    onAddToVirtual: () -> Unit,
    onEditDescription: () -> Unit,
) {
    // Object counts are a full scan per volume, so they are loaded only
    // while this dialog is open, off the UI thread.
    var counts by remember(volume.id) { mutableStateOf<CatalogDb.ObjectCounts?>(null) }
    var countsFailed by remember(volume.id) { mutableStateOf(false) }
    LaunchedEffect(volume.id, session) {
        val open = session ?: return@LaunchedEffect
        countsFailed = false
        try {
            counts = withContext(CatalogDb.dispatcher) {
                CatalogDb.objectCounts(open, volume.id)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            countsFailed = true
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(volume.name) },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                volume.physicalPath?.let { Text("Path: $it") }
                VolumeDateRows(volume)
                val space = volumeSpaceLine(volume)
                if (space.isNotEmpty()) Text(space)
                val objects = counts
                when {
                    objects != null -> {
                        Text(
                            "Objects: " +
                                    countLabel(objects.files, "file") + " · " +
                                    countLabel(objects.folders, "folder")
                        )
                        Text("Content size: ${formatSize(objects.size)}")
                    }
                    countsFailed -> Text("Object counts unavailable.", fontSize = 12.sp)
                    session != null -> Text("Counting objects…", fontSize = 12.sp)
                }
                volume.description?.takeIf { it.isNotBlank() }?.let { Text(it) }
                TextButton(onClick = onUpdateVolume) { Text("Update volume…") }
                TextButton(onClick = onAddToVirtual) { Text("Add to virtual folder…") }
                TextButton(onClick = onEditDescription) { Text("Edit description…") }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Close") }
        },
    )
}

/** The open session's identity for the "which file is this?" moment after a
 *  scan: the exact file path — selectable, so it can be copied out —
 *  above the open-mode line. Private copies name the original catalog;
 *  provider streams have no file path and show the mode line alone. */
@Composable
private fun CatalogStatusDialog(
    catalogPath: String?,
    status: String,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Catalog status") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                catalogPath?.let { p ->
                    SelectionContainer { Text("Path: $p") }
                }
                Text(status)
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Close") }
        },
    )
}

/** Appended to a scan result when folders could not be read: a new scan
 *  stored them without contents, an update kept their stored rows. */
private fun unreadableNote(folders: Int, kept: Boolean): String {
    if (folders <= 0) return ""
    val plural = if (folders == 1) "folder" else "folders"
    val pronoun = if (folders == 1) "its" else "their"
    return if (kept) {
        "\n\n$folders $plural could not be read; $pronoun stored entries were kept."
    } else {
        "\n\n$folders $plural could not be read; $pronoun contents are missing " +
                "from the catalog."
    }
}

/** The safety note every scan confirms: the catalog file is switched
 *  read-write and updated in place, and a synced copy arriving mid-scan
 *  aborts the scan instead of interleaving. */
private const val SCAN_WARNING =
    "During the scan the catalog is switched to read-write and updated in " +
            "place — sync tools will transfer the changed file. If another " +
            "copy of the catalog arrives while scanning (e.g. from the " +
            "desktop), the scan stops safely without writing."

/** Server variant: the client never flips the flag of a server database. */
private const val SERVER_SCAN_WARNING =
    "During the scan the catalog on the server is updated in place. If it " +
            "is read-only there, the scan stops without writing."

/** Composed inside a dialog's content slot, this hooks the dialog
 *  window's own back dispatcher (the activity's never sees a key
 *  addressed to the focused dialog window). Standard Android behavior:
 *  the first Back hides the open keyboard, only the second closes the
 *  dialog. [anyFieldFocused] is the keyboard proxy — the IME is up
 *  exactly while a text field holds focus; with no field focused, Back
 *  falls through to the dialog's own dismiss handling. */
@Composable
private fun DialogBackHidesKeyboard(anyFieldFocused: Boolean, onConsumed: () -> Unit) {
    val keyboard = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    BackHandler(enabled = anyFieldFocused) {
        keyboard?.hide()
        focusManager.clearFocus()
        onConsumed()
    }
}

/** Setup dialog for a scan: a new volume (folder + name) or a re-scan of
 *  [updateVolume] (folder pre-filled with the stored physical path). The
 *  folder can be browsed in-app (see [FolderPickerDialog]) or typed as a
 *  path. */
@Composable
private fun ScanSetupDialog(
    updateVolume: CatalogDb.Volume?,
    folderPath: String,
    volumeName: String,
    folderError: String?,
    serverMode: Boolean,
    onFolderPathChange: (String) -> Unit,
    onVolumeNameChange: (String) -> Unit,
    onBrowse: () -> Unit,
    onScan: () -> Unit,
    onDismiss: () -> Unit,
) {
    // Keyboard proxy state shared with the in-dialog BackHandler: the IME
    // is up exactly while one of the fields holds focus.
    var nameFocused by remember { mutableStateOf(false) }
    var folderFocused by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (updateVolume == null) "Catalog folder…" else "Update volume") },
        text = {
            DialogBackHidesKeyboard(nameFocused || folderFocused) {
                nameFocused = false
                folderFocused = false
            }
            Column(
                modifier = Modifier
                    .heightIn(max = 480.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (updateVolume == null) {
                    OutlinedTextField(
                        value = volumeName,
                        onValueChange = onVolumeNameChange,
                        label = { Text("Volume name") },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .onFocusChanged { nameFocused = it.isFocused },
                    )
                } else {
                    Text(
                        "Re-scans the volume \"${updateVolume.name}\" and records " +
                                "the differences. Descriptions are kept."
                    )
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedTextField(
                        value = folderPath,
                        onValueChange = onFolderPathChange,
                        label = { Text("Folder to catalog") },
                        singleLine = true,
                        isError = folderError != null,
                        supportingText = { folderError?.let { Text(it) } },
                        modifier = Modifier
                            .weight(1f)
                            .onFocusChanged { folderFocused = it.isFocused },
                    )
                    OutlinedButton(onClick = onBrowse) { Text("Browse…") }
                }
                // A path change is legitimate (drive letters, encrypted
                // volumes or SD cards get different mount points), so it is
                // not refused - but the diff then deletes everything the
                // volume stored that the new folder does not contain.
                // Canonical paths keep aliases (/sdcard vs /storage/emulated/0)
                // from looking like a change.
                val storedPath = updateVolume?.physicalPath?.trim()?.trimEnd('/')
                val chosenPath = folderPath.trim().trimEnd('/')
                fun canonical(p: String): String = try {
                    File(p).canonicalPath.trimEnd('/')
                } catch (_: Throwable) {
                    p
                }
                val samePath = storedPath != null &&
                        canonical(storedPath) == canonical(chosenPath)
                if (updateVolume != null && !storedPath.isNullOrBlank() &&
                    chosenPath.isNotBlank() && !samePath
                ) {
                    Text(
                        "This folder differs from the volume's stored path " +
                                "($storedPath). Entries stored in the volume but not " +
                                "found here will be removed.",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                Text(
                    "The folder is cataloged with its files, sizes and " +
                            "modification times; symlinks are stored but never followed.",
                    fontSize = 12.sp,
                )
                Text(
                    if (serverMode) SERVER_SCAN_WARNING else SCAN_WARNING,
                    fontSize = 12.sp,
                )
            }
        },
        confirmButton = {
            Button(
                enabled = folderPath.isNotBlank() &&
                        (updateVolume != null || volumeName.isNotBlank()),
                onClick = onScan,
            ) { Text("Scan") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

/** In-app folder chooser for the scan and create dialogs. The system
 *  tree picker refuses built-in folders such as Download and the storage
 *  root, but the scan reads plain paths, so a directory listing covers
 *  everything the app can catalog. `Android/data` and `Android/obb` are
 *  hidden just as the scan walk skips them. The mount layers around the
 *  user's storage (/storage, /storage/emulated) cannot be listed by any
 *  app, so the picker has a synthetic volumes level as its ceiling:
 *  leaving the storage root lands there, internal storage appears by its
 *  conventional name, SD-card roots are one tap away, and Up from any
 *  typed path outside the volumes climbs back — no dead ends. */
@Composable
private fun FolderPickerDialog(
    startPath: String,
    onPick: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val primaryRoot = remember {
        Environment.getExternalStorageDirectory()?.absolutePath ?: "/storage/emulated/0"
    }
    // A partially typed path still points somewhere useful: open at its
    // deepest existing ancestor. Blank or relative input, and any probe
    // that would collapse all the way to the filesystem root, instead
    // opens at the primary storage root — the meaningful starting point
    // for a scan.
    var current by remember {
        var probe = File(startPath.trim())
        while (probe.absolutePath != "/" && !probe.isDirectory) {
            probe = probe.parentFile ?: File("/")
        }
        val initial = when {
            startPath.trim().isBlank() -> primaryRoot
            probe.isDirectory && probe.absolutePath != "/" -> probe.absolutePath
            else -> primaryRoot
        }
        mutableStateOf(initial)
    }
    val context = LocalContext.current
    val volumesLevel = current == "/storage"
    val exists = File(current).isDirectory
    // A null listing means the folder cannot be read at all (the mount
    // layers are permission-walled for app uids) — different from having
    // no subfolders, and not a place to point a scan at: the engine
    // would store a misleading "empty" volume.
    val listing = if (exists && !volumesLevel) {
        File(current).listFiles { f -> f.isDirectory }
    } else null
    val readable = volumesLevel || listing != null
    val rows: List<Pair<String, String>> = remember(current, exists, readable) {
        if (!exists || !readable) {
            emptyList()
        } else if (volumesLevel) {
            // The volumes level is synthetic: no app uid may list /storage,
            // so the primary root appears by its conventional name and the
            // additional volumes (SD cards) come from the per-volume app
            // dirs Android exposes to this package.
            listOf("Internal storage" to primaryRoot) +
                    context.getExternalFilesDirs(null)
                        .mapNotNull { it?.absolutePath }
                        .filterNot { it.startsWith(primaryRoot) }
                        .mapNotNull { dir ->
                            val root = dir.substringBefore("/Android")
                            if (root.isNotEmpty()) File(root).name to root else null
                        }
        } else {
            val insideAndroid = File(current).name.equals("Android", ignoreCase = true)
            listing.orEmpty()
                .filterNot { insideAndroid && (it.name == "data" || it.name == "obb") }
                .sortedBy { it.name.lowercase() }
                .map { it.name to it.absolutePath }
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Choose folder") },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 480.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(current, fontSize = 12.sp)
                when {
                    !exists -> Text("This folder no longer exists.")
                    !readable -> Text("This folder can't be listed.")
                    rows.isEmpty() -> Text("No subfolders.")
                    else -> rows.forEach { (label, path) ->
                        Text(
                            label,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { current = path },
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                // the volumes level is for navigation only — pointing a
                // scan at the mount layer itself is meaningless
                enabled = exists && readable && !volumesLevel,
                onClick = { onPick(current) },
            ) { Text("Use this folder") }
        },
        dismissButton = {
            TextButton(
                // /storage is the picker's ceiling: everything below it
                // stays reachable, and the unlistable mount layer between
                // it and the user's storage is never entered. "/" is only
                // ever a pass-through for typed paths that live outside
                // the volumes, so Up there also returns here.
                enabled = !volumesLevel,
                onClick = {
                    current =
                        if (current == primaryRoot || current == "/") "/storage"
                        else File(current).parent ?: "/storage"
                },
            ) { Text("Up") }
        },
    )
}

/** Setup dialog for creating a new catalog: an empty schema-25 catalog is
 *  copied from the app asset into the chosen folder, then opened. The
 *  desktop creates catalogs the same way — restore of an empty template —
 *  so the result is structurally identical to a desktop-made file, with
 *  the read-only flag set the way VVV 2.0 catalogs are stored. */
@Composable
private fun CatalogCreateDialog(
    catalogName: String,
    folderPath: String,
    folderError: String?,
    onCatalogNameChange: (String) -> Unit,
    onFolderPathChange: (String) -> Unit,
    onBrowse: () -> Unit,
    onCreate: () -> Unit,
    onDismiss: () -> Unit,
) {
    var nameFocused by remember { mutableStateOf(false) }
    var folderFocused by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("New catalog") },
        text = {
            DialogBackHidesKeyboard(nameFocused || folderFocused) {
                nameFocused = false
                folderFocused = false
            }
            Column(
                modifier = Modifier
                    .heightIn(max = 480.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = catalogName,
                    onValueChange = onCatalogNameChange,
                    label = { Text("Catalog name") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .onFocusChanged { nameFocused = it.isFocused },
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedTextField(
                        value = folderPath,
                        onValueChange = onFolderPathChange,
                        label = { Text("Folder") },
                        singleLine = true,
                        isError = folderError != null,
                        supportingText = { folderError?.let { Text(it) } },
                        modifier = Modifier
                            .weight(1f)
                            .onFocusChanged { folderFocused = it.isFocused },
                    )
                    OutlinedButton(onClick = onBrowse) { Text("Browse…") }
                }
                Text(
                    "Creates an empty catalog there (the .vvv ending is added " +
                            "if missing). After it opens, use ⋮ → Catalog folder… " +
                            "to scan its first volume.",
                    fontSize = 12.sp,
                )
            }
        },
        confirmButton = {
            Button(
                enabled = catalogName.isNotBlank(),
                onClick = onCreate,
            ) { Text("Create") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

/** Phone/tablet actions for one virtual folder: create a child, rename or
 *  delete it. Mirrors the desktop's Edit menu on the virtual tree. */
@Composable
private fun VirtualFolderMenu(
    onNewSubfolder: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    Box {
        TextButton(
            onClick = { open = true },
            modifier = Modifier.semantics { contentDescription = "Virtual folder options" },
        ) { Text("⋮") }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            DropdownMenuItem(
                text = { Text("New subfolder…") },
                onClick = {
                    open = false
                    onNewSubfolder()
                },
            )
            DropdownMenuItem(
                text = { Text("Rename…") },
                onClick = {
                    open = false
                    onRename()
                },
            )
            DropdownMenuItem(
                text = { Text("Delete…") },
                onClick = {
                    open = false
                    onDelete()
                },
            )
        }
    }
}

@Composable
private fun VirtualFolderEditDialog(
    edit: VirtualEdit,
    text: String,
    error: String?,
    onTextChange: (String) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(edit.title) },
        text = {
            DialogBackHidesKeyboard(focused) { focused = false }
            OutlinedTextField(
                value = text,
                onValueChange = onTextChange,
                label = { Text("Folder name") },
                singleLine = true,
                isError = error != null,
                supportingText = { error?.let { Text(it) } },
                modifier = Modifier
                    .fillMaxWidth()
                    .onFocusChanged { focused = it.isFocused },
            )
        },
        confirmButton = {
            Button(enabled = text.isNotBlank(), onClick = onConfirm) {
                Text(if (edit.renameId != null) "Rename" else "Create")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

/** Picks the target folder for a new virtual entry: walks the virtual tree;
 *  the entry goes into the folder that is open in the dialog. */
@Composable
private fun VirtualFolderPickerDialog(
    session: CatalogDb.CatalogSession,
    itemLabel: String,
    onPick: (Long) -> Unit,
    onDismiss: () -> Unit,
) {
    var stack by remember { mutableStateOf<List<CatalogDb.VirtualFolder>>(emptyList()) }
    var children by remember { mutableStateOf<List<CatalogDb.VirtualFolder>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(session, stack) {
        loading = true
        error = null
        try {
            children = withContext(CatalogDb.dispatcher) {
                CatalogDb.virtualFolders(session, stack.lastOrNull()?.id)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            error = e.message
            children = emptyList()
        }
        loading = false
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add to virtual folder") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(itemLabel, fontSize = 12.sp)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (stack.isNotEmpty()) {
                        TextButton(onClick = { stack = stack.dropLast(1) }) { Text("← Up") }
                    }
                    Text(
                        stack.joinToString(" / ") { it.name }.ifEmpty { "Virtual folders" },
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                when {
                    loading -> LinearProgressIndicator(Modifier.fillMaxWidth())
                    error != null -> Text("Listing failed: $error", fontSize = 12.sp)
                    children.isEmpty() -> Text("No subfolders here.", fontSize = 12.sp)
                }
                LazyColumn(
                    modifier = Modifier.heightIn(max = 300.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    items(children, key = { it.id }) { child ->
                        Card(
                            modifier = Modifier.fillMaxWidth()
                                .clickable { stack = stack + child },
                        ) {
                            Text("🗂  " + child.name, modifier = Modifier.padding(10.dp))
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                enabled = stack.isNotEmpty(),
                onClick = { onPick(stack.last().id) },
            ) { Text("Add here") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

/** Edits the stored description of one file or volume; an empty text
 *  clears it. */
@Composable
private fun DescriptionEditDialog(
    edit: DescriptionEdit,
    onSave: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var text by remember(edit) { mutableStateOf(edit.initial) }
    var focused by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                if (edit.kind == DescriptionKind.FILE) "File description"
                else "Volume description"
            )
        },
        text = {
            DialogBackHidesKeyboard(focused) { focused = false }
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    edit.title,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    label = { Text("Description") },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 96.dp)
                        .onFocusChanged { focused = it.isFocused },
                )
                Text("An empty description clears the stored text.", fontSize = 12.sp)
            }
        },
        confirmButton = {
            Button(onClick = { onSave(text) }) { Text("Save") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

/** Full-screen scan progress: the current folder, running counts and
 *  Cancel (the scan rolls back and the read-only flag is restored). */
@Composable
private fun ScanProgressScreen(
    volumeName: String,
    currentFolder: String,
    folders: Int,
    files: Int,
    cancelling: Boolean,
    onCancel: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxSize()
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            "Scanning \"$volumeName\"",
            fontSize = 22.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.semantics { heading() },
        )
        Text(
            currentFolder,
            fontSize = 12.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (cancelling) {
            Text("Cancelling…")
        } else {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            Text("$folders folders · $files files", fontSize = 12.sp)
            OutlinedButton(onClick = onCancel) { Text("Cancel") }
        }
    }
}

/** Scan outcome (success, failure or cancellation) with the way back to
 *  browsing: the catalog was closed for exclusive access, so it is
 *  re-opened from here. */
@Composable
private fun ScanResultScreen(
    outcome: String,
    onReopen: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxSize()
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(16.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            "Scan finished",
            fontSize = 22.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.semantics { heading() },
        )
        Text(outcome)
        Button(onClick = onReopen) { Text("Reopen catalog") }
    }
}

/** Copies [source] to [dest], reporting progress at most every 32 MB. */private fun copyWithProgress(
    source: File,
    dest: File,
    onProgress: (copied: Long, total: Long) -> Unit,
) {
    dest.parentFile?.mkdirs()
    val total = source.length()
    var copied = 0L
    var lastReport = 0L
    source.inputStream().use { input ->
        dest.outputStream().use { output ->
            val buf = ByteArray(1 shl 20)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                output.write(buf, 0, n)
                copied += n
                if (copied - lastReport >= 32L shl 20) {
                    lastReport = copied
                    onProgress(copied, total)
                }
            }
        }
    }
    onProgress(copied, total)
}

/** Display name a content provider reports for [uri] (for status text). */
private fun displayName(context: Context, uri: Uri): String? = try {
    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
        ?.use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getString(0) else null }
} catch (_: Exception) {
    null
}

/** Size a content provider reports for [uri], or null when unknown. */
private fun contentSize(context: Context, uri: Uri): Long? = try {
    context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)
        ?.use { c ->
            if (c.moveToFirst() && !c.isNull(0)) c.getLong(0).takeIf { it > 0 } else null
        }
} catch (_: Exception) {
    null
}

/** Copies a content:// stream to [dest]; [total] is null when the provider
 *  does not report a size (progress is then indeterminate). */
private fun copyUriWithProgress(
    context: Context,
    uri: Uri,
    dest: File,
    total: Long?,
    onProgress: (copied: Long, total: Long?) -> Unit,
) {
    dest.parentFile?.mkdirs()
    var copied = 0L
    var lastReport = 0L
    val input = context.contentResolver.openInputStream(uri)
        ?: throw IllegalStateException("the provider returned no stream")
    input.use { source ->
        dest.outputStream().use { output ->
            val buf = ByteArray(1 shl 20)
            while (true) {
                val n = source.read(buf)
                if (n < 0) break
                output.write(buf, 0, n)
                copied += n
                if (copied - lastReport >= 32L shl 20) {
                    lastReport = copied
                    onProgress(copied, total)
                }
            }
        }
    }
    onProgress(copied, total)
}

/** Experimental tablet layout: persistent volume/path navigation alongside
 *  the selected folder contents. Phone screens continue to use crumbs. */
@Composable
private fun TabletCatalogLayout(
    catalogName: String,
    catalogPath: String?,
    status: String,
    hasStorageAccess: Boolean,
    volumes: List<CatalogDb.Volume>,
    session: CatalogDb.CatalogSession?,
    crumbs: List<Crumb>,
    entries: List<CatalogDb.Entry>,
    entriesLoading: Boolean,
    virtualView: Boolean,
    virtualRoots: List<CatalogDb.VirtualFolder>,
    masterWidth: Dp,
    compactHeight: Boolean,
    onSearch: () -> Unit,
    onClose: () -> Unit,
    onSettings: () -> Unit,
    onCatalogFolder: () -> Unit,
    onVolume: (CatalogDb.Volume) -> Unit,
    onVolumeUpdate: (CatalogDb.Volume) -> Unit,
    onVolumeAddToVirtual: (CatalogDb.Volume) -> Unit,
    onVolumeDescription: (CatalogDb.Volume) -> Unit,
    onPath: (Int) -> Unit,
    onUp: () -> Unit,
    onEntry: (CatalogDb.Entry) -> Unit,
    onFolderLongPress: ((CatalogDb.Entry) -> Unit)?,
    onVirtualView: (Boolean) -> Unit,
    onVirtualFolder: (CatalogDb.VirtualFolder) -> Unit,
    onVirtualNewRoot: () -> Unit,
    onVirtualNewSubfolder: () -> Unit,
    onVirtualRename: () -> Unit,
    onVirtualDelete: () -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }
    var statusOpen by remember { mutableStateOf(false) }
    // Volume whose details dialog is open; opened by long-pressing a card in
    // the master pane so the narrow pane itself stays dense.
    var volumeInfo by remember { mutableStateOf<CatalogDb.Volume?>(null) }
    var masterTab by remember { mutableStateOf(0) }
    val selectedVolume = (crumbs.firstOrNull() as? Crumb.Volume)?.id
    LaunchedEffect(selectedVolume) {
        masterTab = if (selectedVolume != null) 1 else 0
    }
    val actionModifier = if (compactHeight) Modifier.height(32.dp) else Modifier
    val actionPadding = if (compactHeight) {
        PaddingValues(horizontal = 8.dp, vertical = 0.dp)
    } else {
        PaddingValues(horizontal = 12.dp, vertical = 8.dp)
    }

    // Safe-drawing insets apply to the whole layout (like the phone screens):
    // the header, the master pane and the detail pane all stay clear of the
    // status bar, cutouts and the gesture-navigation region.
    Column(
        modifier = Modifier.fillMaxSize()
            .windowInsetsPadding(WindowInsets.safeDrawing),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = if (compactHeight) 0.dp else 8.dp)
                .then(if (compactHeight) Modifier.height(36.dp) else Modifier),
            verticalAlignment = if (compactHeight) Alignment.Bottom else Alignment.CenterVertically,
        ) {
            Text(
                catalogName.ifBlank { "Catalog" },
                fontSize = if (compactHeight) 20.sp else 22.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
                    .then(if (compactHeight) Modifier.padding(bottom = 2.dp) else Modifier)
                    .semantics { heading() },
            )
            TextButton(
                onClick = onSearch,
                modifier = actionModifier,
                contentPadding = actionPadding,
            ) { Text("Search") }
            TextButton(
                onClick = onClose,
                modifier = actionModifier,
                contentPadding = actionPadding,
            ) { Text("Close") }
            Box {
                TextButton(
                    onClick = { menuOpen = true },
                    modifier = actionModifier.semantics {
                        contentDescription = "More options"
                    },
                    contentPadding = actionPadding,
                ) { Text("⋮") }
                DropdownMenu(
                    expanded = menuOpen,
                    onDismissRequest = { menuOpen = false },
                ) {
                    DropdownMenuItem(
                        text = { Text("Catalog folder…") },
                        onClick = {
                            menuOpen = false
                            onCatalogFolder()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("Status") },
                        onClick = {
                            menuOpen = false
                            statusOpen = true
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("Settings") },
                        onClick = {
                            menuOpen = false
                            onSettings()
                        },
                    )
                }
            }
        }

        if (!compactHeight) {
            Text(
                status,
                fontSize = 12.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
                    .semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
        // Persistent, non-blocking notice when broad storage access is off
        // while a catalog is attached — the same warning the phone volume,
        // folder and search screens show.
        if (!hasStorageAccess) {
            StorageAccessWarning(
                hasStorageAccess,
                catalogOpen = true,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = if (compactHeight) 2.dp else 4.dp),
            )
        }
        HorizontalDivider()

        Row(Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier.width(masterWidth)
                    .fillMaxHeight()
                    .background(MaterialTheme.colorScheme.surfaceContainerLow)
                    .padding(8.dp),
            ) {
                PrimaryTabRow(selectedTabIndex = masterTab) {
                    Tab(
                        selected = masterTab == 0,
                        onClick = { masterTab = 0 },
                        text = { Text("Volumes") },
                    )
                    Tab(
                        selected = masterTab == 1,
                        onClick = { masterTab = 1 },
                        text = { Text("Path") },
                    )
                }
                HorizontalDivider()
                if (masterTab == 0) {
                    LazyColumn(
                        Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        items(volumes, key = { "volume-${it.id}" }) { volume ->
                            val selected = selectedVolume == volume.id
                            Card(
                                modifier = Modifier.fillMaxWidth().combinedClickable(
                                    // The tab switches to Path via the
                                    // selectedVolume effect once the volume's
                                    // crumbs land, never while stale ones show.
                                    onClick = { onVolume(volume) },
                                    onLongClickLabel = "Volume details",
                                    onLongClick = { volumeInfo = volume },
                                ),
                                colors = CardDefaults.cardColors(
                                    containerColor = if (selected) {
                                        MaterialTheme.colorScheme.secondaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.surface
                                    },
                                ),
                            ) {
                                Column(Modifier.padding(horizontal = 12.dp, vertical = 9.dp)) {
                                    Text(volume.name, fontWeight = FontWeight.SemiBold)
                                    volume.physicalPath?.let { Text(it, fontSize = 12.sp) }
                                }
                            }
                        }
                    }
                } else {
                    LazyColumn(
                        Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (crumbs.isEmpty()) {
                            item(key = "path-empty") {
                                Text(
                                    "Select a volume to view its path.",
                                    modifier = Modifier.padding(12.dp),
                                    fontSize = 13.sp,
                                )
                            }
                        } else {
                            itemsIndexed(
                                crumbs,
                                key = { index, crumb -> "path-$index-${crumb.title}" },
                            ) { index, crumb ->
                                val selected = index == crumbs.lastIndex
                                Card(
                                    modifier = Modifier.fillMaxWidth().clickable { onPath(index) },
                                    colors = CardDefaults.cardColors(
                                        containerColor = if (selected) {
                                            MaterialTheme.colorScheme.secondaryContainer
                                        } else {
                                            MaterialTheme.colorScheme.surface
                                        },
                                    ),
                                ) {
                                    Text(
                                        crumb.title,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }

            VerticalDivider()
            Column(
                modifier = Modifier.weight(1f).fillMaxHeight().padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val crumb = crumbs.lastOrNull()
                if (crumb == null) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = !virtualView,
                            onClick = { onVirtualView(false) },
                            label = { Text("Volumes") },
                        )
                        FilterChip(
                            selected = virtualView,
                            onClick = { onVirtualView(true) },
                            label = { Text("Virtual folders") },
                        )
                        if (virtualView) {
                            Spacer(Modifier.weight(1f))
                            TextButton(onClick = onVirtualNewRoot) { Text("New folder…") }
                        }
                    }
                    if (virtualView) {
                        if (virtualRoots.isEmpty()) {
                            Text("No virtual folders in this catalog.")
                        }
                        LazyColumn(
                            Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            items(virtualRoots, key = { "virtual-${it.id}" }) { folder ->
                                Card(
                                    modifier = Modifier.fillMaxWidth()
                                        .clickable { onVirtualFolder(folder) },
                                ) {
                                    Text(
                                        "🗂  " + folder.name,
                                        fontWeight = FontWeight.SemiBold,
                                        modifier = Modifier.padding(12.dp),
                                    )
                                }
                            }
                        }
                    } else {
                        Text(
                            "Select a volume",
                            fontSize = 22.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.semantics { heading() },
                        )
                        Text(
                            "Choose a volume on the left to browse its folders " +
                                    "and files. Long-press a volume for its " +
                                    "catalog details.",
                        )
                    }
                } else {
                    if (compactHeight) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (crumbs.size > 1) {
                                TextButton(
                                    onClick = onUp,
                                    modifier = Modifier.semantics {
                                        contentDescription = "Up"
                                    },
                                ) { Text("↑", fontSize = 20.sp) }
                            }
                            Column(Modifier.weight(1f)) {
                                Text(
                                    crumb.title,
                                    fontSize = 20.sp,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.semantics { heading() },
                                )
                                Text(
                                    "${entries.count { it.isFolder }} folders · " +
                                            "${entries.count { !it.isFolder }} files",
                                    fontSize = 11.sp,
                                )
                            }
                            if (crumb is Crumb.Virtual) {
                                VirtualFolderMenu(
                                    onNewSubfolder = onVirtualNewSubfolder,
                                    onRename = onVirtualRename,
                                    onDelete = onVirtualDelete,
                                )
                            }
                        }
                    } else {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            TextButton(onClick = onUp) {
                                Text(
                                    if (crumbs.size > 1) "← Up"
                                    else if (crumb is Crumb.Virtual) "Virtual folders"
                                    else "Volumes"
                                )
                            }
                            Spacer(Modifier.weight(1f))
                            Text(
                                "${entries.count { it.isFolder }} folders · " +
                                        "${entries.count { !it.isFolder }} files",
                                fontSize = 12.sp,
                            )
                            if (crumb is Crumb.Virtual) {
                                VirtualFolderMenu(
                                    onNewSubfolder = onVirtualNewSubfolder,
                                    onRename = onVirtualRename,
                                    onDelete = onVirtualDelete,
                                )
                            }
                        }
                        Text(
                            crumb.title,
                            fontSize = 22.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.semantics { heading() },
                        )
                        if (crumbs.size > 1) {
                            Text(
                                crumbs.dropLast(1).joinToString(" / ") { it.title },
                                fontSize = 12.sp,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    if (entriesLoading) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    } else if (entries.isEmpty()) {
                        Text("This folder is empty.")
                    } else {
                        LazyColumn(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            items(entries, key = { "${it.isFolder}:${it.id}" }) { entry ->
                                Card(
                                    modifier = Modifier.fillMaxWidth().combinedClickable(
                                        onClick = { onEntry(entry) },
                                        onLongClickLabel = "Add to virtual folder",
                                        onLongClick = if (entry.isFolder &&
                                            onFolderLongPress != null
                                        ) {
                                            { onFolderLongPress(entry) }
                                        } else {
                                            null
                                        },
                                    ),
                                ) {
                                    Column(Modifier.padding(12.dp)) {
                                        Text(
                                            (if (entry.isFolder) "📁  " else "📄  ") + entry.name,
                                            fontWeight = FontWeight.SemiBold,
                                        )
                                        val meta = buildString {
                                            if (entry.isFolder) {
                                                append("folder")
                                                entry.size?.let {
                                                    append(" · ")
                                                    append(formatSize(it))
                                                }
                                            } else {
                                                entry.size?.let { append(formatSize(it)) }
                                                entry.date?.takeIf { it.isNotBlank() }?.let {
                                                    if (isNotEmpty()) append(" · ")
                                                    append(it)
                                                }
                                            }
                                        }
                                        if (meta.isNotEmpty()) Text(meta, fontSize = 12.sp)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (statusOpen) {
        CatalogStatusDialog(
            catalogPath = catalogPath,
            status = status,
            onDismiss = { statusOpen = false },
        )
    }

    // Long-press details for a master-pane volume card, with the re-scan
    // entry point (the dates above the button inform the decision).
    volumeInfo?.let { volume ->
        VolumeDetailsDialog(
            volume = volume,
            session = session,
            onDismiss = { volumeInfo = null },
            onUpdateVolume = {
                volumeInfo = null
                onVolumeUpdate(volume)
            },
            onAddToVirtual = {
                volumeInfo = null
                onVolumeAddToVirtual(volume)
            },
            onEditDescription = {
                volumeInfo = null
                onVolumeDescription(volume)
            },
        )
    }
}

@Composable
private fun App(
    activity: Activity,
    autoPath: String?,
    autoMode: String,
    autoSearch: String? = null,
    autoProbe: String? = null,
    autoScanFolder: String? = null,
    autoScanCatalog: String? = null,
    autoScanName: String? = null,
    autoUpdateFolder: String? = null,
    autoBenchFolder: String? = null,
    viewUri: Uri? = null,
    viewEventId: Long = -1L,
    onViewConsumed: (Long) -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    var hasAllFiles by remember { mutableStateOf(hasStorageAccess(activity)) }
    var explainStorageAccess by remember { mutableStateOf(false) }
    val recentPrefs = remember {
        activity.getSharedPreferences(RECENT_PREFS, Context.MODE_PRIVATE)
    }
    var recent by remember { mutableStateOf(loadRecent(recentPrefs)) }
    var dbPath by remember {
        mutableStateOf(recent.firstOrNull { it.path != null }?.path.orEmpty())
    }
    var catalogName by remember { mutableStateOf("") }
    var handle by remember { mutableStateOf<CatalogDb.CatalogSession?>(null) }
    // Invalidates an open whose worker finishes after Close, Back or a new
    // file-manager intent. Only the newest request may publish a handle.
    var openGeneration by remember { mutableStateOf(0L) }
    var status by remember { mutableStateOf("No catalog open.") }
    var volumes by remember { mutableStateOf<List<CatalogDb.Volume>>(emptyList()) }

    // read-write catalog waiting for the user's decision
    var rwPromptPath by remember { mutableStateOf<String?>(null) }
    // in-place open failed; a private copy is offered as a fallback
    var copyPromptPath by remember { mutableStateOf<String?>(null) }
    var copyPromptError by remember { mutableStateOf("") }
    // provider stream waiting for the user's consent to be copied
    var streamPrompt by remember { mutableStateOf<StreamSource?>(null) }
    var copying by remember { mutableStateOf(false) }
    var opening by remember { mutableStateOf(false) }
    // A file-manager URI that arrives during a copy replaces any older queued
    // URI and is opened after the copy completes instead of being dropped.
    var pendingIncoming by remember { mutableStateOf<Uri?>(null) }
    // 0..100 while copying a file; -1 when the source reports no size
    var copyPercent by remember { mutableStateOf(0) }

    // Path of the private copy currently attached. CatalogDb owns deletion
    // after a successful process-wide detach.
    var openCopyPath by remember { mutableStateOf<String?>(null) }

    // The exact file behind the open session, shown in the Catalog status
    // dialog: the catalog file for in-place opens, the *original* catalog
    // for private copies (the copy's own cache path is useless), null for
    // provider streams (there is no file path).
    var catalogPathLine by remember { mutableStateOf<String?>(null) }

    // Remote (server) catalog: the connection the open session uses and the
    // dialog's fields, prefilled from the last connection.
    var serverConnection by remember { mutableStateOf<CatalogTarget.Server?>(null) }
    var serverDialogOpen by remember { mutableStateOf(false) }
    val serverPrefs = remember {
        activity.getSharedPreferences(SERVER_PREFS, Context.MODE_PRIVATE)
    }
    var serverHost by remember { mutableStateOf(serverPrefs.getString("host", "").orEmpty()) }
    var serverPort by remember { mutableStateOf(serverPrefs.getString("port", "3050").orEmpty()) }
    var serverDatabase by remember {
        mutableStateOf(serverPrefs.getString("database", "").orEmpty())
    }
    var serverUser by remember { mutableStateOf(serverPrefs.getString("user", "SYSDBA").orEmpty()) }
    var serverPassword by remember {
        mutableStateOf(ServerPasswordStore.load(serverPrefs))
    }
    var serverSavePassword by remember {
        mutableStateOf(serverPrefs.getBoolean("savePassword", true))
    }
    var serverError by remember { mutableStateOf<String?>(null) }
    // "Test" attaches once with the entered credentials and closes again.
    // [serverTestSeq] invalidates a result that arrives after the fields
    // changed (the native attach itself cannot be cancelled).
    var serverTesting by remember { mutableStateOf(false) }
    var serverTestMessage by remember { mutableStateOf<String?>(null) }
    var serverTestSeq by remember { mutableStateOf(0) }

    fun serverFieldChanged() {
        serverTestSeq++
        serverTesting = false
        serverTestMessage = null
        serverError = null
    }

    // browse state: one crumb per screen depth
    var crumbs by remember { mutableStateOf<List<Crumb>>(emptyList()) }
    var entries by remember { mutableStateOf<List<CatalogDb.Entry>>(emptyList()) }
    var entriesLoading by remember { mutableStateOf(false) }
    // Virtual folder view: the catalog's second, user-made tree. The
    // Volumes/Virtual toggle lives on the browse root; inside it the crumbs
    // are Crumb.Virtual and listings come from VIRTUAL_PATHS/VIRTUAL_FILES.
    var virtualView by remember { mutableStateOf(false) }
    var virtualRoots by remember {
        mutableStateOf<List<CatalogDb.VirtualFolder>>(emptyList())
    }
    val virtualEntriesCache = remember(handle) {
        mutableMapOf<Long, List<CatalogDb.Entry>>()
    }
    // Virtual folder editing: the name dialog, the delete confirmation, the
    // running write, and the location restored after the catalog reopens.
    var virtualEdit by remember { mutableStateOf<VirtualEdit?>(null) }
    var virtualEditText by remember { mutableStateOf("") }
    var virtualEditError by remember { mutableStateOf<String?>(null) }
    var virtualDelete by remember { mutableStateOf<CatalogDb.VirtualFolder?>(null) }
    var virtualNotice by remember { mutableStateOf<String?>(null) }
    var virtualBusy by remember { mutableStateOf(false) }
    var pendingVirtualRestore by remember { mutableStateOf<BrowseRestore?>(null) }
    // "Add to virtual folder…" target (picker open while non-null) and the
    // virtual entry waiting for its removal confirmation.
    var addTarget by remember { mutableStateOf<AddTarget?>(null) }
    var removeEntry by remember { mutableStateOf<CatalogDb.Entry?>(null) }

    fun setVirtualView(on: Boolean) {
        virtualView = on
        crumbs = emptyList()
        entries = emptyList()
    }
    // An attached catalog is read-only, so a listing cannot change. Cache
    // every visited folder (including its recursive sizes): going back must
    // not recompute the tree, and closing must do no listing work at all.
    val entriesCache = remember(handle) {
        mutableMapOf<Pair<Long, Long>, List<CatalogDb.Entry>>()
    }
    var fileInfo by remember { mutableStateOf<CatalogDb.Entry?>(null) }
    var fileAudio by remember { mutableStateOf<CatalogDb.AudioMetadata?>(null) }
    var fileDescription by remember { mutableStateOf<String?>(null) }
    var descriptionEdit by remember { mutableStateOf<DescriptionEdit?>(null) }

    // One tap on a listing row, shared by the phone and tablet layouts: a
    // folder descends (virtual folders in virtual mode), a file opens info.
    fun openEntry(entry: CatalogDb.Entry) {
        if (!entry.isFolder) {
            fileInfo = entry
            return
        }
        when (val crumb = crumbs.lastOrNull()) {
            is Crumb.Virtual ->
                crumbs = crumbs + Crumb.Virtual(entry.virtualFolderId ?: entry.id, entry.name)
            is Crumb.Volume -> crumbs = crumbs + Crumb.Folder(crumb.id, entry.id, entry.name)
            is Crumb.Folder -> crumbs = crumbs + Crumb.Folder(crumb.volumeId, entry.id, entry.name)
            null -> {}
        }
    }

    // cataloging state: the setup dialog, the running scan (a full-screen
    // level with progress + cancel) and its outcome screen. The open
    // catalog is closed while scanning (the read-write flip needs
    // exclusive access) and re-opened from the outcome screen.
    var scanDialogOpen by remember { mutableStateOf(false) }
    // null = catalog a new volume; non-null = re-scan that volume
    var scanUpdateVolume by remember { mutableStateOf<CatalogDb.Volume?>(null) }
    var scanFolderPath by remember { mutableStateOf("") }
    var scanVolumeName by remember { mutableStateOf("") }
    // inline validation error under the folder field: the exact path as
    // typed, shown while the dialog stays open instead of failing later
    var scanFolderError by remember { mutableStateOf<String?>(null) }
    // the in-app folder chooser on top of the setup dialog
    var scanBrowseOpen by remember { mutableStateOf(false) }
    var scanRunning by remember { mutableStateOf(false) }
    var scanCancelling by remember { mutableStateOf(false) }
    var scanCurrentFolder by remember { mutableStateOf("") }
    var scanFolders by remember { mutableStateOf(0) }
    var scanFiles by remember { mutableStateOf(0) }
    var scanOutcome by remember { mutableStateOf<String?>(null) }
    var scanCatalogPath by remember { mutableStateOf("") }
    // server connection of the running/finished scan (the open session is
    // closed while scanning; the outcome screen reconnects with this)
    var scanServerTarget by remember { mutableStateOf<CatalogTarget.Server?>(null) }
    // phone volume screen long-press details
    var phoneVolumeInfo by remember { mutableStateOf<CatalogDb.Volume?>(null) }
    // phone volume screen ⋮ → Catalog status dialog (the tablet layout has
    // its own statusOpen)
    var phoneStatusOpen by remember { mutableStateOf(false) }
    // new-catalog setup dialog and its own in-app folder-chooser instance
    // (the scan chooser keeps its own path)
    var createDialogOpen by remember { mutableStateOf(false) }
    var createCatalogName by remember { mutableStateOf("") }
    var createFolderPath by remember {
        mutableStateOf(
            File(Environment.getExternalStorageDirectory(), "Download").absolutePath
        )
    }
    var createFolderError by remember { mutableStateOf<String?>(null) }
    var createBrowseOpen by remember { mutableStateOf(false) }
    val scanCancelFlag = remember { java.util.concurrent.atomic.AtomicBoolean(false) }

    // search state: [searchOpen] shows the search screen, [searchRun] is the
    // executed search whose results are on screen
    var searchText by remember { mutableStateOf("") }
    var searchOpen by remember { mutableStateOf(false) }
    var searchMode by remember { mutableStateOf(CatalogDb.SearchMode.CONTAINS) }
    var searchScope by remember { mutableStateOf(SearchScope.ALL) }
    // The executed search: results, paging and captions refer to it, while
    // the chips can already show the next selection.
    var searchRun by remember { mutableStateOf<SearchRun?>(null) }
    var searchHits by remember { mutableStateOf<List<CatalogDb.SearchHit>>(emptyList()) }
    var searchLoading by remember { mutableStateOf(false) }
    // keyset of the next page (null = no more) and the page fetch in flight
    var searchNext by remember { mutableStateOf<CatalogDb.SearchKey?>(null) }
    var searchMoreLoading by remember { mutableStateOf(false) }
    // Duration of the last completed search request (first page or a page
    // appended by "Load more"), shown next to the hit count.
    var searchMillis by remember { mutableStateOf<Long?>(null) }

    // Scope options come from the browse position: a volume is available
    // whenever one is open, a folder only inside one. A scope that no longer
    // applies falls back to all volumes instead of searching the wrong tree.
    val scopeVolume = crumbs.firstOrNull { it is Crumb.Volume } as? Crumb.Volume
    val scopeFolder = crumbs.lastOrNull() as? Crumb.Folder
    val scopeVirtual = crumbs.lastOrNull() as? Crumb.Virtual
    val effectiveScope = when {
        searchScope == SearchScope.FOLDER && scopeFolder != null -> SearchScope.FOLDER
        searchScope == SearchScope.VIRTUAL && scopeVirtual != null -> SearchScope.VIRTUAL
        searchScope == SearchScope.VOLUME && scopeVolume != null -> SearchScope.VOLUME
        else -> SearchScope.ALL
    }
    // Navigating invalidates the scope; closing and reopening search at the
    // same place keeps it.
    LaunchedEffect(crumbs) { searchScope = SearchScope.ALL }

    // The run that pressing Search would start right now. Chips and the text
    // field only change this; they never start a search themselves, so a
    // slow query cannot be triggered by a stray chip tap.
    fun pendingSearchRun(term: String = searchText.trim()) = SearchRun(
        term = term,
        mode = searchMode,
        scope = effectiveScope,
        volumeId = if (effectiveScope == SearchScope.VOLUME) scopeVolume?.id else null,
        folderId = if (effectiveScope == SearchScope.FOLDER) scopeFolder?.id else null,
        virtualFolderId = if (effectiveScope == SearchScope.VIRTUAL) scopeVirtual?.id else null,
    )

    // Long scans and searches keep the display on: when the device sleeps
    // the whole process is suspended and the work only resumes on wake-up.
    // One owner for the flag, so a finishing scan can never clear it while
    // a search still runs.
    val busyOnScreen = scanRunning || searchLoading || searchMoreLoading
    val rootView = LocalView.current
    DisposableEffect(busyOnScreen) {
        rootView.keepScreenOn = busyOnScreen
        onDispose { rootView.keepScreenOn = false }
    }
    var searchHitInfo by remember { mutableStateOf<CatalogDb.SearchHit?>(null) }

    // Application settings are a full-screen level, like search. The
    // toggles persist in SharedPreferences (survive app restarts, not just
    // recomposition): folder sizes are on by default, and audio-metadata
    // scanning is on by default too — the desktop's CatalogAudioMetadata
    // config default.
    var settingsOpen by rememberSaveable { mutableStateOf(false) }
    val settingsPrefs = remember {
        activity.getSharedPreferences(SETTINGS_PREFS, Context.MODE_PRIVATE)
    }
    var showFolderSizes by rememberSaveable {
        mutableStateOf(settingsPrefs.getBoolean("folderSizes", true))
    }
    // Appearance: follow the system theme unless the user picked one.
    var themeMode by rememberSaveable {
        mutableStateOf(settingsPrefs.getString("theme", "system").orEmpty())
    }
    val darkTheme = when (themeMode) {
        "light" -> false
        "dark" -> true
        else -> isSystemInDarkTheme()
    }
    var scanAudioMetadata by rememberSaveable {
        mutableStateOf(settingsPrefs.getBoolean("scanAudioMetadata", true))
    }
    var volumeMenuOpen by remember { mutableStateOf(false) }

    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current

    // Re-check the permission whenever the app comes back to the foreground:
    // the Settings screens are launched with plain startActivity (no result),
    // so returning from them only surfaces as an ON_RESUME here.
    val lifecycleOwner = LocalLifecycleOwner.current
    val currentHandle by rememberUpdatedState(handle)
    val currentHasAccess by rememberUpdatedState(hasAllFiles)
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                val granted = hasStorageAccess(activity)
                val changed = granted != currentHasAccess
                hasAllFiles = granted
                if (changed) {
                    status = when {
                        granted -> "Storage access granted."
                        currentHandle != null ->
                            "Storage access was revoked. The open catalog remains " +
                                    "attached; reopen it after restoring access."
                        else ->
                            "Storage access is off. Use Pick… to open through the " +
                                    "system file picker, or grant access for manual paths."
                    }
                }
                // Another activity/task or a newer open may have replaced the
                // process-owned attachment. Never let this screen query its
                // stale native handle when it returns to the foreground.
                val h = currentHandle
                if (h != null && !CatalogDb.isCurrent(h)) {
                    openGeneration++
                    handle = null
                    openCopyPath = null
                    catalogName = ""
                    volumes = emptyList()
                    crumbs = emptyList()
                    entries = emptyList()
                    fileInfo = null
                    fileAudio = null
                    searchOpen = false
                    searchRun = null
                    searchHits = emptyList()
                    searchHitInfo = null
                    entriesLoading = false
                    searchLoading = false
                    searchNext = null
                    searchMoreLoading = false
                    status = "Catalog was closed or replaced."
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val requestReadPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        val granted = hasStorageAccess(activity)
        hasAllFiles = granted
        status = if (granted) "Storage access granted."
        else "Read permission denied. Pick… still works through the system file picker."
    }

    fun resetBrowse() {
        crumbs = emptyList()
        entries = emptyList()
        virtualView = false
        virtualRoots = emptyList()
        fileInfo = null
        fileAudio = null
        searchOpen = false
        searchRun = null
        searchHits = emptyList()
        searchHitInfo = null
        entriesLoading = false
        searchLoading = false
        searchNext = null
        searchMoreLoading = false
    }

    fun closeSearch() {
        // Drop focus and the keyboard before the field leaves the screen: a
        // still-focused field plus a closing IME can leave the window panned.
        focusManager.clearFocus()
        keyboard?.hide()
        searchOpen = false
        searchRun = null
        searchHits = emptyList()
        searchText = ""
        searchLoading = false
        searchNext = null
        searchMoreLoading = false
    }

    fun runSearch() {
        val term = searchText.trim()
        if (term.isNotEmpty()) searchRun = pendingSearchRun(term)
    }

    /** Appends the next keyset page. Results are dropped unless the run and
     *  the catalog are still the ones that started the fetch. */
    fun loadMoreSearch() {
        val h = handle ?: return
        val run = searchRun ?: return
        val after = searchNext ?: return
        if (searchMoreLoading || searchLoading) return
        searchMoreLoading = true
        scope.launch {
            val started = System.nanoTime()
            val page = try {
                withContext(CatalogDb.dispatcher) {
                    CatalogDb.search(
                        h, run.term, SEARCH_LIMIT, run.mode, after,
                        run.volumeId, run.folderId, run.virtualFolderId,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                activity.runOnUiThread { status = "Search failed: ${e.message}" }
                null
            }
            val elapsedMs = (System.nanoTime() - started) / 1_000_000
            activity.runOnUiThread {
                searchMoreLoading = false
                if (page != null && searchRun == run && handle == h) {
                    searchHits = searchHits + page.hits
                    searchNext = page.next
                    searchMillis = elapsedMs
                }
            }
        }
    }

    /** Moves a successfully opened catalog to the front of the local history. */
    fun recordRecent(path: String?, uri: String?, name: String) {
        val key = path ?: uri ?: return
        val displayName = name.ifBlank {
            path?.let { File(it).name }
                ?: uri?.substringAfterLast('/')
                ?: "Catalog"
        }
        val entry = RecentCatalog(path, uri, displayName, System.currentTimeMillis())
        val updated = (listOf(entry) + recent.filter { (it.path ?: it.uri) != key })
            .take(MAX_RECENT_CATALOGS)
        recent = updated
        saveRecent(recentPrefs, updated)
        if (path != null) dbPath = path
    }

    /** Same for a server connection: the entry reconnects directly when the
     *  password was remembered, otherwise it reopens the prefilled dialog. */
    fun recordServerRecent(target: CatalogTarget.Server) {
        val entry = RecentCatalog(
            path = null,
            uri = null,
            name = target.displayName,
            lastOpened = System.currentTimeMillis(),
            serverHost = target.host,
            serverPort = target.port,
            serverDatabase = target.database,
            serverUser = target.user,
            serverPassword = if (serverSavePassword) target.password else "",
        )
        val updated = (listOf(entry) + recent.filter { it.serverKey != entry.serverKey })
            .take(MAX_RECENT_CATALOGS)
        recent = updated
        saveRecent(recentPrefs, updated)
    }

    /**
     * Invalidates the UI handle immediately, then detaches on the database
     * worker. A native query already in progress finishes before detach; the
     * private copy is deleted only afterwards. This also runs when Back
     * destroys the activity, without blocking the main thread.
     */
    fun closeOpen() {
        openGeneration++
        val generation = openGeneration
        val h = handle
        val copy = openCopyPath
        handle = null
        openCopyPath = null
        catalogPathLine = null
        serverConnection = null
        catalogName = ""
        opening = false
        volumes = emptyList()
        streamPrompt = null
        rwPromptPath = null
        copyPromptPath = null
        copyPromptError = ""
        if (copy != null && dbPath == copy) dbPath = ""

        if (h != null) {
            CatalogDb.closeCatalogAsync(h) { closed ->
                activity.runOnUiThread {
                    if (!activity.isFinishing && !activity.isDestroyed &&
                        generation == openGeneration
                    ) {
                        status = if (closed) "Catalog closed."
                        else "Catalog close is pending; cleanup will retry."
                    }
                }
            }
        }
        resetBrowse()
    }

    // Composition disposal is the normal Back/finish path. Without this,
    // finishing the Activity leaves its raw native handle attached while the
    // process stays cached, and a later Activity cannot recover that handle.
    val currentCloseOpen by rememberUpdatedState(::closeOpen)
    DisposableEffect(Unit) {
        onDispose { currentCloseOpen() }
    }

    fun openInPlace(
        path: String,
        privateCopy: Boolean,
        displayName: String = File(path).name,
        onOpened: () -> Unit = {},
        originalPath: String? = null,
    ) {
        val generation = ++openGeneration
        opening = true
        val fbHome = try {
            ensureFirebirdHome(activity)
        } catch (e: Throwable) {
            opening = false
            status = "Open failed: ${e.message}"
            if (privateCopy) File(path).delete()
            return
        }
        status = "Opening ${File(path).name}…"
        // Reset before the asynchronous open: a launch-intent search may
        // already be waiting for the new handle and must survive completion.
        resetBrowse()
        CatalogDb.openCatalogAsync(
            CatalogTarget.Local(path),
            fbHome,
            privateCopyPath = if (privateCopy) path else null,
        ) { result ->
            activity.runOnUiThread {
                val stale = generation != openGeneration ||
                        activity.isFinishing || activity.isDestroyed
                if (stale) {
                    if (result is CatalogDb.OpenResult.Success) {
                        // A newer open may already have closed this handle;
                        // CatalogDb then treats this as a harmless stale close.
                        CatalogDb.closeCatalogAsync(result.catalog.session)
                    } else if (privateCopy &&
                        !(result as CatalogDb.OpenResult.Failure).privateCopyRetained
                    ) {
                        // Never attached, or already detached successfully.
                        File(path).delete()
                    }
                    return@runOnUiThread
                }

                opening = false
                when (result) {
                    is CatalogDb.OpenResult.Success -> {
                        val opened = result.catalog
                        handle = opened.session
                        openCopyPath = if (privateCopy) path else null
                        // The file the user must be able to identify: the
                        // real catalog for in-place opens, the original
                        // behind a private copy; a provider stream has no
                        // file path to name.
                        catalogPathLine = if (privateCopy) originalPath else path
                        catalogName = displayName
                        volumes = opened.volumes
                        status = when {
                            opened.readOnly ->
                                "Open. Schema version ${opened.version}."
                            privateCopy ->
                                "Open (private copy). Schema version ${opened.version} — the " +
                                        "original catalog is untouched; the copy is deleted on close."
                            else ->
                                "Open. Schema version ${opened.version} — WARNING: read-write " +
                                        "catalog opened in place; the engine may modify it and " +
                                        "trigger a re-sync."
                        }
                        if (!privateCopy) recordRecent(path, null, File(path).name)
                        else onOpened()
                    }
                    is CatalogDb.OpenResult.Failure -> {
                        handle = null
                        openCopyPath = null
                        catalogPathLine = null
                        catalogName = ""
                        volumes = emptyList()
                        if (privateCopy) {
                            // false means the copy was never attached or was
                            // already detached; true leaves it untouched until
                            // the process-owned retry succeeds.
                            if (!result.privateCopyRetained) File(path).delete()
                            if (dbPath == path) dbPath = ""
                        }
                        val detail = result.error.message.orEmpty()
                        val inUse = detail.contains("in use", ignoreCase = true) ||
                                detail.contains("lock", ignoreCase = true) ||
                                detail.contains("shared", ignoreCase = true)
                        status = when {
                            result.nativeCleanupPending ->
                                "Open failed: $detail. Native cleanup is pending; wait for " +
                                        "it to finish before retrying or copying this catalog."
                            inUse ->
                                "The catalog may be open in another program. Close it " +
                                        "there and try again. ($detail)"
                            else -> "Open failed: $detail"
                        }
                        // Copying is a fallback for storage/provider failures,
                        // not for a catalog another process is actively using.
                        if (!privateCopy && !inUse && !result.nativeCleanupPending &&
                            File(path).isFile
                        ) {
                            copyPromptError = detail
                            copyPromptPath = path
                        }
                    }
                }
            }
        }
    }

    fun beginCopy(path: String) {
        val delayMs = debugCopyDelayMs(activity)
        val src = File(path)
        val dest = File(
            File(activity.filesDir, "catalogs"),
            "private-copy-${UUID.randomUUID()}.vvv",
        )
        dest.parentFile?.mkdirs()
        val need = src.length() + (16L shl 20)
        if (dest.parentFile!!.usableSpace < need) {
            status = "Not enough free space in app storage: " +
                    "${formatSize(need)} needed, " +
                    "${formatSize(dest.parentFile!!.usableSpace)} available."
            return
        }

        closeOpen()
        if (dest.exists() && !dest.delete()) {
            status = "Could not replace the previous private copy in app storage."
            return
        }

        val generation = openGeneration
        copying = true
        copyPercent = 0
        status = "Copying ${formatSize(src.length())} to app storage… this copy " +
                "is deleted when you close the catalog."
        Thread {
            try {
                copyWithProgress(src, dest) { done, total ->
                    val pct = if (total > 0) ((done * 100) / total).toInt() else 0
                    activity.runOnUiThread {
                        if (generation == openGeneration && !activity.isFinishing &&
                            !activity.isDestroyed
                        ) {
                            copyPercent = pct
                            status = "Copying to app storage… $pct%"
                        }
                    }
                }
                if (delayMs > 0L) Thread.sleep(delayMs)
                activity.runOnUiThread {
                    if (generation != openGeneration || activity.isFinishing ||
                        activity.isDestroyed
                    ) {
                        dest.delete()
                        return@runOnUiThread
                    }
                    copying = false
                    if (pendingIncoming != null) {
                        dest.delete()
                        dbPath = ""
                    } else {
                        dbPath = dest.absolutePath
                        openInPlace(
                            dest.absolutePath,
                            privateCopy = true,
                            displayName = src.name,
                            onOpened = { recordRecent(src.path, null, src.name) },
                            originalPath = path,
                        )
                    }
                }
            } catch (e: Throwable) {
                dest.delete()
                activity.runOnUiThread {
                    if (generation == openGeneration && !activity.isFinishing &&
                        !activity.isDestroyed
                    ) {
                        copying = false
                        if (pendingIncoming == null) status = "Copy failed: ${e.message}"
                    }
                }
            }
        }.start()
    }

    /** Copies a content:// stream into app storage and opens it read-only
     *  there. Sync/cloud providers hand out no resolvable file path, and
     *  Firebird needs a real file; the copy is deleted on close. */
    fun beginStreamCopy(uri: Uri) {
        val delayMs = debugCopyDelayMs(activity)
        if (copying) {
            status = "A copy is still in progress — please wait."
            return
        }
        val dest = File(
            File(activity.filesDir, "catalogs"),
            "private-copy-${UUID.randomUUID()}.vvv",
        )
        dest.parentFile?.mkdirs()
        val knownSize = contentSize(activity, uri)
        if (knownSize != null) {
            val need = knownSize + (16L shl 20)
            val free = dest.parentFile?.usableSpace ?: 0L
            if (free < need) {
                status = "Not enough free space in app storage: " +
                        "${formatSize(need)} needed, ${formatSize(free)} available."
                return
            }
        }

        closeOpen()
        if (dest.exists() && !dest.delete()) {
            status = "Could not replace the previous private copy in app storage."
            return
        }

        val name = displayName(activity, uri)
            ?: uri.lastPathSegment
            ?: "catalog"
        val generation = openGeneration
        copying = true
        copyPercent = if (knownSize != null) 0 else -1
        status = "Copying $name into app storage" +
                (knownSize?.let { " (${formatSize(it)})" } ?: "") +
                "… the copy is deleted when you close it."
        Thread {
            try {
                copyUriWithProgress(activity, uri, dest, knownSize) { done, total ->
                    val pct = if (total != null && total > 0) {
                        ((done * 100) / total).toInt()
                    } else -1
                    activity.runOnUiThread {
                        if (generation == openGeneration && !activity.isFinishing &&
                            !activity.isDestroyed
                        ) {
                            copyPercent = pct
                            if (pct >= 0) status = "Copying to app storage… $pct%"
                        }
                    }
                }
                if (delayMs > 0L) Thread.sleep(delayMs)
                activity.runOnUiThread {
                    if (generation != openGeneration || activity.isFinishing ||
                        activity.isDestroyed
                    ) {
                        dest.delete()
                        return@runOnUiThread
                    }
                    copying = false
                    if (pendingIncoming != null) {
                        dest.delete()
                        dbPath = ""
                    } else {
                        dbPath = dest.absolutePath
                        openInPlace(
                            dest.absolutePath,
                            privateCopy = true,
                            displayName = name,
                            onOpened = { recordRecent(null, uri.toString(), name) },
                        )
                    }
                }
            } catch (e: Throwable) {
                dest.delete()
                activity.runOnUiThread {
                    if (generation == openGeneration && !activity.isFinishing &&
                        !activity.isDestroyed
                    ) {
                        copying = false
                        if (pendingIncoming == null) {
                            status = "Could not read the shared file: ${e.message}"
                        }
                    }
                }
            }
        }.start()
    }

    /** Decides how to open [path] *without* attaching first (an attach itself
     *  writes to a read-write catalog). */
    fun startOpen(path: String, mode: String) {
        if (copying) {
            status = "A copy is still in progress — please wait."
            return
        }
        if (!hasAllFiles) {
            status = "Storage access is required for manual paths. Use Pick… " +
                    "or grant access."
            explainStorageAccess = true
            return
        }
        val file = File(path)
        if (!file.exists()) {
            status = "File not found: $path"
            return
        }
        val header = try { CatalogDb.header(path) } catch (_: Throwable) { null }
        if (header == null) {
            status = "Not a Firebird database (or not readable): $path"
            return
        }
        if (header.odsMajor < 13) {
            status = "This catalog uses the legacy ${header.format} format (VVV 1.5). " +
                    "Convert it on the PC with the catalog converter first."
            return
        }
        if (header.readOnly || mode == MainActivity.MODE_INPLACE) {
            openInPlace(path, privateCopy = false)
            return
        }
        if (mode == MainActivity.MODE_COPY) {
            beginCopy(path)
            return
        }
        status = "Catalog is read-write (${header.format}) — choose how to open it."
        rwPromptPath = path
    }

    /** Persists the last server connection; the password only when the
     *  user chose to remember it. */
    fun rememberServerConnection(target: CatalogTarget.Server) {
        serverPrefs.edit()
            .putString("host", target.host)
            .putString("port", target.port.orEmpty())
            .putString("database", target.database)
            .putString("user", target.user)
            .putBoolean("savePassword", serverSavePassword)
            .apply()
        // Keystore-encrypted; an empty value forgets it.
        ServerPasswordStore.save(
            serverPrefs,
            if (serverSavePassword) target.password else "",
        )
    }

    /** Opens a remote catalog. The local-only steps (header checks, RW
     *  prompt, private copy, file-identity guard) do not apply: the server
     *  owns the file. */
    fun openServerTarget(target: CatalogTarget.Server) {
        val generation = ++openGeneration
        opening = true
        status = "Connecting to ${target.connectionString}…"
        resetBrowse()
        val fbHome = try {
            ensureFirebirdHome(activity)
        } catch (e: Throwable) {
            opening = false
            status = "Open failed: ${e.message}"
            return
        }
        CatalogDb.openCatalogAsync(target, fbHome) { result ->
            activity.runOnUiThread {
                val stale = generation != openGeneration ||
                        activity.isFinishing || activity.isDestroyed
                if (stale) {
                    if (result is CatalogDb.OpenResult.Success) {
                        CatalogDb.closeCatalogAsync(result.catalog.session)
                    }
                    return@runOnUiThread
                }
                opening = false
                when (result) {
                    is CatalogDb.OpenResult.Success -> {
                        val opened = result.catalog
                        handle = opened.session
                        openCopyPath = null
                        serverConnection = target
                        dbPath = ""
                        catalogPathLine = target.connectionString
                        catalogName = target.displayName
                        volumes = opened.volumes
                        status = "Open (server). Schema version ${opened.version}." +
                                if (opened.readOnly) {
                                    " The catalog is read-only on the server."
                                } else {
                                    " The catalog is read-write on the server."
                                }
                        recordServerRecent(target)
                    }
                    is CatalogDb.OpenResult.Failure -> {
                        handle = null
                        openCopyPath = null
                        catalogPathLine = null
                        catalogName = ""
                        volumes = emptyList()
                        status = "Open failed: ${result.error.message}"
                    }
                }
            }
        }
    }

    /** Opens the server dialog with a clean test/error state. A probe still
     *  running from an earlier dialog is invalidated (its result is dropped). */
    fun openServerDialog() {
        serverTestSeq++
        serverTesting = false
        serverTestMessage = null
        serverError = null
        serverDialogOpen = true
    }

    fun openServerFromDialog() {
        val host = serverHost.trim()
        val database = serverDatabase.trim()
        if (host.isBlank() || database.isBlank()) {
            serverError = "Server and database are required."
            return
        }
        val target = CatalogTarget.Server(
            host = host,
            port = serverPort.trim().takeIf { it.isNotEmpty() },
            database = database,
            user = serverUser.trim().ifBlank { "SYSDBA" },
            password = serverPassword,
        )
        rememberServerConnection(target)
        serverError = null
        serverDialogOpen = false
        openServerTarget(target)
    }

    /** Probes the entered connection: a real authenticated attach, closed
     *  again right away. Reports the schema version and the server-side
     *  read-only state, or the engine's error. */
    fun testServerConnection() {
        val host = serverHost.trim()
        val database = serverDatabase.trim()
        if (host.isBlank() || database.isBlank()) {
            serverError = "Server and database are required."
            return
        }
        val target = CatalogTarget.Server(
            host = host,
            port = serverPort.trim().takeIf { it.isNotEmpty() },
            database = database,
            user = serverUser.trim().ifBlank { "SYSDBA" },
            password = serverPassword,
        )
        val seq = ++serverTestSeq
        serverTesting = true
        serverError = null
        serverTestMessage = null
        val fbHome = try {
            ensureFirebirdHome(activity)
        } catch (e: Throwable) {
            serverTesting = false
            serverError = "Connection test failed: ${e.message}"
            return
        }
        CatalogDb.openCatalogAsync(target, fbHome) { result ->
            activity.runOnUiThread {
                if (seq != serverTestSeq) {
                    // Fields changed while the attach was running: drop it.
                    if (result is CatalogDb.OpenResult.Success) {
                        CatalogDb.closeCatalogAsync(result.catalog.session)
                    }
                    return@runOnUiThread
                }
                serverTesting = false
                when (result) {
                    is CatalogDb.OpenResult.Success -> {
                        val opened = result.catalog
                        serverTestMessage = "Connection OK: schema ${opened.version}, " +
                                (if (opened.readOnly) "read-only" else "read-write") +
                                " on the server."
                        CatalogDb.closeCatalogAsync(opened.session)
                    }
                    is CatalogDb.OpenResult.Failure -> {
                        serverError = "Connection failed: ${result.error.message}"
                    }
                }
            }
        }
    }

    /** Re-flags an unflagged catalog read-only (repair after an interrupted
     *  scan or a killed process), then re-opens it through the normal path. */
    fun restoreReadOnlyFlag(path: String) {
        val fbHome = try {
            ensureFirebirdHome(activity)
        } catch (e: Throwable) {
            status = "Could not restore the read-only flag: ${e.message}"
            return
        }
        status = "Restoring the read-only flag…"
        scope.launch {
            val error = try {
                withContext(CatalogDb.dispatcher) {
                    CatalogScanner.restoreReadOnlyFlag(fbHome, path)
                }
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                e
            }
            activity.runOnUiThread {
                if (error == null) {
                    status = "Read-only flag restored."
                    startOpen(path, MainActivity.MODE_AUTO)
                } else {
                    status = "Could not restore the read-only flag: ${error.message}"
                }
            }
        }
    }

    // ---- cataloging (0.8-dev round) -------------------------------------

    fun openScanDialogForNew() {
        scanUpdateVolume = null
        scanFolderPath = ""
        scanVolumeName = ""
        scanFolderError = null
        scanDialogOpen = true
    }

    fun openScanDialogForUpdate(volume: CatalogDb.Volume) {
        scanUpdateVolume = volume
        scanFolderPath = volume.physicalPath.orEmpty()
        scanVolumeName = volume.name
        scanFolderError = null
        scanDialogOpen = true
    }

    // ---- virtual folder editing (0.10-dev-2) ----------------------------

    /** Runs [edit] in one write transaction: the open session closes first
     *  (the read-write flip needs exclusive access), then the catalog opens
     *  again and the location in [restore] comes back. */
    fun runVirtualWrite(restore: BrowseRestore, edit: (Long) -> Unit) {
        if (virtualBusy) return
        val server = serverConnection
        val path = server?.connectionString ?: dbPath
        if (openCopyPath != null) {
            virtualNotice = "This catalog is a temporary private copy - open the " +
                    "original catalog file to edit it."
            return
        }
        virtualBusy = true
        closeOpen()
        scope.launch {
            val error = try {
                val fbHome = ensureFirebirdHome(activity)
                withContext(CatalogDb.dispatcher) {
                    CatalogScanner.runWriteTransaction(fbHome, path, server) { h ->
                        edit(h)
                    }
                }
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                e.message ?: e.toString()
            }
            activity.runOnUiThread {
                virtualBusy = false
                if (error != null) virtualNotice = "Virtual folder edit failed: $error"
                pendingVirtualRestore = restore
                if (server != null) openServerTarget(server)
                else startOpen(path, MainActivity.MODE_AUTO)
            }
        }
    }

    fun openVirtualCreate(father: Crumb.Virtual?) {
        val siblings = if (father == null) {
            virtualRoots.map { it.name }
        } else {
            entries.filter { it.isFolder }.map { it.name }
        }
        virtualEdit = VirtualEdit(
            title = if (father == null) "New virtual folder" else "New subfolder",
            initialName = "",
            fatherId = father?.id,
            renameId = null,
            siblingNames = siblings,
        )
        virtualEditText = ""
        virtualEditError = null
    }

    fun openVirtualRename() {
        val crumb = crumbs.lastOrNull() as? Crumb.Virtual ?: return
        val h = handle ?: return
        scope.launch {
            val folder = withContext(CatalogDb.dispatcher) {
                CatalogDb.virtualFolder(h, crumb.id)
            }
            val siblings = if (folder != null) {
                withContext(CatalogDb.dispatcher) {
                    CatalogDb.virtualFolders(h, folder.fatherId)
                }
            } else {
                emptyList()
            }
            activity.runOnUiThread {
                when {
                    folder == null ->
                        virtualNotice = "The virtual folder no longer exists."
                    folder.physPathId != null ->
                        virtualNotice = "\"${crumb.title}\" mirrors a physical folder " +
                                "and cannot be renamed."
                    else -> {
                        virtualEdit = VirtualEdit(
                            title = "Rename virtual folder",
                            initialName = folder.name,
                            fatherId = folder.fatherId,
                            renameId = folder.id,
                            siblingNames = siblings
                                .filter { it.id != folder.id }
                                .map { it.name },
                        )
                        virtualEditText = folder.name
                        virtualEditError = null
                    }
                }
            }
        }
    }

    fun confirmVirtualEdit() {
        val edit = virtualEdit ?: return
        val name = virtualEditText.trim()
        if (name.isEmpty()) {
            virtualEditError = "Enter a name."
            return
        }
        if (edit.renameId != null && name == edit.initialName) {
            virtualEdit = null
            return
        }
        if (edit.siblingNames.any { it == name }) {
            virtualEditError = "A folder with this name already exists here."
            return
        }
        val restore = if (edit.renameId != null) {
            BrowseRestore(
                virtual = true,
                crumbs = crumbs.dropLast(1) + Crumb.Virtual(edit.renameId, name),
            )
        } else {
            BrowseRestore(virtual = true, crumbs = crumbs)
        }
        virtualEdit = null
        val sql: String
        val params: Array<String?>
        val types: String
        when {
            edit.renameId != null -> {
                sql = "EXECUTE BLOCK (ID BIGINT = ?, NEWNAME VARCHAR(500) = ?) AS " +
                        "DECLARE STATUS INTEGER; BEGIN " +
                        "EXECUTE PROCEDURE SP_RENAME_VIRTUALPATH(:ID, :NEWNAME) " +
                        "RETURNING_VALUES(:STATUS); END"
                params = arrayOf(edit.renameId.toString(), name)
                types = "is"
            }
            edit.fatherId == null -> {
                sql = "EXECUTE BLOCK (FNAME VARCHAR(500) = ?) AS DECLARE ID BIGINT; BEGIN " +
                        "EXECUTE PROCEDURE SP_CREATE_UNIQUE_VIRTUALPATH(:FNAME, NULL, NULL) " +
                        "RETURNING_VALUES(:ID); END"
                params = arrayOf(name)
                types = "s"
            }
            else -> {
                sql = "EXECUTE BLOCK (FATHER BIGINT = ?, FNAME VARCHAR(500) = ?) AS " +
                        "DECLARE ID BIGINT; BEGIN " +
                        "EXECUTE PROCEDURE SP_CREATE_UNIQUE_VIRTUALPATH(:FNAME, :FATHER, NULL) " +
                        "RETURNING_VALUES(:ID); END"
                params = arrayOf(edit.fatherId.toString(), name)
                types = "is"
            }
        }
        runVirtualWrite(restore) { h ->
            CatalogDb.executeUpdate(h, sql, params, types)
        }
    }

    fun requestVirtualDelete() {
        val crumb = crumbs.lastOrNull() as? Crumb.Virtual ?: return
        virtualDelete = CatalogDb.VirtualFolder(crumb.id, crumb.title, null, null)
    }

    fun confirmVirtualDelete() {
        val target = virtualDelete ?: return
        virtualDelete = null
        runVirtualWrite(BrowseRestore(virtual = true, crumbs = crumbs.dropLast(1))) { h ->
            CatalogDb.executeUpdate(
                h,
                "EXECUTE BLOCK (ID BIGINT = ?) AS BEGIN " +
                        "EXECUTE PROCEDURE SP_DELETE_VIRTUAL_FOLDER(:ID); END",
                arrayOf(target.id.toString()),
                "i",
            )
        }
    }

    /** Adds a physical file, folder or volume to [virtualFolderId]. */
    fun addToVirtualFolder(target: AddTarget, virtualFolderId: Long) {
        addTarget = null
        val restore = BrowseRestore(
            virtual = virtualView,
            crumbs = crumbs,
            notice = "\"${target.label}\" was added to the virtual folder.",
        )
        runVirtualWrite(restore) { h ->
            when (target.kind) {
                AddKind.FILE -> CatalogDb.executeUpdate(
                    h,
                    "EXECUTE PROCEDURE SP_ADD_PHYSFILE_TO_VIRTUALPATH(?, ?)",
                    arrayOf(target.id.toString(), virtualFolderId.toString()),
                    "ii",
                )
                AddKind.FOLDER -> CatalogDb.executeUpdate(
                    h,
                    "EXECUTE PROCEDURE SP_APPEND_PHYSPTH_TO_VIRTUALPTH(?, ?)",
                    arrayOf(target.id.toString(), virtualFolderId.toString()),
                    "ii",
                )
                AddKind.VOLUME -> CatalogDb.executeUpdate(
                    h,
                    "EXECUTE PROCEDURE SP_ADD_VOLUME_TO_VIRTUALPATH(?, ?, ?)",
                    arrayOf(
                        target.id.toString(),
                        target.rootPathId.toString(),
                        virtualFolderId.toString(),
                    ),
                    "iii",
                )
            }
        }
    }

    /** Removes one entry row from the open virtual folder. */
    fun removeVirtualEntry(entry: CatalogDb.Entry) {
        val virtualFileId = entry.virtualFileId ?: return
        removeEntry = null
        runVirtualWrite(
            BrowseRestore(
                virtual = true,
                crumbs = crumbs,
                notice = "\"${entry.name}\" was removed from the virtual folder.",
            )
        ) { h ->
            CatalogDb.executeUpdate(
                h,
                "DELETE FROM VIRTUAL_FILES WHERE FILE_ID = ?",
                arrayOf(virtualFileId.toString()),
                "i",
            )
        }
    }

    /** Opens the folder picker for a volume after resolving its root PATH_ID. */
    fun addVolumeToVirtual(volume: CatalogDb.Volume) {
        val h = handle ?: return
        scope.launch {
            val root = try {
                withContext(CatalogDb.dispatcher) { CatalogDb.rootPathId(h, volume.id) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                activity.runOnUiThread { virtualNotice = "Volume root unavailable: ${e.message}" }
                return@launch
            }
            activity.runOnUiThread {
                addTarget = AddTarget(AddKind.VOLUME, volume.id, root, volume.name)
            }
        }
    }

    /** Stores (or clears, on blank) a file's or volume's description. */
    fun saveDescription(edit: DescriptionEdit, text: String) {
        descriptionEdit = null
        val value = text.trimEnd().ifBlank { null }
        runVirtualWrite(
            BrowseRestore(virtualView, crumbs, notice = "Description saved.")
        ) { h ->
            val sql = when (edit.kind) {
                DescriptionKind.FILE ->
                    "UPDATE FILES SET FILE_DESCRIPTION = ? WHERE FILE_ID = ?"
                DescriptionKind.VOLUME ->
                    "UPDATE VOLUMES SET VOLUME_DESCRIPTION = ? WHERE VOLUME_ID = ?"
            }
            CatalogDb.executeUpdate(
                h,
                sql,
                arrayOf(value, edit.id.toString()),
                if (value == null) "ni" else "si",
            )
        }
    }

    fun reopenAfterScan() {
        scanOutcome = null
        val server = scanServerTarget
        scanServerTarget = null
        if (server != null) {
            openServerTarget(server)
            return
        }
        val path = scanCatalogPath
        if (path.isNotBlank()) startOpen(path, MainActivity.MODE_AUTO)
    }

    fun startScan() {
        val targetVolume = scanUpdateVolume
        val folder = scanFolderPath.trim()
        val name = scanVolumeName.trim()
        // The catalog is closed for the scan; keep the server connection so
        // the outcome screen can reconnect.
        val server = serverConnection
        val catalogPath = server?.connectionString ?: dbPath
        if (folder.isBlank()) return
        if (targetVolume == null && name.isBlank()) return
        if (openCopyPath != null) {
            scanDialogOpen = false
            scanOutcome = "This catalog is a temporary private copy — open the " +
                    "original catalog file to scan into it."
            return
        }
        // Refuse before anything closes or runs: keep the dialog open and
        // show the exact string that was tried, so a typo (or a path the
        // tablet keyboard mangled) is immediately visible instead of
        // surfacing as a failed scan after the fact.
        if (!File(folder).isDirectory) {
            scanFolderError = "No folder at this path: $folder"
            return
        }
        scanFolderError = null
        scanDialogOpen = false
        scanCancelFlag.set(false)
        scanCatalogPath = catalogPath
        scanServerTarget = server
        closeOpen() // local scans: the read-write flip needs exclusive access
        scanRunning = true
        scanCancelling = false
        scanCurrentFolder = folder
        scanFolders = 0
        scanFiles = 0
        status = "Scanning \"${targetVolume?.name ?: name}\"…"
        scope.launch {
            val outcome = try {
                val fbHome = ensureFirebirdHome(activity)
                withContext(CatalogDb.dispatcher) {
                    // The walk reports every folder; post at most five UI
                    // updates per second so a huge tree cannot flood the
                    // main thread. The outcome screen shows the final counts.
                    var lastProgressPost = 0L
                    val progress: (String, Int, Int) -> Unit = { path, folders, files ->
                        val now = System.currentTimeMillis()
                        if (now - lastProgressPost >= 200) {
                            lastProgressPost = now
                            activity.runOnUiThread {
                                scanCurrentFolder = path
                                scanFolders = folders
                                scanFiles = files
                            }
                        }
                    }
                    if (targetVolume == null) {
                        val r = CatalogScanner.catalogVolume(
                            fbHome, catalogPath, folder, name,
                            withAudioMetadata = scanAudioMetadata,
                            isCancelled = { scanCancelFlag.get() },
                            onProgress = progress,
                            server = server,
                        )
                        "Added ${r.addedFiles} files in ${r.addedFolders} folders " +
                                "to the new volume \"${r.volumeName}\"." +
                                unreadableNote(r.unreadableFolders, kept = false)
                    } else {
                        val r = CatalogScanner.updateVolume(
                            fbHome, catalogPath, targetVolume.id, folder,
                            withAudioMetadata = scanAudioMetadata,
                            isCancelled = { scanCancelFlag.get() },
                            onProgress = progress,
                            server = server,
                        )
                        "Volume \"${targetVolume.name}\": added ${r.addedFiles} files " +
                                "(${r.addedFolders} folders), updated ${r.updatedFiles}, " +
                                "deleted ${r.deletedFiles} files (${r.deletedFolders} " +
                                "folders), ${r.unchangedFiles} unchanged." +
                                unreadableNote(r.unreadableFolders, kept = true)
                    }
                }
            } catch (e: CatalogScanner.ScanCancelledException) {
                "Scan cancelled — nothing was written."
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                "Scan failed: ${e.message}"
            }
            activity.runOnUiThread {
                scanRunning = false
                scanCancelling = false
                scanOutcome = outcome
            }
        }
    }

    /** Copies the empty schema-25 catalog from the app assets into the
     *  chosen folder and opens it — the same artifact the desktop's
     *  "New catalog" produces (restore of the empty template, upgraded
     *  through the official script chain; see local notes §3.2). The
     *  copy keeps the read-only flag, so the catalog opens without the
     *  read-write prompt and the first scan flips it exactly like any
     *  desktop-made catalog. */
    fun createCatalog() {
        val folder = createFolderPath.trim()
        val rawName = createCatalogName.trim()
        if (rawName.isBlank()) return
        if (rawName.any { it == '/' || it == '\\' }) {
            createFolderError = "The catalog name must not contain \"/\"."
            return
        }
        if (!File(folder).isDirectory) {
            createFolderError = "No folder at this path: $folder"
            return
        }
        val name = if (rawName.endsWith(".vvv", ignoreCase = true)) rawName else "$rawName.vvv"
        val target = File(folder, name)
        if (target.exists()) {
            createFolderError = "A file named \"$name\" already exists there."
            return
        }
        createFolderError = null
        createDialogOpen = false
        status = "Creating ${target.name}…"
        scope.launch {
            try {
                withContext(CatalogDb.dispatcher) {
                    activity.assets.open(EMPTY_CATALOG_ASSET).use { input ->
                        target.outputStream().use { output -> input.copyTo(output) }
                    }
                }
                activity.runOnUiThread {
                    dbPath = target.absolutePath
                    startOpen(target.absolutePath, MainActivity.MODE_AUTO)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                target.delete()
                activity.runOnUiThread {
                    status = "Catalog creation failed: ${e.message}"
                }
            }
        }
    }

    /** Asks before copying a provider stream: a big catalog must not quietly
     *  fill app storage, and the user should know the view is a snapshot. */
    fun requestStreamCopy(uri: Uri) {
        if (copying) {
            pendingIncoming = uri
            status = "Another catalog is queued; it will open after this copy."
            return
        }
        val name = displayName(activity, uri) ?: uri.lastPathSegment ?: "catalog"
        Log.i("VVVdroid", "stream source (no file path): $uri")
        streamPrompt = StreamSource(uri, name, contentSize(activity, uri))
    }

    /** Opens a `file://`/`content://` catalog: in place when the URI maps to a
     *  real file, as a private stream copy otherwise. */
    fun openIncoming(uri: Uri) {
        persistReadPermission(activity, uri)
        val name = displayName(activity, uri) ?: uri.lastPathSegment ?: "catalog"
        if (copying) {
            pendingIncoming = uri
            status = "Another catalog is queued; it will open after this copy."
            Log.i("VVVdroid", "Queued ACTION_VIEW during copy")
            return
        }
        closeOpen()
        rwPromptPath = null
        val path = localPathFor(activity, uri)
        if (path != null) {
            dbPath = path
            status = "Opening $name…"
            startOpen(path, MainActivity.MODE_AUTO)
        } else if (uri.scheme == "file") {
            // A file:// path needs "All files access"; a stream copy is not
            // possible because the same permission would be required.
            status = "Cannot read $name — grant \"All files access\" to open " +
                    "catalogs where they are stored."
        } else {
            requestStreamCopy(uri)
        }
    }

    // Do not consume a file-manager request that arrives during a copy. Once
    // the copy worker finishes, the latest queued URI gets its own normal open.
    LaunchedEffect(copying, pendingIncoming) {
        val uri = pendingIncoming
        if (!copying && uri != null) {
            pendingIncoming = null
            openIncoming(uri)
        }
    }

    fun openRecent(item: RecentCatalog) {
        if (item.isServer) {
            serverHost = item.serverHost.orEmpty()
            serverPort = item.serverPort.orEmpty()
            serverDatabase = item.serverDatabase.orEmpty()
            serverUser = item.serverUser.orEmpty()
            serverPassword = item.serverPassword.orEmpty()
            val target = CatalogTarget.Server(
                host = serverHost,
                port = serverPort.takeIf { it.isNotBlank() },
                database = serverDatabase,
                user = serverUser,
                password = serverPassword,
            )
            // Without a remembered password the dialog opens prefilled.
            if (serverPassword.isNotBlank()) openServerTarget(target)
            else openServerDialog()
        } else if (item.path != null) {
            dbPath = item.path
            startOpen(item.path, MainActivity.MODE_AUTO)
        } else if (item.uri != null) {
            openIncoming(Uri.parse(item.uri))
        }
    }

    fun openVolume(volume: CatalogDb.Volume) {
        val h = handle ?: return
        // Drop the previous volume's crumbs right away: the master pane must
        // never present the old volume's path as if it belonged to the volume
        // the user just picked. The query below repopulates them, and the
        // tablet's tab effect switches to Path once they land.
        crumbs = emptyList()
        val generation = openGeneration
        scope.launch {
            val rootId = try {
                withContext(CatalogDb.dispatcher) {
                    CatalogDb.rootPathId(h, volume.id)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                status = "Cannot open volume: ${e.message}"
                return@launch
            }
            if (generation == openGeneration && handle == h) {
                crumbs = listOf(Crumb.Volume(volume.id, rootId, volume.name))
            }
        }
    }

    /** Jumps from a folder search hit to that folder in the browse tree. */
    fun openSearchFolder(hit: CatalogDb.SearchHit) {
        val h = handle ?: return
        val generation = openGeneration
        scope.launch {
            val chain = try {
                withContext(CatalogDb.dispatcher) { CatalogDb.pathChain(h, hit.id) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                activity.runOnUiThread { status = "Cannot open folder: ${e.message}" }
                return@launch
            }
            if (generation != openGeneration || handle != h) return@launch
            if (chain.isEmpty()) {
                activity.runOnUiThread { status = "Folder no longer found." }
                return@launch
            }
            val volumeName = volumes.firstOrNull { it.id == chain.first().volumeId }?.name
                ?: hit.volumeName
            crumbs = chain.mapIndexed { index, node ->
                if (index == 0) {
                    Crumb.Volume(node.volumeId, node.id, volumeName)
                } else {
                    Crumb.Folder(node.volumeId, node.id, node.name)
                }
            }
            closeSearch()
        }
    }

    val pickCatalog = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            persistReadPermission(activity, uri)
            val resolved = localPathFor(activity, uri)
            if (resolved != null) {
                dbPath = resolved
                status = "Catalog selected: $resolved"
            } else {
                // Cloud/sync providers expose a stream only: ask before
                // copying it into app storage.
                requestStreamCopy(uri)
            }
        }
    }

    // One-shot auto-open for scripts; the composition may be recreated.
    var autoConsumed by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(autoPath, autoMode, autoSearch) {
        if (!autoPath.isNullOrBlank() && !autoConsumed) {
            autoConsumed = true
            dbPath = autoPath
            startOpen(autoPath, autoMode)
            if (!autoSearch.isNullOrBlank()) {
                searchText = autoSearch
                searchOpen = true
                searchRun = pendingSearchRun(autoSearch)
            }
        }
    }

    // Each ACTION_VIEW is a distinct event, even when the same URI is opened
    // twice. URI equality cannot identify a new file-manager intent.
    var viewConsumed by remember { mutableStateOf(-1L) }
    LaunchedEffect(viewEventId) {
        val uri = viewUri ?: return@LaunchedEffect
        if (viewEventId < 0L || viewConsumed == viewEventId) return@LaunchedEffect
        viewConsumed = viewEventId
        onViewConsumed(viewEventId)
        openIncoming(uri)
    }

    // Debug-only cataloging bridge probe (0.8-dev round): proves the RO→RW
    // flip, generator-backed inserts, commit, the RO restore and the
    // read-back on a private copy. Release builds ignore the extra.
    LaunchedEffect(autoProbe) {
        val source = autoProbe?.takeIf { it.isNotBlank() } ?: return@LaunchedEffect
        val debuggable =
            (activity.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        if (!debuggable) return@LaunchedEffect
        withContext(CatalogDb.dispatcher) { runScanProbe(activity, source) }
    }

    // Debug-only scan-engine exerciser (0.8-dev round): scans a folder into a
    // private copy of a catalog, then verifies the result read-only. Release
    // builds ignore the extras.
    LaunchedEffect(autoScanFolder) {
        val folder = autoScanFolder?.takeIf { it.isNotBlank() } ?: return@LaunchedEffect
        val catalog = autoScanCatalog?.takeIf { it.isNotBlank() } ?: return@LaunchedEffect
        val debuggable =
            (activity.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        if (!debuggable) return@LaunchedEffect
        val name = autoScanName?.takeIf { it.isNotBlank() } ?: File(folder).name
        withContext(CatalogDb.dispatcher) {
            CatalogScanner.debugCatalogVolumeIntoCopy(activity, catalog, folder, name)
        }
    }

    // Debug-only update-volume exerciser (0.8-dev round): scans a folder into
    // a private copy, mutates it, re-scans it and verifies the diff. Release
    // builds ignore the extras.
    LaunchedEffect(autoUpdateFolder) {
        val folder = autoUpdateFolder?.takeIf { it.isNotBlank() } ?: return@LaunchedEffect
        val catalog = autoScanCatalog?.takeIf { it.isNotBlank() } ?: return@LaunchedEffect
        val debuggable =
            (activity.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        if (!debuggable) return@LaunchedEffect
        val name = autoScanName?.takeIf { it.isNotBlank() } ?: File(folder).name
        withContext(CatalogDb.dispatcher) {
            CatalogScanner.debugUpdateVolumeIntoCopy(activity, catalog, folder, name)
        }
    }

    // Debug-only scan benchmark (0.8-dev round): FUSE scan, no-op update and
    // app-internal scan of the same tree, timed. Release builds ignore it.
    LaunchedEffect(autoBenchFolder) {
        val folder = autoBenchFolder?.takeIf { it.isNotBlank() } ?: return@LaunchedEffect
        val catalog = autoScanCatalog?.takeIf { it.isNotBlank() } ?: return@LaunchedEffect
        val debuggable =
            (activity.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        if (!debuggable) return@LaunchedEffect
        withContext(CatalogDb.dispatcher) {
            CatalogScanner.debugBenchmark(activity, catalog, folder)
        }
    }

    // Folder contents of the current screen, loaded off the UI thread. The
    // catalog cannot change while attached, so each folder is queried once.
    LaunchedEffect(handle, crumbs, showFolderSizes) {
        val h = handle
        val crumb = crumbs.lastOrNull()
        if (h == null || crumb == null) {
            // A listing cancelled mid-flight can leave entriesLoading set;
            // the empty-crumbs state must always leave the flag clear.
            entries = emptyList()
            entriesLoading = false
            return@LaunchedEffect
        }
        val cached = when (crumb) {
            is Crumb.Volume -> entriesCache[crumb.id to crumb.rootId]
            is Crumb.Folder -> entriesCache[crumb.volumeId to crumb.id]
            is Crumb.Virtual -> virtualEntriesCache[crumb.id]
        }
        if (cached != null) {
            entries = cached
            entriesLoading = false
            return@LaunchedEffect
        }
        entriesLoading = true
        entries = emptyList()
        val loaded = try {
            withContext(CatalogDb.dispatcher) {
                when (crumb) {
                    is Crumb.Volume -> CatalogDb.entries(
                        h, crumb.id, crumb.rootId, includeFolderSizes = showFolderSizes,
                    )
                    is Crumb.Folder -> CatalogDb.entries(
                        h, crumb.volumeId, crumb.id, includeFolderSizes = showFolderSizes,
                    )
                    is Crumb.Virtual -> CatalogDb.virtualEntries(h, crumb.id)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            activity.runOnUiThread { status = "Listing failed: ${e.message}" }
            null
        }
        entriesLoading = false
        if (loaded != null) {
            when (crumb) {
                is Crumb.Volume -> entriesCache[crumb.id to crumb.rootId] = loaded
                is Crumb.Folder -> entriesCache[crumb.volumeId to crumb.id] = loaded
                is Crumb.Virtual -> virtualEntriesCache[crumb.id] = loaded
            }
            entries = loaded
        }
    }

    // Virtual tree roots for the browse root's Virtual mode.
    LaunchedEffect(handle, virtualView) {
        val h = handle
        if (h == null || !virtualView) {
            virtualRoots = emptyList()
            return@LaunchedEffect
        }
        virtualRoots = try {
            withContext(CatalogDb.dispatcher) { CatalogDb.virtualFolders(h, null) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            activity.runOnUiThread { status = "Virtual folders failed: ${e.message}" }
            emptyList()
        }
    }

    // After a virtual-folder edit the catalog reopens; return to the virtual
    // location the edit started from.
    LaunchedEffect(handle) {
        val restore = pendingVirtualRestore
        if (handle != null && restore != null) {
            pendingVirtualRestore = null
            virtualView = restore.virtual
            crumbs = restore.crumbs
            restore.notice?.let { virtualNotice = it }
        }
    }

    // Search runs off the UI thread when a run is started (Search pressed or
    // a launch intent); [searchRun] is the trigger and the snapshot the
    // results belong to. Changing the chips or the text does not re-run it.
    LaunchedEffect(handle, searchRun) {
        val h = handle
        val run = searchRun
        if (h == null || run == null) {
            searchHits = emptyList()
            return@LaunchedEffect
        }
        searchLoading = true
        searchHits = emptyList()
        searchNext = null
        searchMoreLoading = false
        searchMillis = null
        val started = System.nanoTime()
        val page = try {
            withContext(CatalogDb.dispatcher) {
                CatalogDb.search(
                    h, run.term, SEARCH_LIMIT, run.mode, null,
                    run.volumeId, run.folderId, run.virtualFolderId,
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            activity.runOnUiThread { status = "Search failed: ${e.message}" }
            null
        }
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        searchLoading = false
        if (page != null) {
            searchHits = page.hits
            searchNext = page.next
            searchMillis = elapsedMs
        } else {
            // Drop the run so the empty state does not claim "no matches"
            // after a failure, and Search is enabled for another attempt.
            searchRun = null
        }
    }

    // Audio tags and the stored description are loaded only when an info
    // dialog is open. A missing row is normal for non-audio files and for
    // catalogs scanned without tags.
    val infoFileId = fileInfo?.id ?: searchHitInfo?.id
    LaunchedEffect(handle, infoFileId) {
        fileAudio = null
        fileDescription = null
        val h = handle
        if (h == null || infoFileId == null) return@LaunchedEffect
        fileAudio = try {
            withContext(CatalogDb.dispatcher) { CatalogDb.audioMetadata(h, infoFileId) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
        fileDescription = try {
            withContext(CatalogDb.dispatcher) { CatalogDb.fileDescription(h, infoFileId) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
    }

    // A running scan owns the screen: Back cancels it (rollback, read-only
    // flag restored) instead of leaving the level; the outcome screen
    // re-opens the catalog on Back.
    BackHandler(enabled = scanRunning || scanOutcome != null) {
        if (scanRunning) {
            scanCancelFlag.set(true)
            scanCancelling = true
        } else {
            reopenAfterScan()
        }
    }

    BackHandler(enabled = settingsOpen || crumbs.isNotEmpty() || searchOpen) {
        when {
            settingsOpen -> settingsOpen = false
            searchOpen -> closeSearch()
            crumbs.isNotEmpty() -> crumbs = crumbs.dropLast(1)
        }
    }

    MaterialTheme(
        colorScheme = if (darkTheme) darkColorScheme() else lightColorScheme(),
    ) {
        // Surface provides LocalContentColor (onBackground), so plain Text
        // picks a readable colour in both light and dark themes.
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.background,
        ) {
            BoxWithConstraints(Modifier.fillMaxSize()) {
                val tabletMode = maxWidth >= 600.dp
                val compactHeight = maxHeight < 480.dp
                val masterWidth = when {
                    compactHeight -> 280.dp
                    maxWidth < 720.dp -> 260.dp
                    else -> 320.dp
                }
                if (scanRunning) {
                    ScanProgressScreen(
                        volumeName = scanUpdateVolume?.name ?: scanVolumeName,
                        currentFolder = scanCurrentFolder,
                        folders = scanFolders,
                        files = scanFiles,
                        cancelling = scanCancelling,
                        onCancel = {
                            scanCancelFlag.set(true)
                            scanCancelling = true
                        },
                    )
                } else if (scanOutcome != null) {
                    ScanResultScreen(
                        outcome = scanOutcome.orEmpty(),
                        onReopen = { reopenAfterScan() },
                    )
                } else if (settingsOpen) {
                Column(
                    modifier = Modifier.fillMaxSize()
                        .windowInsetsPadding(WindowInsets.safeDrawing)
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = { settingsOpen = false }) { Text("← Back") }
                        Spacer(Modifier.weight(1f))
                        Text(
                            "Settings",
                            fontSize = 22.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.semantics { heading() },
                        )
                    }

                    Text("Appearance", fontWeight = FontWeight.SemiBold)
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text("Theme", fontWeight = FontWeight.SemiBold)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                listOf(
                                    "system" to "System",
                                    "light" to "Light",
                                    "dark" to "Dark",
                                ).forEach { (value, label) ->
                                    FilterChip(
                                        selected = themeMode == value,
                                        onClick = {
                                            themeMode = value
                                            settingsPrefs.edit { putString("theme", value) }
                                        },
                                        label = { Text(label) },
                                    )
                                }
                            }
                        }
                    }

                    Text("Display", fontWeight = FontWeight.SemiBold)
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier.padding(16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text("Show folder sizes", fontWeight = FontWeight.SemiBold)
                                Text(
                                    "Calculate recursive sizes while browsing. Turn this " +
                                            "off for very large folder trees.",
                                    fontSize = 12.sp,
                                )
                            }
                            Switch(
                                modifier = Modifier.semantics {
                                    contentDescription = "Show folder sizes"
                                },
                                checked = showFolderSizes,
                                onCheckedChange = { enabled ->
                                    showFolderSizes = enabled
                                    settingsPrefs.edit {
                                        putBoolean("folderSizes", enabled)
                                    }
                                    entriesCache.clear()
                                    entries = emptyList()
                                },
                            )
                        }
                    }

                    Text("Scanning", fontWeight = FontWeight.SemiBold)
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier.padding(16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    "Catalog audio metadata",
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Text(
                                    "While scanning, read tags and audio properties " +
                                            "(artist, album, title, bitrate, sample rate, " +
                                            "channels, length) for audio files, like the " +
                                            "desktop app. Adds a moment per audio file.",
                                    fontSize = 12.sp,
                                )
                            }
                            Switch(
                                modifier = Modifier.semantics {
                                    contentDescription = "Catalog audio metadata"
                                },
                                checked = scanAudioMetadata,
                                onCheckedChange = { enabled ->
                                    scanAudioMetadata = enabled
                                    settingsPrefs.edit {
                                        putBoolean("scanAudioMetadata", enabled)
                                    }
                                },
                            )
                        }
                    }
                }
            } else if (tabletMode && handle != null && !searchOpen) {
                TabletCatalogLayout(
                    catalogName = catalogName,
                    catalogPath = catalogPathLine,
                    status = status,
                    hasStorageAccess = hasAllFiles,
                    volumes = volumes,
                    session = handle,
                    crumbs = crumbs,
                    entries = entries,
                    entriesLoading = entriesLoading,
                    virtualView = virtualView,
                    virtualRoots = virtualRoots,
                    masterWidth = masterWidth,
                    compactHeight = compactHeight,
                    onSearch = { searchOpen = true },
                    onClose = {
                        closeOpen()
                        status = "Catalog closed."
                    },
                    onSettings = { settingsOpen = true },
                    onCatalogFolder = { openScanDialogForNew() },
                    onVolume = { openVolume(it) },
                    onVolumeUpdate = { openScanDialogForUpdate(it) },
                    onVolumeAddToVirtual = { addVolumeToVirtual(it) },
                    onVolumeDescription = {
                        descriptionEdit = DescriptionEdit(
                            DescriptionKind.VOLUME, it.id, it.name,
                            it.description.orEmpty(),
                        )
                    },
                    onPath = { index -> crumbs = crumbs.take(index + 1) },
                    onUp = { crumbs = crumbs.dropLast(1) },
                    onEntry = { entry -> openEntry(entry) },
                    onFolderLongPress = if (crumbs.lastOrNull() is Crumb.Volume ||
                        crumbs.lastOrNull() is Crumb.Folder
                    ) {
                        { entry ->
                            if (entry.isFolder) {
                                addTarget = AddTarget(AddKind.FOLDER, entry.id, label = entry.name)
                            }
                        }
                    } else {
                        null
                    },
                    onVirtualView = { setVirtualView(it) },
                    onVirtualFolder = { crumbs = listOf(Crumb.Virtual(it.id, it.name)) },
                    onVirtualNewRoot = { openVirtualCreate(null) },
                    onVirtualNewSubfolder = {
                        openVirtualCreate(crumbs.lastOrNull() as? Crumb.Virtual)
                    },
                    onVirtualRename = { openVirtualRename() },
                    onVirtualDelete = { requestVirtualDelete() },
                )
            } else if (handle == null || searchOpen || crumbs.isEmpty()) {
                if (handle == null) {
                    Column(
                        modifier = Modifier.fillMaxSize()
                            .windowInsetsPadding(WindowInsets.safeDrawing)
                            .padding(16.dp)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "VVVdroid " + try {
                                    activity.packageManager
                                        .getPackageInfo(activity.packageName, 0).versionName
                                } catch (_: Exception) { "" },
                                modifier = Modifier.weight(1f),
                                fontSize = 24.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            IconButton(
                                onClick = { settingsOpen = true },
                                modifier = Modifier.semantics {
                                    contentDescription = "Settings"
                                },
                            ) {
                                Text("⚙", fontSize = 22.sp)
                            }
                        }

                        if (!hasAllFiles) {
                            Button(onClick = { explainStorageAccess = true }) {
                                Text("Grant storage access")
                            }
                            Text(
                                "Pick… works without this permission through the system " +
                                        "file picker. \"All files access\" is only needed to " +
                                        "type full paths or let file managers open catalogs " +
                                        "in place. Read-only catalogs are never modified; " +
                                        "read-write catalogs use a private copy by default."
                            )
                        }

                        OutlinedTextField(
                            value = dbPath,
                            onValueChange = { dbPath = it },
                            label = { Text("Catalog file (.vvv)") },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        if (!hasAllFiles) {
                            Text(
                                "Manual paths need storage access. Use Pick… instead.",
                                color = MaterialTheme.colorScheme.error,
                                fontSize = 12.sp,
                            )
                        }

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                enabled = !copying && !opening,
                                onClick = { pickCatalog.launch(arrayOf("*/*")) },
                            ) { Text("Pick…") }

                            Button(
                                enabled = hasAllFiles && dbPath.isNotBlank() &&
                                        !copying && !opening,
                                onClick = { startOpen(dbPath.trim(), MainActivity.MODE_AUTO) },
                            ) { Text("Open") }
                        }

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TextButton(
                                enabled = !copying && !opening,
                                onClick = { createDialogOpen = true },
                            ) { Text("New catalog…") }
                            TextButton(
                                enabled = !copying && !opening,
                                onClick = { openServerDialog() },
                            ) { Text("Server catalog…") }
                        }

                        if (opening) {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        } else if (copying) {
                            if (copyPercent < 0) {
                                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                            } else {
                                LinearProgressIndicator(
                                    progress = { copyPercent / 100f },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }

                        Text(
                            "Tip: any .vvv file can also be opened from a file " +
                                    "manager (\"Open with\").",
                            fontSize = 12.sp,
                        )

                        Text(
                            status,
                            modifier = Modifier.semantics {
                                liveRegion = LiveRegionMode.Polite
                            },
                        )

                        // History is deliberately last: adding entries must
                        // never move the path field or picker controls.
                        if (recent.isNotEmpty()) {
                            Text(
                                "Recent catalogs",
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.semantics { heading() },
                            )
                            recent.forEach { item ->
                                Card(
                                    modifier = Modifier.fillMaxWidth().clickable {
                                        openRecent(item)
                                    },
                                ) {
                                    Column(Modifier.padding(12.dp)) {
                                        Text(item.name, fontWeight = FontWeight.SemiBold)
                                        Text(
                                            item.location,
                                            fontSize = 12.sp,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                            TextButton(onClick = {
                                recent = emptyList()
                                saveRecent(recentPrefs, emptyList())
                            }) { Text("Clear history") }
                        }
                    }
                } else if (searchOpen) {
                    Column(
                        modifier = Modifier.fillMaxSize()
                            .windowInsetsPadding(WindowInsets.safeDrawing)
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        // What pressing Search would run now. The chips and
                        // the text only change this; the results below stay
                        // until Search is pressed.
                        val pendingRun = pendingSearchRun()
                        val searchDirty = searchRun != pendingRun
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            TextButton(onClick = { closeSearch() }) { Text("← Back") }
                            Spacer(Modifier.weight(1f))
                            if (!searchLoading && searchRun != null) {
                                Text(
                                    buildString {
                                        append("${searchHits.size} matches")
                                        searchMillis?.let { append(" (${formatSearchTime(it)})") }
                                    },
                                    fontSize = 12.sp,
                                )
                            }
                        }

                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OutlinedTextField(
                                value = searchText,
                                onValueChange = { searchText = it },
                                label = {
                                    Text(
                                        when (searchMode) {
                                            CatalogDb.SearchMode.CONTAINS -> "Name contains"
                                            CatalogDb.SearchMode.STARTS_WITH -> "Name starts with"
                                            CatalogDb.SearchMode.EXACT -> "Name is"
                                        }
                                    )
                                },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                                keyboardActions = KeyboardActions(onSearch = { runSearch() }),
                                modifier = Modifier.weight(1f),
                            )
                            Button(
                                enabled = searchText.isNotBlank() && !searchLoading &&
                                        !searchMoreLoading && searchDirty,
                                onClick = { runSearch() },
                            ) { Text("Search") }
                        }

                        // Match modes, like the desktop's filename radio box;
                        // changing one only marks the search as pending.
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            CatalogDb.SearchMode.entries.forEach { mode ->
                                FilterChip(
                                    selected = searchMode == mode,
                                    onClick = { searchMode = mode },
                                    label = {
                                        Text(
                                            when (mode) {
                                                CatalogDb.SearchMode.CONTAINS -> "Contains"
                                                CatalogDb.SearchMode.STARTS_WITH -> "Starts with"
                                                CatalogDb.SearchMode.EXACT -> "Exact"
                                            }
                                        )
                                    },
                                )
                            }
                        }

                        // Scope, from the browse position: all volumes, the
                        // open volume, or the open folder's subtree.
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            FilterChip(
                                selected = effectiveScope == SearchScope.ALL,
                                onClick = { searchScope = SearchScope.ALL },
                                label = { Text("All volumes") },
                            )
                            scopeVolume?.let { vol ->
                                FilterChip(
                                    selected = effectiveScope == SearchScope.VOLUME,
                                    onClick = { searchScope = SearchScope.VOLUME },
                                    label = { Text("Volume: ${vol.title}") },
                                )
                            }
                            scopeFolder?.let { fol ->
                                FilterChip(
                                    selected = effectiveScope == SearchScope.FOLDER,
                                    onClick = { searchScope = SearchScope.FOLDER },
                                    label = { Text("Folder: ${fol.title}") },
                                )
                            }
                            scopeVirtual?.let { vir ->
                                FilterChip(
                                    selected = effectiveScope == SearchScope.VIRTUAL,
                                    onClick = { searchScope = SearchScope.VIRTUAL },
                                    label = { Text("Virtual folder: ${vir.title}") },
                                )
                            }
                        }

                        if (searchDirty && searchRun != null && !searchLoading) {
                            Text(
                                "Search settings changed - press Search to update the results.",
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }

                        StorageAccessWarning(hasAllFiles, catalogOpen = true)

                        val run = searchRun
                        val term = run?.term
                        // Same wording as the field label, so the empty state
                        // names the mode and scope that actually ran.
                        val modeWord = when (run?.mode) {
                            CatalogDb.SearchMode.STARTS_WITH -> "starts with"
                            CatalogDb.SearchMode.EXACT -> "is exactly"
                            else -> "contains"
                        }
                        fun scopeWord(
                            scope: SearchScope,
                            volumeId: Long?,
                            folderId: Long?,
                            virtualFolderId: Long?,
                        ): String =
                            when {
                                scope == SearchScope.FOLDER && folderId != null ->
                                    scopeFolder?.takeIf { it.id == folderId }
                                        ?.let { "folder ${it.title}" } ?: "the selected folder"
                                scope == SearchScope.VIRTUAL && virtualFolderId != null ->
                                    scopeVirtual?.takeIf { it.id == virtualFolderId }
                                        ?.let { "virtual folder ${it.title}" }
                                        ?: "the selected virtual folder"
                                scope == SearchScope.VOLUME && volumeId != null ->
                                    scopeVolume?.takeIf { it.id == volumeId }
                                        ?.let { "volume ${it.title}" } ?: "the selected volume"
                                else -> "any volume"
                            }
                        when {
                            term == null -> Text(
                                "Searches file and folder names in " +
                                        scopeWord(
                                            pendingRun.scope,
                                            pendingRun.volumeId,
                                            pendingRun.folderId,
                                            pendingRun.virtualFolderId,
                                        ) + ".",
                                fontSize = 13.sp,
                            )
                            searchLoading -> LinearProgressIndicator(
                                modifier = Modifier.fillMaxWidth(),
                            )
                            searchHits.isEmpty() -> Text(
                                "No file or folder name $modeWord \"$term\" in " +
                                        scopeWord(
                                            run.scope, run.volumeId, run.folderId,
                                            run.virtualFolderId,
                                        ) + ".",
                            )
                            else -> {
                                // Paging control stays above the list: a
                                // footer after hundreds of rows would only
                                // be reachable by scrolling to the end.
                                if (searchNext != null || searchMoreLoading) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(
                                            "Showing ${searchHits.size} matches.",
                                            fontSize = 12.sp,
                                            modifier = Modifier.weight(1f),
                                        )
                                        Button(
                                            enabled = !searchMoreLoading,
                                            onClick = { loadMoreSearch() },
                                        ) {
                                            Text(
                                                if (searchMoreLoading) "Loading…"
                                                else "Load more"
                                            )
                                        }
                                    }
                                }
                                LazyColumn(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    itemsIndexed(
                                        searchHits,
                                        key = { _, hit -> "${hit.isFolder}:${hit.id}" },
                                    ) { index, hit ->
                                        // The stream is grouped by folder, so a
                                        // header when the group changes replaces
                                        // the path repeated on every card.
                                        val previous = searchHits.getOrNull(index - 1)
                                        if (previous == null ||
                                            previous.locationId != hit.locationId
                                        ) {
                                            Text(
                                                buildString {
                                                    append(
                                                        hit.volumeName.ifBlank { "volume" }
                                                    )
                                                    if (hit.folderPath.isNotBlank()) {
                                                        append(" / " + hit.folderPath)
                                                    }
                                                },
                                                fontSize = 12.sp,
                                                fontWeight = FontWeight.SemiBold,
                                                color = MaterialTheme.colorScheme.primary,
                                                modifier = Modifier.padding(
                                                    start = 4.dp,
                                                    top = 6.dp,
                                                    bottom = 2.dp,
                                                ),
                                            )
                                        }
                                        Card(
                                            modifier = Modifier.fillMaxWidth()
                                                .combinedClickable(
                                                    onClick = {
                                                        if (hit.isFolder) openSearchFolder(hit)
                                                        else searchHitInfo = hit
                                                    },
                                                    onLongClickLabel = if (hit.isFolder) {
                                                        "Add to virtual folder"
                                                    } else {
                                                        null
                                                    },
                                                    onLongClick = if (hit.isFolder) {
                                                        {
                                                            addTarget = AddTarget(
                                                                AddKind.FOLDER, hit.id,
                                                                label = hit.name,
                                                            )
                                                        }
                                                    } else {
                                                        null
                                                    },
                                                ),
                                        ) {
                                            Column(Modifier.padding(12.dp)) {
                                                Text(
                                                    (if (hit.isFolder) "📁  " else "📄  ") + hit.name,
                                                    fontWeight = FontWeight.SemiBold,
                                                )
                                                val meta = buildString {
                                                    if (hit.isFolder) append("folder")
                                                    hit.size?.let {
                                                        if (isNotEmpty()) append(" · ")
                                                        append(formatSize(it))
                                                    }
                                                    hit.date?.takeIf { it.isNotBlank() }?.let {
                                                        if (isNotEmpty()) append(" · ")
                                                        append(it)
                                                    }
                                                }
                                                if (meta.isNotEmpty()) {
                                                    Text(meta, fontSize = 12.sp)
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                } else {
                    Column(
                        modifier = Modifier.fillMaxSize()
                            .windowInsetsPadding(WindowInsets.safeDrawing)
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    "Volumes",
                                    fontSize = 22.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.semantics { heading() },
                                )
                                Text(
                                    catalogName.ifBlank { File(dbPath).name },
                                    fontSize = 12.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            TextButton(onClick = { searchOpen = true }) { Text("Search") }
                            TextButton(onClick = {
                                closeOpen()
                                status = "Catalog closed."
                            }) { Text("Close") }
                            Box {
                                TextButton(
                                    onClick = { volumeMenuOpen = true },
                                    modifier = Modifier.semantics {
                                        contentDescription = "More options"
                                    },
                                ) { Text("⋮") }
                                DropdownMenu(
                                    expanded = volumeMenuOpen,
                                    onDismissRequest = { volumeMenuOpen = false },
                                ) {
                                    DropdownMenuItem(
                                        text = { Text("Catalog folder…") },
                                        onClick = {
                                            volumeMenuOpen = false
                                            openScanDialogForNew()
                                        },
                                    )
                                    DropdownMenuItem(
                                        text = { Text("Catalog status") },
                                        onClick = {
                                            volumeMenuOpen = false
                                            phoneStatusOpen = true
                                        },
                                    )
                                    DropdownMenuItem(
                                        text = { Text("Settings") },
                                        onClick = {
                                            volumeMenuOpen = false
                                            settingsOpen = true
                                        },
                                    )
                                }
                            }
                        }

                        Text(
                            status,
                            fontSize = 12.sp,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.semantics {
                                liveRegion = LiveRegionMode.Polite
                            },
                        )
                        StorageAccessWarning(hasAllFiles, catalogOpen = true)

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            FilterChip(
                                selected = !virtualView,
                                onClick = { setVirtualView(false) },
                                label = { Text("Volumes") },
                            )
                            FilterChip(
                                selected = virtualView,
                                onClick = { setVirtualView(true) },
                                label = { Text("Virtual folders") },
                            )
                            if (virtualView) {
                                Spacer(Modifier.weight(1f))
                                TextButton(onClick = { openVirtualCreate(null) }) {
                                    Text("New folder…")
                                }
                            }
                        }

                        if (virtualView) {
                            if (virtualRoots.isEmpty()) {
                                Text("No virtual folders in this catalog.")
                            }
                            LazyColumn(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                items(virtualRoots, key = { "virtual-${it.id}" }) { folder ->
                                    Card(
                                        modifier = Modifier.fillMaxWidth().clickable {
                                            crumbs = listOf(Crumb.Virtual(folder.id, folder.name))
                                        },
                                    ) {
                                        Column(Modifier.padding(12.dp)) {
                                            Text(
                                                "🗂  " + folder.name,
                                                fontWeight = FontWeight.Bold,
                                            )
                                        }
                                    }
                                }
                            }
                        } else {
                            if (volumes.isEmpty()) {
                                Text("This catalog has no volumes.")
                            }

                            LazyColumn(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                items(volumes) { v ->
                                    Card(
                                        modifier = Modifier.fillMaxWidth().combinedClickable(
                                            onClick = { openVolume(v) },
                                            onLongClickLabel = "Volume details",
                                            onLongClick = { phoneVolumeInfo = v },
                                        ),
                                    ) {
                                        Column(Modifier.padding(12.dp)) {
                                            Text(v.name, fontWeight = FontWeight.Bold)
                                            v.physicalPath?.let { Text(it, fontSize = 13.sp) }
                                            VolumeDateRows(v, fontSize = 12.sp)
                                            val spaceMeta = volumeSpaceLine(v)
                                            if (spaceMeta.isNotEmpty()) {
                                                Text(spaceMeta, fontSize = 12.sp)
                                            }
                                            v.description?.takeIf { it.isNotBlank() }?.let {
                                                Text(it, fontSize = 12.sp)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            } else {
                Column(
                    modifier = Modifier.fillMaxSize()
                        .windowInsetsPadding(WindowInsets.safeDrawing)
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = { crumbs = crumbs.dropLast(1) }) { Text("← Up") }
                        Spacer(Modifier.weight(1f))
                        Text(
                            "${entries.count { it.isFolder }} folders · " +
                                    "${entries.count { !it.isFolder }} files",
                            fontSize = 12.sp,
                        )
                        // Also reachable here so the search scope has the
                        // volume/folder context on phones too.
                        TextButton(onClick = { searchOpen = true }) { Text("Search") }
                        if (crumbs.lastOrNull() is Crumb.Virtual) {
                            VirtualFolderMenu(
                                onNewSubfolder = {
                                    openVirtualCreate(crumbs.lastOrNull() as? Crumb.Virtual)
                                },
                                onRename = { openVirtualRename() },
                                onDelete = { requestVirtualDelete() },
                            )
                        }
                    }

                    Text(
                        crumbs.last().title,
                        fontSize = 22.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.semantics { heading() },
                    )
                    if (crumbs.size > 1) {
                        Text(
                            crumbs.dropLast(1).joinToString(" / ") { it.title },
                            fontSize = 12.sp,
                        )
                    }

                    StorageAccessWarning(hasAllFiles, catalogOpen = true)

                    if (entriesLoading) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    } else if (entries.isEmpty()) {
                        Text("This folder is empty.")
                    }

                    LazyColumn(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        items(entries) { e ->
                            val physical = crumbs.lastOrNull() is Crumb.Volume ||
                                    crumbs.lastOrNull() is Crumb.Folder
                            Card(
                                modifier = Modifier.fillMaxWidth().combinedClickable(
                                    onClick = { openEntry(e) },
                                    onLongClickLabel = if (e.isFolder && physical) {
                                        "Add to virtual folder"
                                    } else {
                                        null
                                    },
                                    onLongClick = if (e.isFolder && physical) {
                                        {
                                            addTarget = AddTarget(
                                                AddKind.FOLDER, e.id, label = e.name,
                                            )
                                        }
                                    } else {
                                        null
                                    },
                                )
                            ) {
                                Column(Modifier.padding(12.dp)) {
                                    Text(
                                        (if (e.isFolder) "📁  " else "📄  ") + e.name,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    val meta = buildString {
                                        if (e.isFolder) {
                                            append("folder")
                                            e.size?.let {
                                                append(" · ")
                                                append(formatSize(it))
                                            }
                                        } else {
                                            e.size?.let { append(formatSize(it)) }
                                            e.date?.takeIf { it.isNotBlank() }?.let {
                                                if (isNotEmpty()) append(" · ")
                                                append(it)
                                            }
                                        }
                                    }
                                    if (meta.isNotEmpty()) Text(meta, fontSize = 12.sp)
                                }
                            }
                        }
                    }

                    TextButton(onClick = {
                        closeOpen()
                        status = "Catalog closed."
                    }) { Text("Close catalog") }
                }
            }

            if (explainStorageAccess) {
                AlertDialog(
                    onDismissRequest = { explainStorageAccess = false },
                    title = { Text("Allow storage access?") },
                    text = {
                        Text(
                            "VVVdroid normally opens catalogs directly where they are " +
                                    "stored. On Android 11 and newer this opens the " +
                                    "\"All files access\" setting; on older versions it " +
                                    "requests read permission.\n\n" +
                                    "Read-only catalogs are never modified. You can also " +
                                    "skip this and use Pick… through the system file " +
                                    "picker; stream-only selections are copied temporarily."
                        )
                    },
                    confirmButton = {
                        Button(onClick = {
                            explainStorageAccess = false
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                                if (!requestStorageAccess(activity)) {
                                    status = "Could not open Settings. Grant access manually: " +
                                            "Settings → search \"All files access\"."
                                }
                            } else {
                                requestReadPermission.launch(
                                    Manifest.permission.READ_EXTERNAL_STORAGE
                                )
                            }
                        }) { Text("Continue") }
                    },
                    dismissButton = {
                        TextButton(onClick = { explainStorageAccess = false }) {
                            Text("Not now")
                        }
                    },
                )
            }

            val promptPath = rwPromptPath
            if (promptPath != null) {
                val size = File(promptPath).length()
                AlertDialog(
                    onDismissRequest = {
                        rwPromptPath = null
                        status = "Open cancelled."
                    },
                    title = { Text("Catalog is read-write") },
                    text = {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                "This catalog does not carry the read-only flag. Opening it " +
                                        "in place lets Firebird update the header and " +
                                        "transaction bookkeeping, which changes the file and " +
                                        "triggers a full re-sync.\n\n" +
                                        "A private copy stays in app storage and leaves the " +
                                        "original untouched (${formatSize(size)} to copy). It " +
                                        "is deleted when you close the catalog."
                            )
                            Text(
                                "If an interrupted scan or a crash left it read-write, " +
                                        "the flag can be restored instead:",
                                fontSize = 12.sp,
                            )
                            TextButton(onClick = {
                                rwPromptPath = null
                                restoreReadOnlyFlag(promptPath)
                            }) { Text("Restore the read-only flag") }
                        }
                    },
                    confirmButton = {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TextButton(onClick = {
                                rwPromptPath = null
                                openInPlace(promptPath, privateCopy = false)
                            }) { Text("Open in place anyway") }
                            Button(onClick = {
                                rwPromptPath = null
                                beginCopy(promptPath)
                            }) { Text("Copy & open") }
                        }
                    },
                    dismissButton = {
                        TextButton(onClick = {
                            rwPromptPath = null
                            status = "Open cancelled."
                        }) { Text("Cancel") }
                    },
                )
            }

            val fallbackPath = copyPromptPath
            if (fallbackPath != null) {
                val size = File(fallbackPath).length()
                AlertDialog(
                    onDismissRequest = {
                        copyPromptPath = null
                        copyPromptError = ""
                    },
                    title = { Text("Open a private copy?") },
                    text = {
                        Text(
                            "Opening the catalog in place failed:\n" +
                                    copyPromptError + "\n\n" +
                                    "A private copy in app storage may work. It needs " +
                                    "${formatSize(size)} of space and is deleted when you " +
                                    "close the catalog; the original stays untouched."
                        )
                    },
                    confirmButton = {
                        Button(onClick = {
                            copyPromptPath = null
                            copyPromptError = ""
                            beginCopy(fallbackPath)
                        }) { Text("Copy & open") }
                    },
                    dismissButton = {
                        TextButton(onClick = {
                            copyPromptPath = null
                            copyPromptError = ""
                        }) { Text("Cancel") }
                    },
                )
            }

            streamPrompt?.let { src ->
                val dest = File(File(activity.filesDir, "catalogs"), "private-copy.vvv")
                val free = dest.parentFile?.usableSpace
                AlertDialog(
                    onDismissRequest = {
                        streamPrompt = null
                        status = "Open cancelled."
                    },
                    title = { Text("Copy this catalog?") },
                    text = {
                        Column(
                            modifier = Modifier
                                .heightIn(max = 420.dp)
                                .verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                "This app hands the file over as a stream, not as a " +
                                        "file path. Firebird can only open real files, so " +
                                        "VVVdroid has to copy it into app storage first."
                            )
                            Text(src.name, fontWeight = FontWeight.SemiBold)
                            Text(
                                src.size?.let { "Size: ${formatSize(it)}" }
                                    ?: "Size: unknown"
                            )
                            if (free != null) {
                                Text("Free space in app storage: ${formatSize(free)}")
                            }
                            Text(
                                "The copy is deleted when you close the catalog; the " +
                                        "original stays untouched.",
                                fontSize = 12.sp,
                            )
                        }
                    },
                    confirmButton = {
                        Button(onClick = {
                            streamPrompt = null
                            beginStreamCopy(src.uri)
                        }) { Text("Copy & open") }
                    },
                    dismissButton = {
                        TextButton(onClick = {
                            streamPrompt = null
                            status = "Open cancelled."
                        }) { Text("Cancel") }
                    },
                )
            }

            searchHitInfo?.let { f ->
                AlertDialog(
                    onDismissRequest = { searchHitInfo = null },
                    title = { Text(f.name) },
                    text = {
                        Column(
                            modifier = Modifier
                                .heightIn(max = 420.dp)
                                .verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            f.size?.let { Text("Size: ${formatSize(it)}") }
                            f.date?.takeIf { it.isNotBlank() }?.let { Text("Modified: $it") }
                            f.ext?.let { Text("Extension: $it") }
                            Text(
                                "Path: " + listOf(f.volumeName, f.folderPath)
                                    .filter { it.isNotBlank() }
                                    .joinToString(" / ") + " / " + f.name,
                                fontSize = 12.sp,
                            )
                            fileDescription?.takeIf { it.isNotBlank() }?.let {
                                Text("Description: $it", fontSize = 12.sp)
                            }
                            AudioMetadataRows(fileAudio)
                            if (handle != null) {
                                TextButton(onClick = {
                                    descriptionEdit = DescriptionEdit(
                                        DescriptionKind.FILE, f.id, f.name,
                                        fileDescription.orEmpty(),
                                    )
                                    searchHitInfo = null
                                }) { Text("Edit description…") }
                                TextButton(onClick = {
                                    addTarget = AddTarget(AddKind.FILE, f.id, label = f.name)
                                    searchHitInfo = null
                                }) { Text("Add to virtual folder…") }
                            }
                        }
                    },
                    confirmButton = {
                        TextButton(onClick = { searchHitInfo = null }) { Text("Close") }
                    },
                )
            }

            fileInfo?.let { f ->
                AlertDialog(
                    onDismissRequest = { fileInfo = null },
                    title = { Text(f.name) },
                    text = {
                        Column(
                            modifier = Modifier
                                .heightIn(max = 420.dp)
                                .verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            f.size?.let { Text("Size: ${formatSize(it)}") }
                            f.date?.takeIf { it.isNotBlank() }?.let { Text("Modified: $it") }
                            f.ext?.let { Text("Extension: $it") }
                            Text(
                                "Path: " + crumbs.joinToString(" / ") { it.title } +
                                        " / " + f.name,
                                fontSize = 12.sp,
                            )
                            fileDescription?.takeIf { it.isNotBlank() }?.let {
                                Text("Description: $it", fontSize = 12.sp)
                            }
                            AudioMetadataRows(fileAudio)
                            if (handle != null) {
                                TextButton(onClick = {
                                    descriptionEdit = DescriptionEdit(
                                        DescriptionKind.FILE, f.id, f.name,
                                        fileDescription.orEmpty(),
                                    )
                                    fileInfo = null
                                }) { Text("Edit description…") }
                                TextButton(onClick = {
                                    addTarget = AddTarget(AddKind.FILE, f.id, label = f.name)
                                    fileInfo = null
                                }) { Text("Add to virtual folder…") }
                            }
                            if (f.virtualFileId != null &&
                                crumbs.lastOrNull() is Crumb.Virtual
                            ) {
                                TextButton(onClick = {
                                    removeEntry = f
                                    fileInfo = null
                                }) { Text("Remove from this folder") }
                            }
                        }
                    },
                    confirmButton = {
                        TextButton(onClick = { fileInfo = null }) { Text("Close") }
                    },
                )
            }

            virtualEdit?.let { edit ->
                VirtualFolderEditDialog(
                    edit = edit,
                    text = virtualEditText,
                    error = virtualEditError,
                    onTextChange = {
                        virtualEditText = it
                        virtualEditError = null
                    },
                    onConfirm = { confirmVirtualEdit() },
                    onDismiss = { virtualEdit = null },
                )
            }

            virtualDelete?.let { target ->
                AlertDialog(
                    onDismissRequest = { virtualDelete = null },
                    title = { Text("Delete virtual folder?") },
                    text = {
                        Text(
                            "\"${target.name}\" and everything inside it will be " +
                                    "removed from the virtual view. Cataloged files " +
                                    "and folders are not deleted."
                        )
                    },
                    confirmButton = {
                        Button(onClick = { confirmVirtualDelete() }) { Text("Delete") }
                    },
                    dismissButton = {
                        TextButton(onClick = { virtualDelete = null }) { Text("Cancel") }
                    },
                )
            }

            virtualNotice?.let { notice ->
                AlertDialog(
                    onDismissRequest = { virtualNotice = null },
                    title = { Text("Catalog") },
                    text = { Text(notice) },
                    confirmButton = {
                        TextButton(onClick = { virtualNotice = null }) { Text("Close") }
                    },
                )
            }

            addTarget?.let { target ->
                handle?.let { h ->
                    VirtualFolderPickerDialog(
                        session = h,
                        itemLabel = target.label,
                        onPick = { addToVirtualFolder(target, it) },
                        onDismiss = { addTarget = null },
                    )
                }
            }

            removeEntry?.let { entry ->
                AlertDialog(
                    onDismissRequest = { removeEntry = null },
                    title = { Text("Remove from virtual folder?") },
                    text = {
                        Text(
                            "\"${entry.name}\" is removed from this virtual folder. " +
                                    "The cataloged file stays."
                        )
                    },
                    confirmButton = {
                        Button(onClick = { removeVirtualEntry(entry) }) { Text("Remove") }
                    },
                    dismissButton = {
                        TextButton(onClick = { removeEntry = null }) { Text("Cancel") }
                    },
                )
            }

            descriptionEdit?.let { edit ->
                DescriptionEditDialog(
                    edit = edit,
                    onSave = { saveDescription(edit, it) },
                    onDismiss = { descriptionEdit = null },
                )
            }

            // phone volume card long-press details, with the re-scan entry
            phoneVolumeInfo?.let { v ->
                VolumeDetailsDialog(
                    volume = v,
                    session = handle,
                    onDismiss = { phoneVolumeInfo = null },
                    onUpdateVolume = {
                        phoneVolumeInfo = null
                        openScanDialogForUpdate(v)
                    },
                    onAddToVirtual = {
                        phoneVolumeInfo = null
                        addVolumeToVirtual(v)
                    },
                    onEditDescription = {
                        phoneVolumeInfo = null
                        descriptionEdit = DescriptionEdit(
                            DescriptionKind.VOLUME, v.id, v.name,
                            v.description.orEmpty(),
                        )
                    },
                )
            }

            // cataloging setup: new volume or re-scan, with the in-app
            // folder chooser on top
            if (scanDialogOpen) {
                ScanSetupDialog(
                    updateVolume = scanUpdateVolume,
                    folderPath = scanFolderPath,
                    volumeName = scanVolumeName,
                    folderError = scanFolderError,
                    serverMode = serverConnection != null,
                    onFolderPathChange = {
                        scanFolderPath = it
                        scanFolderError = null
                    },
                    onVolumeNameChange = { scanVolumeName = it },
                    onBrowse = { scanBrowseOpen = true },
                    onScan = { startScan() },
                    onDismiss = { scanDialogOpen = false },
                )
            }
            if (phoneStatusOpen) {
                CatalogStatusDialog(
                    catalogPath = catalogPathLine,
                    status = status,
                    onDismiss = { phoneStatusOpen = false },
                )
            }

            if (scanBrowseOpen) {
                FolderPickerDialog(
                    startPath = scanFolderPath,
                    onPick = { path ->
                        scanFolderPath = path
                        scanFolderError = null
                        scanBrowseOpen = false
                    },
                    onDismiss = { scanBrowseOpen = false },
                )
            }

            // new-catalog setup, with its own folder-chooser instance
            if (createDialogOpen) {
                CatalogCreateDialog(
                    catalogName = createCatalogName,
                    folderPath = createFolderPath,
                    folderError = createFolderError,
                    onCatalogNameChange = { createCatalogName = it },
                    onFolderPathChange = {
                        createFolderPath = it
                        createFolderError = null
                    },
                    onBrowse = { createBrowseOpen = true },
                    onCreate = { createCatalog() },
                    onDismiss = { createDialogOpen = false },
                )
            }
            if (createBrowseOpen) {
                FolderPickerDialog(
                    startPath = createFolderPath,
                    onPick = { path ->
                        createFolderPath = path
                        createFolderError = null
                        createBrowseOpen = false
                    },
                    onDismiss = { createBrowseOpen = false },
                )
            }

            if (serverDialogOpen) {
                ServerCatalogDialog(
                    host = serverHost,
                    port = serverPort,
                    database = serverDatabase,
                    user = serverUser,
                    password = serverPassword,
                    savePassword = serverSavePassword,
                    error = serverError,
                    testing = serverTesting,
                    testMessage = serverTestMessage,
                    onHostChange = { serverHost = it; serverFieldChanged() },
                    onPortChange = { serverPort = it; serverFieldChanged() },
                    onDatabaseChange = { serverDatabase = it; serverFieldChanged() },
                    onUserChange = { serverUser = it; serverFieldChanged() },
                    onPasswordChange = { serverPassword = it; serverFieldChanged() },
                    onSavePasswordChange = { serverSavePassword = it },
                    onTest = { testServerConnection() },
                    onOpen = { openServerFromDialog() },
                    onDismiss = { serverDialogOpen = false },
                )
            }
            }
        }
    }
}

/** Connection dialog for a remote catalog: Firebird server, database,
 *  credentials and the last connection prefilled. */
@Composable
private fun ServerCatalogDialog(
    host: String,
    port: String,
    database: String,
    user: String,
    password: String,
    savePassword: Boolean,
    error: String?,
    testing: Boolean,
    testMessage: String?,
    onHostChange: (String) -> Unit,
    onPortChange: (String) -> Unit,
    onDatabaseChange: (String) -> Unit,
    onUserChange: (String) -> Unit,
    onPasswordChange: (String) -> Unit,
    onSavePasswordChange: (Boolean) -> Unit,
    onTest: () -> Unit,
    onOpen: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Server catalog") },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 480.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = host,
                    onValueChange = onHostChange,
                    label = { Text("Server") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = port,
                    onValueChange = onPortChange,
                    label = { Text("Port (default 3050)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = database,
                    onValueChange = onDatabaseChange,
                    label = { Text("Database (alias or server path)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = user,
                    onValueChange = onUserChange,
                    label = { Text("User") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = password,
                    onValueChange = onPasswordChange,
                    label = { Text("Password") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = savePassword, onCheckedChange = onSavePasswordChange)
                    Text("Remember password", fontSize = 13.sp)
                }
                Text(
                    "The connection is not encrypted unless you tunnel it (VPN/SSH). " +
                            "For TLS, connect through a VPN or an SSH port forward.",
                    fontSize = 12.sp,
                )
                error?.let {
                    Text(it, color = MaterialTheme.colorScheme.error, fontSize = 12.sp)
                }
                if (testing) {
                    Text("Testing connection…", fontSize = 12.sp)
                } else {
                    testMessage?.let { Text(it, fontSize = 12.sp) }
                }
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(
                    enabled = host.isNotBlank() && database.isNotBlank() && !testing,
                    onClick = onTest,
                ) { Text("Test") }
                Button(
                    enabled = host.isNotBlank() && database.isNotBlank() && !testing,
                    onClick = onOpen,
                ) { Text("Open") }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}
