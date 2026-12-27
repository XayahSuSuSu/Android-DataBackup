package com.xayah.core.data.repository

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupFoldersTest {
    @Test
    fun marksOnlyFoldersThatContainTheLocalOutput() {
        val output = "/storage/emulated/0/Backup/files"
        val choices = BackupFolderIndex(emptyList(), output)
            .choices("/sdcard", listOf("/sdcard/Backup", "/sdcard/Backup2"))
        assertTrue(choices.children.first().containsLocalOutput)
        assertFalse(choices.children.last().containsLocalOutput)
        assertTrue(containsBackupOutput("/data/media/0/Backup", output))
        assertTrue(containsBackupOutput("/storage/self/primary/Backup/files", output))
        assertFalse(containsBackupOutput("/sdcard/Back", output))
        assertFalse(containsBackupOutput("/sdcard/Backup/photos", output))
    }

    @Test
    fun listsOnlyDirectChildrenAndKeepsParentSeparate() {
        val index = BackupFolderIndex(emptyList())
        val choices = index.choices(
            "/pictures",
            listOf("/pictures/Z/", "/pictures/a", "/pictures/a", "/pictures/a/sub", "/pictures2/b", "/pictures", "/pictures/.."),
        )
        assertEquals("/pictures", choices.parent.path)
        assertTrue(choices.parent.canAdd)
        assertEquals(listOf("/pictures/a", "/pictures/Z"), choices.children.map { it.path })
        assertEquals(listOf(FolderAddition("/pictures", "pictures")), index.plan(listOf(choices.parent.path)))
        assertNull(choices.selectedAncestor)
    }

    @Test
    fun reselectsOnlyRequestedInactiveRowsAndPreservesTheirIdsAndNames() {
        val index = BackupFolderIndex(
            listOf(
                StoredFolder(1, "/a", "a", BackupFolderStatus.SELECTED),
                StoredFolder(2, "/a/one", "one_2", BackupFolderStatus.INACTIVE),
                StoredFolder(3, "/a/two", "two", BackupFolderStatus.BLOCKED),
                StoredFolder(4, "/a/three", "three", BackupFolderStatus.INACTIVE),
            )
        )
        val choices = index.choices("/a", listOf("/a/one", "/a/two", "/a/three"))
        assertEquals("/a", choices.selectedAncestor)
        assertFalse(choices.parent.canAdd)
        assertTrue(choices.children.first { it.path == "/a/one" }.canAdd)
        assertFalse(choices.children.first { it.path == "/a/two" }.canAdd)
        assertEquals(
            listOf(FolderAddition("/a/one", "one_2", 2), FolderAddition("/a/four", "four")),
            index.plan(listOf("/a/one", "/a/two", "/a", "/a/four", "/a/one/")),
        )
    }

    @Test
    fun deduplicatesAliasesAndReservesArchiveNamesAcrossTheWholeBatch() {
        val index = BackupFolderIndex(
            listOf(
                StoredFolder(1, "/storage/emulated/0/DCIM", "DCIM", BackupFolderStatus.SELECTED),
                StoredFolder(2, "/other/dcim", "DCIM_0", BackupFolderStatus.INACTIVE),
            )
        )
        assertEquals(
            listOf(FolderAddition("/a/DCIM", "DCIM_1"), FolderAddition("/b/dcim", "dcim_2")),
            index.plan(listOf("/sdcard/DCIM", "/a/DCIM", "/b/dcim", "/a//DCIM/")),
        )
    }

    @Test
    fun handlesEmptyAndRootFoldersWithoutAddingInvalidPaths() {
        val index = BackupFolderIndex(emptyList())
        assertTrue(index.choices("/empty", emptyList()).children.isEmpty())
        val root = index.choices("/", listOf("/data", "/data/user", "relative"))
        assertFalse(root.parent.canAdd)
        assertEquals(listOf("/data"), root.children.map { it.path })
        assertTrue(index.plan(listOf("/", "", "relative", "/tmp/../x", "/tmp/.", "/a\u0000b")).isEmpty())
        assertEquals("/space name/相册", normalizeFolderPath("/space name//相册/"))
    }
}
