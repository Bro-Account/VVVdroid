package com.vvvdroid.app

import java.time.Duration
import java.time.LocalDateTime

/** One disk entry as the walk sees it: a File in production, a fake in the
 *  unit tests. [modified] is already the catalog's stored representation
 *  (local time, second precision). */
internal data class DiskEntry(
    val name: String,
    val path: String,
    val isDirectory: Boolean,
    val isSymlink: Boolean,
    val size: Long,
    val modified: LocalDateTime,
)

/** One stored row of a folder (desktop: ReadFolderFilesFromDB). A folder row
 *  is identified by its non-null [pathId]. */
internal class StoredEntry(
    val fileId: Long,
    val isFolder: Boolean,
    val pathId: Long?,
    val storedSize: Long?,
    val storedTime: LocalDateTime?,
    val hasAudioMetadata: Boolean,
)

/** What to do with one disk child that is a file (or a symlink). */
internal sealed interface FilePlan {
    data class Insert(val disk: DiskEntry) : FilePlan
    data class Update(val disk: DiskEntry, val stored: StoredEntry) : FilePlan
    data class Keep(val disk: DiskEntry, val stored: StoredEntry) : FilePlan
}

/** What to do with one disk child that is a real directory. */
internal sealed interface FolderPlanItem {
    data class Insert(val disk: DiskEntry) : FolderPlanItem
    data class Recurse(val disk: DiskEntry, val stored: StoredEntry) : FolderPlanItem
    /** A stored file row where the disk now has a folder (desktop parity:
     *  a fresh path row, no folder FILES row, the old row stays). */
    data class FileBecameFolder(val disk: DiskEntry) : FolderPlanItem
}

/** The diff for one folder: entries to insert/update, folders to descend
 *  into, stored rows the disk no longer has, and whether the folder could
 *  be read at all. */
internal data class FolderPlan(
    val files: List<FilePlan>,
    val folders: List<FolderPlanItem>,
    val deletions: List<StoredEntry>,
    val unreadable: Boolean,
)

/**
 * Pure catalog/update diff for one folder, mirroring the desktop walk:
 *
 * - a disk child not stored under its name is inserted;
 * - a stored row whose size differs, or whose mtime differs by more than
 *   [mtimeTolerance], is updated (a stored folder row that turned into a
 *   file takes this same path);
 * - an unchanged stored row is kept;
 * - a real directory is descended into when its stored row is a folder,
 *   gets a fresh path when nothing is stored, and gets a fresh path without
 *   its own folder row when a stored file turned into a folder;
 * - every stored row not seen on disk is deleted.
 *
 * [children] is null when the folder cannot be listed: nothing is planned
 * and [FolderPlan.unreadable] is set, so the caller must not delete
 * anything. This is the property that keeps a mistyped or temporarily
 * unavailable subtree from wiping the volume.
 */
internal fun planFolder(
    children: List<DiskEntry>?,
    stored: Map<String, StoredEntry>,
    mtimeTolerance: Duration = Duration.ofSeconds(10),
): FolderPlan {
    if (children == null) {
        return FolderPlan(emptyList(), emptyList(), emptyList(), unreadable = true)
    }
    val seen = HashSet<String>(children.size * 2)
    val files = ArrayList<FilePlan>()
    val folders = ArrayList<FolderPlanItem>()
    for (child in children) {
        seen += child.name
        val entry = stored[child.name]
        if (!child.isSymlink && child.isDirectory) {
            when {
                entry == null -> folders += FolderPlanItem.Insert(child)
                entry.isFolder -> folders += FolderPlanItem.Recurse(child, entry)
                else -> folders += FolderPlanItem.FileBecameFolder(child)
            }
        } else if (entry == null) {
            files += FilePlan.Insert(child)
        } else {
            val newSize = if (child.isSymlink) 0L else child.size
            val changed = (entry.storedSize != null && entry.storedSize != newSize) ||
                    (entry.storedTime != null &&
                            Duration.between(entry.storedTime, child.modified).abs() >
                            mtimeTolerance)
            files += if (changed) {
                FilePlan.Update(child, entry)
            } else {
                FilePlan.Keep(child, entry)
            }
        }
    }
    val deletions = stored.filterKeys { it !in seen }.values.toList()
    return FolderPlan(files, folders, deletions, unreadable = false)
}
