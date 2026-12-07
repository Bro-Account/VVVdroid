package com.vvvdroid.app

import java.time.LocalDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The update diff is the write path's riskiest logic: these tests pin the
 *  decisions without Firebird. The unreadable case is the safety property -
 *  an unavailable folder must never produce deletions. */
class ScanPlannerTest {

    private val base = LocalDateTime.of(2026, 1, 1, 12, 0, 0)

    private fun time(seconds: Long) = base.plusSeconds(seconds)

    private fun disk(
        name: String,
        directory: Boolean = false,
        symlink: Boolean = false,
        size: Long = 10,
        modified: LocalDateTime = base,
    ) = DiskEntry(name, "/tree/$name", directory, symlink, size, modified)

    private fun stored(
        fileId: Long = 1,
        folder: Boolean = false,
        pathId: Long? = null,
        size: Long? = 10,
        modified: LocalDateTime? = base,
        audio: Boolean = false,
    ) = StoredEntry(fileId, folder, pathId, size, modified, audio)

    @Test
    fun unreadableFolderPlansNothing() {
        val plan = planFolder(null, mapOf("gone" to stored()))
        assertTrue(plan.unreadable)
        assertTrue(plan.files.isEmpty())
        assertTrue(plan.folders.isEmpty())
        assertTrue(plan.deletions.isEmpty())
    }

    @Test
    fun readableEmptyFolderDeletesEveryStoredRow() {
        val plan = planFolder(emptyList(), mapOf("gone" to stored()))
        assertFalse(plan.unreadable)
        assertEquals(1, plan.deletions.size)
    }

    @Test
    fun newEntriesAreInserted() {
        val plan = planFolder(listOf(disk("a.txt"), disk("sub", directory = true)), emptyMap())
        assertTrue(plan.files.single() is FilePlan.Insert)
        assertTrue(plan.folders.single() is FolderPlanItem.Insert)
        assertTrue(plan.deletions.isEmpty())
    }

    @Test
    fun unchangedFileIsKept() {
        val plan = planFolder(listOf(disk("a.txt")), mapOf("a.txt" to stored()))
        assertTrue(plan.files.single() is FilePlan.Keep)
    }

    @Test
    fun sizeChangeUpdates() {
        val plan = planFolder(
            listOf(disk("a.txt", size = 20)),
            mapOf("a.txt" to stored(size = 10)),
        )
        assertTrue(plan.files.single() is FilePlan.Update)
    }

    @Test
    fun mtimeWithinToleranceIsKeptAndBeyondUpdates() {
        val within = planFolder(
            listOf(disk("a.txt", modified = time(10))),
            mapOf("a.txt" to stored()),
        )
        assertTrue(within.files.single() is FilePlan.Keep)
        val beyond = planFolder(
            listOf(disk("a.txt", modified = time(11))),
            mapOf("a.txt" to stored()),
        )
        assertTrue(beyond.files.single() is FilePlan.Update)
    }

    @Test
    fun existingFolderRecurses() {
        val plan = planFolder(
            listOf(disk("sub", directory = true)),
            mapOf("sub" to stored(folder = true, pathId = 7)),
        )
        val item = plan.folders.single() as FolderPlanItem.Recurse
        assertEquals(7L, item.stored.pathId)
    }

    @Test
    fun fileBecameFolder() {
        val plan = planFolder(
            listOf(disk("x", directory = true)),
            mapOf("x" to stored(folder = false)),
        )
        assertTrue(plan.folders.single() is FolderPlanItem.FileBecameFolder)
        assertTrue(plan.deletions.isEmpty())
    }

    @Test
    fun folderBecameFile() {
        val plan = planFolder(
            listOf(disk("x")),
            mapOf("x" to stored(folder = true, pathId = 3)),
        )
        assertTrue(plan.files.single() is FilePlan.Keep)
        assertTrue(plan.deletions.isEmpty())
    }

    @Test
    fun missingStoredRowsAreDeleted() {
        val plan = planFolder(
            listOf(disk("a.txt")),
            mapOf("a.txt" to stored(), "b.txt" to stored(fileId = 2)),
        )
        assertEquals(listOf(2L), plan.deletions.map { it.fileId })
    }

    @Test
    fun symlinkDirectoryIsTreatedAsAFile() {
        val plan = planFolder(
            listOf(disk("link", directory = true, symlink = true, size = 1234)),
            mapOf("link" to stored(folder = true, pathId = 4, size = 0)),
        )
        assertTrue(plan.folders.isEmpty())
        assertTrue(plan.files.single() is FilePlan.Keep)
    }
}
