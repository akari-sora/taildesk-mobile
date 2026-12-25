package com.taildesk.mobile

import com.taildesk.mobile.RemoteShortcut.Meaning
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ShortcutGridTest {
    private fun meanings(grid: ShortcutGrid) = grid.items.map { it.meaning }

    @Test
    fun `every computer has the everyday ones`() {
        for (platform in listOf("windows", "macos", "linux")) {
            for (meaning in listOf(
                Meaning.COPY, Meaning.PASTE, Meaning.CUT, Meaning.SELECT_ALL, Meaning.UNDO,
                // 黑邊上的兩個按鈕要用
                Meaning.SHOW_DESKTOP, Meaning.TASK_VIEW
            )) assertNotNull("$platform $meaning", RemoteShortcut.find(platform, meaning))
            val all = RemoteShortcut.forHost(platform)
            assertEquals(platform, all.size, all.map { it.meaning }.toSet().size)
            for (shortcut in all) for (key in shortcut.keys) assertTrue("$platform $key", KeyNames.isKnown(key))
        }
        assertEquals(listOf("MetaLeft", "KeyC"), RemoteShortcut.find("macos", Meaning.COPY)!!.keys)
        assertEquals(listOf("ControlLeft", "KeyC"), RemoteShortcut.find("windows", Meaning.COPY)!!.keys)
    }

    @Test
    fun `untouched means the built-in list`() {
        val grid = ShortcutGrid.of("macos", null)
        assertEquals(RemoteShortcut.forHost("macos").map { it.meaning }, meanings(grid))
        assertTrue(grid.hidden.isEmpty())
    }

    @Test
    fun `remove, add back and reorder survive being stored`() {
        var grid = ShortcutGrid.default("windows")
        val first = grid.items[0].meaning
        grid = grid.remove(0)
        assertEquals(listOf(first), grid.hidden.map { it.meaning })
        grid = grid.add(grid.hidden[0])
        assertEquals(first, meanings(grid).last())
        grid = grid.move(grid.items.lastIndex, 1)
        assertEquals(first, meanings(grid)[1])
        assertEquals(meanings(grid), meanings(ShortcutGrid.of("windows", grid.serialize())))
        // 超出範圍的不動
        assertSame(grid, grid.move(0, 99))
        assertSame(grid, grid.remove(-1))
    }

    @Test
    fun `your own keys keep their name`() {
        val own = ShortcutGrid.own("macos", " 新\t分頁\n", listOf("MetaLeft", "KeyT"))
        assertEquals("⌘ T", own.label)
        val stored = ShortcutGrid.default("macos").add(own).serialize()
        val back = ShortcutGrid.of("macos", stored).items.last()
        assertEquals("新 分頁", back.name)
        assertEquals(listOf("MetaLeft", "KeyT"), back.keys)
        assertEquals(null, back.meaning)
        // 同一個不加兩次，名稱不同就算另一個
        val grid = ShortcutGrid.of("macos", stored)
        assertSame(grid, grid.add(back))
        assertEquals(grid.items.size + 1, grid.add(ShortcutGrid.own("macos", "x", back.keys)).items.size)
    }

    @Test
    fun `an emptied list stays empty`() {
        var grid = ShortcutGrid.default("linux")
        while (grid.items.isNotEmpty()) grid = grid.remove(0)
        assertTrue(ShortcutGrid.of("linux", grid.serialize()).items.isEmpty())
    }

    @Test
    fun `lines that make no sense are skipped`() {
        val stored = "COPY\nNO_SUCH\n*\n*\tonly a name\n*\tbad\tKeyQQ\n*\tgood\tF5\nSTART_MENU"
        // START_MENU 是 Windows 才有的
        assertEquals(listOf("⌘ C", "F5"), ShortcutGrid.of("macos", stored).items.map { it.label })
    }

    @Test
    fun `the list has an end`() {
        var grid = ShortcutGrid.default("macos")
        for (i in 0..200) grid = grid.add(ShortcutGrid.own("macos", "n$i", listOf("F5")))
        assertEquals(ShortcutGrid.MAX_ITEMS, grid.items.size)
        assertEquals(ShortcutGrid.MAX_ITEMS, ShortcutGrid.of("macos", grid.serialize()).items.size)
    }
}
