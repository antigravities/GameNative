package app.gamenative.ui.screen.minimal

import app.gamenative.db.dao.MinimalAppRow
import app.gamenative.enums.AppType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MinimalLibraryModelTest {
    private val noParent = Int.MAX_VALUE

    private fun row(id: Int, name: String, type: AppType = AppType.game, pics: Boolean = true, parent: Int = noParent) =
        MinimalAppRow(id, name, type, parent, pics)

    @Test fun collectionAppsShownSortedCaseInsensitive() {
        val rows = listOf(row(1, "zeta"), row(2, "Alpha"), row(3, "beta"))
        val c = buildMinimalLibrary(rows, setOf(1, 2, 3), emptySet(), emptyMap())
        assertEquals(listOf("Alpha", "beta", "zeta"), c.entries.map { it.name })
        assertEquals(0, c.pendingCount)
    }

    @Test fun rowsWithoutPicsArePending() {
        val rows = listOf(row(1, "A"), row(2, "", pics = false))
        val c = buildMinimalLibrary(rows, setOf(1, 2, 3), emptySet(), emptyMap())
        assertEquals(listOf(1), c.entries.map { it.appId })
        // id 3 has no row at all (unowned / unmapped) and is not counted
        assertEquals(1, c.pendingCount)
    }

    @Test fun dlcAndUnsupportedTypesHidden() {
        val rows = listOf(
            row(1, "Game"),
            row(2, "Soundtrack", type = AppType.dlc),
            row(3, "Some DLC", parent = 1),
            row(4, "Video", type = AppType.video),
            row(5, "Tool", type = AppType.tool),
        )
        val c = buildMinimalLibrary(rows, setOf(1, 2, 3, 4, 5), emptySet(), emptyMap())
        assertEquals(listOf(1, 5), c.entries.map { it.appId }.sorted())
    }

    @Test fun installedOutsideCollectionIsOrphan() {
        val c = buildMinimalLibrary(listOf(row(1, "A"), row(9, "Old")), setOf(1), setOf(9), emptyMap())
        val old = c.entries.single { it.appId == 9 }
        assertTrue(old.orphan)
        assertTrue(old.installed)
    }

    @Test fun updateFlagOnlyForInstalledGames() {
        val c = buildMinimalLibrary(
            listOf(row(1, "A"), row(2, "B"), row(3, "C")),
            setOf(1, 2, 3),
            installed = setOf(1, 2),
            downloading = emptyMap(),
            updates = setOf(1, 3),
        )
        val byId = c.entries.associateBy { it.appId }
        assertTrue(byId.getValue(1).updateAvailable)
        assertEquals(false, byId.getValue(2).updateAvailable)
        // Not installed: nothing to update, even if listed.
        assertEquals(false, byId.getValue(3).updateAvailable)
    }

    @Test fun notInstalledOutsideCollectionHidden() {
        val c = buildMinimalLibrary(listOf(row(1, "A"), row(9, "Old")), setOf(1), emptySet(), emptyMap())
        assertEquals(listOf(1), c.entries.map { it.appId })
    }

    @Test fun nonEmptyCollectionWithNoRowsYetIsSyncingNotEmpty() {
        // First login: packages not mapped yet, so no rows exist for the collection's apps.
        val c = buildMinimalLibrary(emptyList(), setOf(1, 2), emptySet(), emptyMap())
        assertTrue(c.entries.isEmpty())
        assertEquals(2, c.collectionSize)
        assertTrue(c.isSyncing)
    }

    @Test fun emptyCollectionIsNotSyncing() {
        val c = buildMinimalLibrary(emptyList(), emptySet(), emptySet(), emptyMap())
        assertEquals(false, c.isSyncing)
    }

    @Test fun startingClearsOnceDownloadIsRunning() {
        val rows = listOf(row(1, "A"), row(2, "B"))
        val c = buildMinimalLibrary(rows, setOf(1, 2), emptySet(), mapOf(2 to 0), starting = setOf(1, 2))
        assertTrue(c.entries.single { it.appId == 1 }.starting)
        // Job exists (even at 0%): show the percentage, not "installing".
        assertEquals(false, c.entries.single { it.appId == 2 }.starting)
        assertEquals(0, c.entries.single { it.appId == 2 }.downloadPercent)
    }

    @Test fun downloadPercentPassedThrough() {
        val c = buildMinimalLibrary(listOf(row(1, "A"), row(2, "B")), setOf(1, 2), emptySet(), mapOf(1 to 42))
        assertEquals(42, c.entries.single { it.appId == 1 }.downloadPercent)
        assertNull(c.entries.single { it.appId == 2 }.downloadPercent)
    }

    @Test fun storageOnlyReportedForInstalledGames() {
        val rows = listOf(row(1, "A"), row(2, "B"), row(3, "C"))
        val storage = mapOf(1 to GameStorage.SD_CARD, 2 to GameStorage.INTERNAL, 3 to GameStorage.SD_CARD)
        val c = buildMinimalLibrary(rows, setOf(1, 2, 3), setOf(1, 2), emptyMap(), storage = storage)
        assertEquals(GameStorage.SD_CARD, c.entries.single { it.appId == 1 }.storage)
        assertEquals(GameStorage.INTERNAL, c.entries.single { it.appId == 2 }.storage)
        // Not installed: a stale location must not offer a move.
        assertEquals(GameStorage.UNKNOWN, c.entries.single { it.appId == 3 }.storage)
    }

    @Test fun hiddenGamesLeftOutUntilRevealed() {
        val rows = listOf(row(1, "A"), row(2, "B"))
        val locked = buildMinimalLibrary(rows, setOf(1, 2), emptySet(), emptyMap(), hidden = setOf(2))
        assertEquals(listOf(1), locked.entries.map { it.appId })
        assertEquals(1, locked.hiddenCount)

        val shown = buildMinimalLibrary(rows, setOf(1, 2), emptySet(), emptyMap(), hidden = setOf(2), revealed = true)
        assertEquals(listOf(1, 2), shown.entries.map { it.appId })
        assertEquals(true, shown.entries.single { it.appId == 2 }.hidden)
        assertEquals(false, shown.entries.single { it.appId == 1 }.hidden)
        assertEquals(0, shown.hiddenCount)
    }

    @Test fun allHiddenIsNotSyncing() {
        val c = buildMinimalLibrary(listOf(row(1, "A")), setOf(1), emptySet(), emptyMap(), hidden = setOf(1))
        assertTrue(c.entries.isEmpty())
        assertEquals(false, c.isSyncing)
    }

    @Test fun archivedOnlyReportedForInstalledGames() {
        val rows = listOf(row(1, "A"), row(2, "B"))
        val c = buildMinimalLibrary(rows, setOf(1, 2), setOf(1), emptyMap(), archived = setOf(1, 2))
        assertEquals(true, c.entries.single { it.appId == 1 }.archived)
        // Not installed: nothing to launch, so nothing to restore.
        assertEquals(false, c.entries.single { it.appId == 2 }.archived)
    }

    @Test fun lastPlayedSortPutsPlayedFirstNewestFirstThenAlphabetical() {
        val rows = listOf(row(1, "Delta"), row(2, "alpha"), row(3, "Charlie"), row(4, "Bravo"))
        val played = mapOf(3 to 100L, 4 to 200L)
        val c = buildMinimalLibrary(rows, setOf(1, 2, 3, 4), emptySet(), emptyMap(), lastPlayed = played, sortByLastPlayed = true)
        assertEquals(listOf("Bravo", "Charlie", "alpha", "Delta"), c.entries.map { it.name })
    }

    @Test fun lastPlayedIgnoredUnlessSortEnabled() {
        val rows = listOf(row(1, "B"), row(2, "A"))
        val c = buildMinimalLibrary(rows, setOf(1, 2), emptySet(), emptyMap(), lastPlayed = mapOf(1 to 100L))
        assertEquals(listOf("A", "B"), c.entries.map { it.name })
    }
}
