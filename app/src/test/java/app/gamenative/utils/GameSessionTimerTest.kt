package app.gamenative.utils

import android.os.SystemClock
import app.gamenative.PrefManager
import app.gamenative.service.SteamService
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class GameSessionTimerTest {
    private val steamGame = "STEAM_220"
    private val customGame = "CUSTOM_GAME_1"
    private val scheduler = TestCoroutineScheduler()
    private val previousScope = GameSessionTimer.scope
    private val saved = mutableMapOf<String, Long>()

    @Before
    fun setUp() {
        GameSessionTimer.scope = CoroutineScope(StandardTestDispatcher(scheduler))
        mockkObject(PrefManager)
        every { PrefManager.getGameTotalPlaytimeMs(any()) } answers { saved[firstArg()] ?: 0L }
        every { PrefManager.setGameTotalPlaytimeMs(any(), any()) } answers { saved[firstArg()] = secondArg() }
        mockkObject(SteamService.Companion)
        coEvery { SteamService.getPlaytimeMinutes(any()) } returns null
    }

    @After
    fun tearDown() {
        GameSessionTimer.endSession()
        GameSessionTimer.scope.cancel()
        GameSessionTimer.scope = previousScope
        unmockkObject(SteamService.Companion)
        unmockkObject(PrefManager)
    }

    @Test
    fun `suspended time does not count`() {
        GameSessionTimer.startSession(customGame)
        play(minutes = 5)
        SteamService.onGameProcessesSuspended()
        play(minutes = 30)
        SteamService.onGameProcessesResumed()
        play(minutes = 2)

        assertEquals(minutes(7), GameSessionTimer.currentSessionMs())
    }

    @Test
    fun `starting the running game again keeps its session`() {
        GameSessionTimer.startSession(customGame)
        play(minutes = 5)
        GameSessionTimer.startSession(customGame)

        assertEquals(minutes(5), GameSessionTimer.currentSessionMs())
    }

    @Test
    fun `games from elsewhere add up their sessions and never ask Steam`() {
        repeat(2) {
            GameSessionTimer.startSession(customGame)
            scheduler.advanceUntilIdle()
            play(minutes = 10)
            GameSessionTimer.endSession()
        }

        assertEquals(minutes(20), saved[customGame])
        coVerify(exactly = 0) { SteamService.getPlaytimeMinutes(any()) }
    }

    @Test
    fun `a Steam game's total is Steam's plus this session`() {
        saved[steamGame] = minutes(3)
        coEvery { SteamService.getPlaytimeMinutes(220) } returns 600
        GameSessionTimer.startSession(steamGame)
        play(minutes = 1)
        scheduler.advanceUntilIdle()
        play(minutes = 4)

        assertEquals(minutes(605), GameSessionTimer.totalMs())
        GameSessionTimer.endSession()
        assertEquals(minutes(605), saved[steamGame])
    }

    @Test
    fun `without an answer a Steam game keeps the last total`() {
        saved[steamGame] = minutes(600)
        GameSessionTimer.startSession(steamGame)
        scheduler.advanceUntilIdle()
        play(minutes = 5)

        assertEquals(minutes(605), GameSessionTimer.totalMs())
        coVerify(exactly = 3) { SteamService.getPlaytimeMinutes(220) }
    }

    @Test
    fun `Steam is asked again when it does not answer at first`() {
        coEvery { SteamService.getPlaytimeMinutes(220) } returnsMany listOf(null, 600)
        GameSessionTimer.startSession(steamGame)
        scheduler.advanceUntilIdle()

        assertEquals(minutes(600), GameSessionTimer.totalMs())
    }

    @Test
    fun `an answer for a game that was closed is dropped`() {
        coEvery { SteamService.getPlaytimeMinutes(220) } returns 600
        GameSessionTimer.startSession(steamGame)
        GameSessionTimer.startSession(customGame)
        scheduler.advanceUntilIdle()

        assertEquals(0L, GameSessionTimer.totalMs())
    }

    private fun minutes(n: Int) = n * 60_000L

    private fun play(minutes: Int) {
        val before = SystemClock.elapsedRealtime()
        ShadowSystemClock.advanceBy(Duration.ofMinutes(minutes.toLong()))
        check(SystemClock.elapsedRealtime() - before == minutes(minutes))
    }
}
