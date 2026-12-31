package app.gamenative.steamrelay

import java.io.File
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import timber.log.Timber

/**
 * What a game asked the relay for and how that went, one line per call, in wine_logs/steam_relay.log. Logcat isn't
 * enough: some devices drop info lines. Only the last launch is kept. Never gets the tickets or the server's key.
 *
 * Does nothing without a [file].
 */
class SteamRelayLog(private val file: File?) {

    fun begin(header: String) = write { it.writeText("=== $header, ${LocalDate.now()} ===\n") }

    fun line(text: String) = write { it.appendText("${LocalTime.now().format(TIME)} $text\n") }

    @Synchronized
    private fun write(block: (File) -> Unit) {
        if (file == null) return
        try {
            file.parentFile?.mkdirs()
            block(file)
        } catch (e: Exception) {
            Timber.tag("SteamRelay").w(e, "could not write %s", file)
        }
    }

    private companion object {
        val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")
    }
}
