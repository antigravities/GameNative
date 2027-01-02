package app.gamenative.steamrelay

import app.gamenative.service.GameKeyboardSource
import app.gamenative.service.SteamHostKeyboardPoll
import app.gamenative.service.SteamHostKeyboardProtocol
import app.gamenative.service.SteamHostKeyboardRequest

/**
 * The text prompt or keyboard a game asked for. The emulator opens it over [SteamRelayServer] and keeps asking what became
 * of it, the app's prompt (GameKeyboardRequestHost) gets it from here and answers. There's only ever one, like in Steam.
 */
class RelayKeyboard : GameKeyboardSource {

    sealed interface State {
        data object Open : State
        data object Closed : State
        data class Submitted(val text: String) : State
    }

    private var current: SteamHostKeyboardRequest = SteamHostKeyboardRequest.Idle(0)
    private var answer: State = State.Closed // to the last request

    /** Returns the number of the request. One that was still open is closed. */
    @Synchronized
    fun askForText(inputMode: Int, lineMode: Int, maxChars: Long, description: String, existingText: String): Long = open(
        SteamHostKeyboardRequest.Modal(
            seq = current.seq + 1,
            inputMode = inputMode,
            lineMode = lineMode,
            maxChars = maxChars.coerceIn(0, Int.MAX_VALUE.toLong()).toInt(),
            description = SteamHostKeyboardProtocol.limitLength(description, MAX_DESCRIPTION),
            existingText = SteamHostKeyboardProtocol.limitLength(existingText, 0),
        ),
    )

    @Synchronized
    fun askForKeyboard(mode: Int, x: Int, y: Int, width: Int, height: Int): Long =
        open(SteamHostKeyboardRequest.Floating(current.seq + 1, mode, x, y, width, height))

    private fun open(request: SteamHostKeyboardRequest): Long {
        current = request
        answer = State.Open
        return request.seq
    }

    @Synchronized
    fun state(seq: Long): State = if (seq == current.seq) answer else State.Closed

    /** The game doesn't want it anymore. */
    fun dismiss(seq: Long) = finish(seq, State.Closed)

    override suspend fun poll(): SteamHostKeyboardPoll = SteamHostKeyboardPoll.State(synchronized(this) { current })

    override suspend fun submitText(seq: Long, text: String): Boolean {
        finish(seq, State.Submitted(text))
        return true
    }

    override suspend fun close(seq: Long): Boolean {
        finish(seq, State.Closed)
        return true
    }

    @Synchronized
    private fun finish(seq: Long, state: State) {
        if (seq != current.seq || answer != State.Open) return
        current = SteamHostKeyboardRequest.Idle(seq)
        answer = state
    }

    private companion object {
        const val MAX_DESCRIPTION = 500
    }
}
