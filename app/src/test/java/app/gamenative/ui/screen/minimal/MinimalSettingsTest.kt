package app.gamenative.ui.screen.minimal

import app.gamenative.ui.screen.settings.SteamRegions
import org.junit.Assert.assertEquals
import org.junit.Test

class MinimalSettingsTest {
    @Test fun regionsPutAutomaticFirstThenSortByName() {
        val regions = mapOf(5 to "London", 0 to "Automatic", 9 to "Atlanta", 2 to "Tokyo")
        assertEquals(listOf(0, 9, 5, 2), SteamRegions.sorted(regions).map { it.first })
    }

    @Test fun lastCheckedItemStaysWhenEmptyIsNotAllowed() {
        assertEquals(setOf(1), toggleChecked(setOf(1), 1, allowEmpty = false))
        assertEquals(setOf(1), toggleChecked(setOf(0, 1), 0, allowEmpty = false))
        assertEquals(setOf(0, 1), toggleChecked(setOf(1), 0, allowEmpty = false))
    }

    @Test fun checklistCanBeEmptiedWhenAllowed() =
        assertEquals(emptySet<Int>(), toggleChecked(setOf(1), 1, allowEmpty = true))

    @Test fun menuStartsOnTheItemPastItsHeadings() {
        assertEquals(3, minUiMenuRowOf(3, itemCount = 5, headingItems = emptySet()))
        // Rows: heading, 0, 1, heading, 2, 3
        val headings = setOf(0, 2)
        assertEquals(1, minUiMenuRowOf(0, itemCount = 4, headingItems = headings))
        assertEquals(2, minUiMenuRowOf(1, itemCount = 4, headingItems = headings))
        assertEquals(4, minUiMenuRowOf(2, itemCount = 4, headingItems = headings))
    }

    @Test fun menuStartIsClampedToTheList() {
        assertEquals(0, minUiMenuRowOf(-1, itemCount = 3, headingItems = emptySet()))
        assertEquals(2, minUiMenuRowOf(9, itemCount = 3, headingItems = emptySet()))
        assertEquals(0, minUiMenuRowOf(0, itemCount = 0, headingItems = emptySet()))
    }
}
