package com.bigsend.app.engine

import com.bigsend.app.storage.SavePlanner
import com.bigsend.app.storage.SaveTarget
import org.junit.Assert.*
import org.junit.Test

class StorageNamesTest {
    @Test fun relativePathAcceptsNormalFolders() {
        assertEquals(listOf("Trip", "Day 1", "photo.jpg"), Validate.relativePath("Trip/Day 1/photo.jpg"))
        assertEquals(listOf("a", "b.txt"), Validate.relativePath("a\\b.txt"))
        assertEquals(listOf("only.txt"), Validate.relativePath("only.txt"))
    }
    @Test fun relativePathRefusesHostileInput() {
        for (bad in listOf("../etc/passwd", "a/../../b", "/etc/passwd", "\\\\server\\share\\x", "C:\\Windows\\x", "C:x", "a//b", "a/./b", "", "..", ".", "a/...", "a/b/", "/", "a\u0000/../b"))
            assertNull("must refuse \"$bad\"", Validate.relativePath(bad))
        assertNull("too deep", Validate.relativePath((1..13).joinToString("/") { "d$it" } + "/f"))
        assertNull("too long", Validate.relativePath("a".repeat(100) + "/" + "b".repeat(100) + "/" + "c".repeat(100)))
    }
    @Test fun everySegmentIsCleanedLikeAFileName() {
        assertEquals(listOf("ab", "c.txt"), Validate.relativePath("a<b/c.txt".replace("<", "")))
        val r = Validate.relativePath("ok/x:y/z?.txt")!!; assertTrue(r.none { it.any { c -> c in "<>:\"|?*" } })
    }
    @Test fun windowsReservedNamesAreRenamedSoTheyCanBeSavedOnAComputer() {
        for (n in listOf("CON", "nul.txt", "Com1.log", "LPT9", "aux.tar.gz")) assertTrue("$n -> ${Validate.fileName(n)}", Validate.fileName(n).startsWith("_"))
        assertEquals("console.txt", Validate.fileName("console.txt")); assertEquals("com10.txt", Validate.fileName("com10.txt"))
    }
    @Test fun illegalAndLongNamesStillWork() {
        assertEquals("file", Validate.fileName("???")); assertEquals("file", Validate.fileName("..."))
        assertTrue(Validate.fileName("x".repeat(400) + ".mp4").endsWith(".mp4")); assertTrue(Validate.fileName("x".repeat(400)).length <= Validate.MAX_NAME)
        assertEquals("हिंदी नाम.txt", Validate.fileName("हिंदी नाम.txt"))
    }

    @Test fun uniqueNameCountsUp() {
        val have = setOf("a.txt", "a (1).txt", "a (2).txt", "noext", "noext (1)")
        assertEquals("a (3).txt", SavePlanner.uniqueName("a.txt") { it in have }); assertEquals("b.txt", SavePlanner.uniqueName("b.txt") { it in have })
        assertEquals("noext (2)", SavePlanner.uniqueName("noext") { it in have })
        assertEquals("a.b (1).tar.gz".replace(".tar.gz", ".gz"), SavePlanner.uniqueName("a.b.gz") { it == "a.b.gz" })
    }
    @Test fun galleryOnlyForPhotosAndVideos() {
        assertEquals(SavePlanner.Kind.IMAGE, SavePlanner.kindOf(null, "IMG_1.JPG")); assertEquals(SavePlanner.Kind.VIDEO, SavePlanner.kindOf(null, "m.mkv"))
        assertEquals(SavePlanner.Kind.OTHER, SavePlanner.kindOf("application/pdf", "x.pdf"))
        assertEquals(SaveTarget.DOWNLOADS, SavePlanner.resolve(SaveTarget.GALLERY, 34, false, SavePlanner.Kind.OTHER).first)
        assertEquals(SaveTarget.GALLERY, SavePlanner.resolve(SaveTarget.GALLERY, 34, false, SavePlanner.Kind.IMAGE).first)
    }
    @Test fun olderAndroidFallsBackToTheAppFolderAndSaysWhy() {
        val (t, why) = SavePlanner.resolve(SaveTarget.DOWNLOADS, 28, false, SavePlanner.Kind.OTHER)
        assertEquals(SaveTarget.APP, t); assertNotNull(why)
        assertEquals(SaveTarget.APP, SavePlanner.resolve(SaveTarget.APP, 34, false, SavePlanner.Kind.OTHER).first)
    }
    @Test fun lostFolderPermissionFallsBackToDownloads() {
        val (t, why) = SavePlanner.resolve(SaveTarget.FOLDER, 34, folderGranted = false, kind = SavePlanner.Kind.OTHER)
        assertEquals(SaveTarget.DOWNLOADS, t); assertNotNull(why)
        assertEquals(SaveTarget.FOLDER, SavePlanner.resolve(SaveTarget.FOLDER, 34, true, SavePlanner.Kind.OTHER).first)
        assertEquals(SaveTarget.FOLDER, SavePlanner.resolve(SaveTarget.FOLDER, 26, true, SavePlanner.Kind.OTHER).first)     // SAF works on every version
    }
    @Test fun lowSpaceCountsBothCopies() {
        assertEquals(2 * 100 + 64, SavePlanner.neededBytes(100, SaveTarget.GALLERY, 64)); assertEquals(100 + 64, SavePlanner.neededBytes(100, SaveTarget.APP, 64))
        assertEquals(2.0, SavePlanner.spaceFactor(SaveTarget.FOLDER), 0.0); assertEquals(1.0, SavePlanner.spaceFactor(SaveTarget.APP), 0.0)
    }
}
