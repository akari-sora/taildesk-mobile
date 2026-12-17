package com.taildesk.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [Displays] 的 JVM 單元測試：解析清理和挑選規則，不需要裝置或網路。 */
class DisplaysTest {
    private fun raw(
        id: String?,
        name: String? = null,
        width: Int = 1920,
        height: Int = 1080,
        primary: Boolean = false,
        isVirtual: Boolean = false
    ) = Displays.Raw(id, name, width, height, primary, isVirtual)

    @Test
    fun parseKeepsOrderAndFields() {
        val displays = Displays.parse(
            listOf(
                raw("1", "AORUS CO49DQ", 5120, 1440, primary = true),
                raw("2", "Built-in Retina", 3024, 1964),
                raw("3", "Virtual", 1920, 1080, isVirtual = true)
            )
        )
        assertEquals(listOf("1", "2", "3"), displays.map { it.id })
        assertEquals("AORUS CO49DQ", displays[0].name)
        assertTrue(displays[0].primary)
        assertTrue(displays[2].isVirtual)
        assertEquals("AORUS CO49DQ · 5120×1440", displays[0].label())
    }

    @Test
    fun parseDropsBlankAndDuplicateIds() {
        val displays = Displays.parse(
            listOf(
                raw(null, "No id"),
                raw("  ", "Blank id"),
                raw("1", "First"),
                raw("1", "Duplicate"),
                raw(" 2 ", "  Trimmed  ")
            )
        )
        assertEquals(listOf("1", "2"), displays.map { it.id })
        assertEquals("First", displays[0].name)
        assertEquals("Trimmed", displays[1].name)
    }

    @Test
    fun parseClampsNegativeSizeAndLabelFallsBack() {
        val displays = Displays.parse(listOf(raw("9", null, -1, -2)))
        assertEquals(0, displays[0].width)
        assertEquals(0, displays[0].height)
        assertEquals("9", displays[0].label())
        assertEquals(
            "2560×1440",
            Displays.parse(listOf(raw("9", "", 2560, 1440)))[0].label()
        )
    }

    @Test
    fun choosePrefersSelectedThenPrimaryThenFirst() {
        val displays = Displays.parse(
            listOf(
                raw("1", "Side"),
                raw("2", "Main", primary = true),
                raw("3", "Other")
            )
        )
        assertEquals("3", Displays.choose(displays, "3")?.id)
        assertEquals("2", Displays.choose(displays, null)?.id)
        assertEquals("2", Displays.choose(displays, "")?.id)
        // 選的那台拔掉了：退回主螢幕
        assertEquals("2", Displays.choose(displays, "gone")?.id)

        val noPrimary = Displays.parse(listOf(raw("1"), raw("2")))
        assertEquals("1", Displays.choose(noPrimary, null)?.id)
        assertNull(Displays.choose(emptyList(), "1"))
    }

    @Test
    fun preferredMissingOnlyWhenSelectedAndAbsent() {
        val displays = Displays.parse(listOf(raw("1", primary = true)))
        assertTrue(Displays.preferredMissing(displays, "gone"))
        assertFalse(Displays.preferredMissing(displays, "1"))
        assertFalse(Displays.preferredMissing(displays, null))
        assertFalse(Displays.preferredMissing(emptyList(), "gone"))
    }
}
