package app.gamenative.service

/** Where [GameKeyboardRequestWatcher] hears what the game wants typed, and where the player's answer goes. */
interface GameKeyboardSource {
    suspend fun poll(): SteamHostKeyboardPoll

    /** Both are true once the answer was taken, or when nobody waits for it anymore. */
    suspend fun submitText(seq: Long, text: String): Boolean
    suspend fun close(seq: Long): Boolean
}

/** A game running under the headless Steam host. */
object SteamHostKeyboardSource : GameKeyboardSource {
    override suspend fun poll() = SteamOverlayClient.pollKeyboardRequest()
    override suspend fun submitText(seq: Long, text: String) = SteamOverlayClient.submitKeyboardText(seq, text)
    override suspend fun close(seq: Long) = SteamOverlayClient.closeKeyboardRequest(seq)
}
