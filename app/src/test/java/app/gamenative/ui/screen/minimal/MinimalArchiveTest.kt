package app.gamenative.ui.screen.minimal

import org.junit.Assert.assertEquals
import org.junit.Test

class MinimalArchiveTest {
    private val day = 24L * 60 * 60 * 1000
    private val now = 1_000 * day

    private fun game(id: Int, playedDaysAgo: Long?, cloud: Boolean = true, archived: Boolean = false) = ArchiveCandidate(
        gameId = id,
        name = "Game $id",
        cloud = cloud,
        archived = archived,
        lastPlayed = playedDaysAgo?.let { now - it * day } ?: 0L,
        containerBytes = 300L,
    )

    private fun ids(window: ArchiveWindow, games: List<ArchiveCandidate>) =
        archiveTargets(games, window, now).map { it.gameId }

    @Test fun windowsUseLastPlayed() {
        val games = listOf(game(1, 0), game(2, 3), game(3, 10), game(4, 45), game(5, 400))
        assertEquals(listOf(2, 3, 4, 5), ids(ArchiveWindow.Day, games))
        assertEquals(listOf(3, 4, 5), ids(ArchiveWindow.Week, games))
        assertEquals(listOf(4, 5), ids(ArchiveWindow.Month, games))
        assertEquals(listOf(5), ids(ArchiveWindow.HalfYear, games))
        assertEquals(listOf(1, 2, 3, 4, 5), ids(ArchiveWindow.All, games))
    }

    @Test fun lastDayMeansTwentyFourHours() {
        // Played 23 hours ago: still "played in the last day", whatever the date.
        val recent = game(1, null).copy(lastPlayed = now - 23 * 60 * 60 * 1000)
        assertEquals(emptyList<Int>(), ids(ArchiveWindow.Day, listOf(recent)))
    }

    @Test fun neverPlayedCountsAsLongAgo() =
        assertEquals(listOf(1), ids(ArchiveWindow.HalfYear, listOf(game(1, null))))

    @Test fun skipsNonCloudAndAlreadyArchived() {
        val games = listOf(game(1, 400, cloud = false), game(2, 400, archived = true), game(3, 400))
        assertEquals(listOf(3), ids(ArchiveWindow.All, games))
        // An archived non-cloud container (can't happen today) isn't "skipped" either.
        assertEquals(1, nonCloudCount(games + game(4, 400, cloud = false, archived = true)))
    }

    @Test fun skipsLocked() {
        val games = listOf(game(1, 400).copy(locked = true), game(2, 400), game(3, null).copy(locked = true))
        assertEquals(listOf(2), ids(ArchiveWindow.All, games))
        assertEquals(listOf(2), ids(ArchiveWindow.HalfYear, games))
        assertEquals(2, lockedCount(games))
        // Already archived or never archivable: not something the lock is holding back right now.
        val others = listOf(game(4, 400, archived = true).copy(locked = true), game(5, 400, cloud = false).copy(locked = true))
        assertEquals(0, lockedCount(others))
    }
}
