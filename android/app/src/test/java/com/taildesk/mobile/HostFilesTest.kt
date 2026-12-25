package com.taildesk.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HostFilesTest {
    @Test
    fun `the list from the native side`() {
        val files = HostFiles.parse(
            """[{"name":"報告.pdf","size":5000000000,"token":"t1"},{"name":"no token","size":1},{"token":"t2"}]"""
        )
        assertEquals(listOf("報告.pdf", ""), files.map { it.name })
        assertEquals(listOf(5_000_000_000, -1), files.map { it.size })
        assertEquals(listOf("t1", "t2"), files.map { it.token })
        for (bad in listOf("", "{}", "[", "null", "[1,2]")) assertTrue(HostFiles.parse(bad).isEmpty())
    }

    @Test
    fun `taken once, then no longer offered`() {
        val files = HostFiles()
        files.onOffered(listOf(HostFile("a", 1, "t"), HostFile("b", 2, "u")))
        assertEquals(3, files.totalSize)
        assertEquals(2, files.take().size)
        assertTrue(files.offered.isEmpty())
        assertTrue(files.take().isEmpty())
    }

    @Test
    fun `only old Linux hosts keep quiet about copied files`() {
        for (old in listOf("2.4.0", "2.0.0", "1.9")) assertFalse(old, HostFiles.offeredBy("linux", old))
        for (new in listOf("2.5.0", "2.10.1", "3.0.0", "2.5.0-beta1")) assertTrue(new, HostFiles.offeredBy("Linux", new))
        // 版本不明時不說它太舊
        for (unknown in listOf("", "dev", "2")) assertTrue(unknown, HostFiles.offeredBy("linux", unknown))
        for (platform in listOf("macos", "windows", null)) assertTrue(HostFiles.offeredBy(platform, "2.1.0"))
    }
}
