package app.gamenative.mcp.tools

import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.Window
import app.gamenative.PluviaApp
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.ImageContent
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import java.io.ByteArrayOutputStream
import java.util.Base64
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import timber.log.Timber

private const val TAG = "McpScreenshot"
private const val DEFAULT_MAX_WIDTH = 1280L
private const val MAX_WIDTH_LIMIT = 3840L
private const val DEFAULT_QUALITY = 80L
private const val COPY_TIMEOUT_MS = 3_000L
private const val MAX_BURST_FRAMES = 10
private const val DEFAULT_BURST_INTERVAL_MS = 250L
private const val MAX_BURST_SPAN_MS = 30_000L

private val copyThread: HandlerThread by lazy { HandlerThread("mcp-screenshot").apply { start() } }
private val copyHandler: Handler by lazy { Handler(copyThread.looper) }

private class ScreenshotException(message: String) : Exception(message)

private fun pixelCopyResultName(result: Int): String = when (result) {
    PixelCopy.ERROR_SOURCE_NO_DATA -> "source has no data (nothing rendered yet?)"
    PixelCopy.ERROR_SOURCE_INVALID -> "source invalid (surface gone or app backgrounded?)"
    PixelCopy.ERROR_DESTINATION_INVALID -> "destination invalid"
    PixelCopy.ERROR_TIMEOUT -> "timed out"
    else -> "error $result"
}

/** Runs one PixelCopy into a new bitmap of [width]x[height]; throws [ScreenshotException] on failure. */
private suspend fun copyPixels(width: Int, height: Int, request: (Bitmap, PixelCopy.OnPixelCopyFinishedListener, Handler) -> Unit): Bitmap {
    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    val result = withTimeoutOrNull(COPY_TIMEOUT_MS) {
        suspendCancellableCoroutine { cont ->
            request(bitmap, { code -> if (cont.isActive) cont.resume(code) }, copyHandler)
        }
    }
    if (result != PixelCopy.SUCCESS) {
        // After a timeout the copy may still land in the bitmap; only recycle a finished one.
        if (result != null) bitmap.recycle()
        throw ScreenshotException("Screenshot failed: ${result?.let(::pixelCopyResultName) ?: "timed out"}")
    }
    return bitmap
}

private suspend fun captureGame(): Bitmap {
    val view = PluviaApp.xServerView as? SurfaceView
        ?: throw ScreenshotException("No game surface (is a game running?). Use target=app for the app UI.")
    val surface = view.holder?.surface
    if (view.width <= 0 || view.height <= 0 || surface == null || !surface.isValid) {
        throw ScreenshotException("The game surface isn't visible (GameNative may be in the background).")
    }
    return copyPixels(view.width, view.height) { bitmap, listener, handler ->
        PixelCopy.request(view, bitmap, listener, handler)
    }
}

private suspend fun captureApp(): Bitmap {
    val window: Window = PluviaApp.resumedActivity?.get()?.window
        ?: throw ScreenshotException("GameNative isn't in the foreground on the device.")
    // DecorView size is only safe to read on the main thread
    val (width, height) = withContext(Dispatchers.Main) { window.decorView.width to window.decorView.height }
    if (width <= 0 || height <= 0) throw ScreenshotException("The app window has no size yet.")
    return copyPixels(width, height) { bitmap, listener, handler ->
        PixelCopy.request(window, bitmap, listener, handler)
    }
}

/** [original] scaled down to [maxWidth]; recycles the original when a copy was made. */
private suspend fun scaleDown(original: Bitmap, maxWidth: Int): Bitmap = withContext(Dispatchers.Default) {
    if (original.width <= maxWidth) return@withContext original
    val height = (original.height.toLong() * maxWidth / original.width).toInt().coerceAtLeast(1)
    try {
        Bitmap.createScaledBitmap(original, maxWidth, height, true)
    } finally {
        original.recycle()
    }
}

/** Encodes [bitmap] as PNG or JPEG, then recycles it. */
private suspend fun encode(bitmap: Bitmap, png: Boolean, quality: Int): ByteArray = withContext(Dispatchers.Default) {
    try {
        val out = ByteArrayOutputStream()
        bitmap.compress(if (png) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG, quality, out)
        out.toByteArray()
    } finally {
        bitmap.recycle()
    }
}

/** Screenshot of the running game's frame or of the app's own UI, returned as an MCP image. */
fun Server.registerScreenshotTools(@Suppress("UNUSED_PARAMETER") context: Context) {
    addTool(
        name = "take_screenshot",
        title = "Take screenshot",
        description = "Returns a screenshot of the device screen as an image. target=game captures the " +
            "running game's rendered frame; target=app captures GameNative's own UI (library, " +
            "dialogs, menus), where a running game's area shows black; target=auto (default) picks " +
            "game while a game runs, otherwise app. GameNative must be in the foreground. Scaled down " +
            "to maxWidth (default $DEFAULT_MAX_WIDTH) and JPEG by default to keep it small. count > 1 " +
            "takes a burst: count frames intervalMs apart (up to $MAX_BURST_FRAMES frames, " +
            "${MAX_BURST_SPAN_MS / 1000} s), returned in order, with each frame's actual capture time " +
            "(tMs from the first frame) in the text result; lower maxWidth for large bursts to keep " +
            "the response small.",
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                prop("target", "string", "auto (default), game or app.") {
                    put("enum", JsonArray(listOf("auto", "game", "app").map(::JsonPrimitive)))
                }
                prop("maxWidth", "integer", "Scale down to at most this width, keeping aspect ratio (default $DEFAULT_MAX_WIDTH, max $MAX_WIDTH_LIMIT).")
                prop("format", "string", "jpeg (default) or png.") {
                    put("enum", JsonArray(listOf("jpeg", "png").map(::JsonPrimitive)))
                }
                prop("quality", "integer", "JPEG quality 1-100 (default $DEFAULT_QUALITY).")
                prop("count", "integer", "Frames to take, 1-$MAX_BURST_FRAMES (default 1).")
                prop(
                    "intervalMs",
                    "integer",
                    "With count > 1: ms between frames (default $DEFAULT_BURST_INTERVAL_MS; 0 = as fast as capture allows).",
                )
            },
        ),
        toolAnnotations = readOnly,
    ) { request ->
        try {
            val target = when (val t = request.stringArg("target") ?: "auto") {
                "auto" -> if (PluviaApp.xEnvironment != null && PluviaApp.xServerView != null) "game" else "app"
                "game", "app" -> t
                else -> throw ToolArgumentException("'target' must be auto, game or app")
            }
            val maxWidth = (request.longArg("maxWidth") ?: DEFAULT_MAX_WIDTH).coerceIn(16, MAX_WIDTH_LIMIT).toInt()
            val png = when (val f = request.stringArg("format") ?: "jpeg") {
                "jpeg", "jpg" -> false
                "png" -> true
                else -> throw ToolArgumentException("'format' must be jpeg or png")
            }
            val quality = (request.longArg("quality") ?: DEFAULT_QUALITY).coerceIn(1, 100).toInt()
            val count = request.longArg("count") ?: 1L
            if (count !in 1..MAX_BURST_FRAMES.toLong()) throw ToolArgumentException("'count' must be 1..$MAX_BURST_FRAMES")
            val intervalMs = request.longArg("intervalMs") ?: DEFAULT_BURST_INTERVAL_MS
            if (intervalMs < 0) throw ToolArgumentException("'intervalMs' must not be negative")
            if ((count - 1) * intervalMs > MAX_BURST_SPAN_MS) {
                throw ToolArgumentException("count x intervalMs spans ${(count - 1) * intervalMs} ms; the limit is $MAX_BURST_SPAN_MS ms")
            }
            val mimeType = if (png) "image/png" else "image/jpeg"
            suspend fun capture() = if (target == "game") captureGame() else captureApp()

            if (count == 1L) {
                val original = capture()
                val originalWidth = original.width
                val originalHeight = original.height
                val scaled = scaleDown(original, maxWidth)
                val width = scaled.width
                val height = scaled.height
                val bytes = encode(scaled, png, quality)
                return@addTool CallToolResult(
                    content = listOf(
                        ImageContent(Base64.getEncoder().encodeToString(bytes), mimeType),
                        TextContent(
                            buildJsonObject {
                                put("target", target)
                                put("width", width)
                                put("height", height)
                                put("originalWidth", originalWidth)
                                put("originalHeight", originalHeight)
                                put("bytes", bytes.size)
                            }.toString(),
                        ),
                    ),
                )
            }

            // Capture and scale on schedule; encode afterwards so encoding doesn't push frames late.
            val frames = ArrayList<Pair<Bitmap, Long>>(count.toInt())
            var originalWidth = 0
            var originalHeight = 0
            val encoded: List<Pair<ByteArray, Long>>
            var width = 0
            var height = 0
            try {
                val start = SystemClock.elapsedRealtime()
                for (i in 0 until count.toInt()) {
                    val wait = start + i * intervalMs - SystemClock.elapsedRealtime()
                    if (wait > 0) delay(wait)
                    val tMs = SystemClock.elapsedRealtime() - start
                    val original = try {
                        capture()
                    } catch (e: ScreenshotException) {
                        throw ScreenshotException("Frame $i: ${e.message}")
                    }
                    originalWidth = original.width
                    originalHeight = original.height
                    frames += scaleDown(original, maxWidth) to tMs
                }
                width = frames.first().first.width
                height = frames.first().first.height
                encoded = frames.map { (bitmap, tMs) -> encode(bitmap, png, quality) to tMs }
            } finally {
                frames.forEach { (bitmap, _) -> if (!bitmap.isRecycled) bitmap.recycle() }
            }
            Timber.tag(TAG).i("take_screenshot burst: %d frames, %d ms apart", encoded.size, intervalMs)
            CallToolResult(
                content = encoded.map { (bytes, _) ->
                    ImageContent(Base64.getEncoder().encodeToString(bytes), mimeType)
                } + TextContent(
                    buildJsonObject {
                        put("target", target)
                        put("count", encoded.size)
                        put("intervalMs", intervalMs)
                        put("width", width)
                        put("height", height)
                        put("originalWidth", originalWidth)
                        put("originalHeight", originalHeight)
                        put("totalBytes", encoded.sumOf { it.first.size })
                        put(
                            "frames",
                            buildJsonArray {
                                encoded.forEachIndexed { i, (bytes, tMs) ->
                                    add(
                                        buildJsonObject {
                                            put("index", i)
                                            put("tMs", tMs)
                                            put("bytes", bytes.size)
                                        },
                                    )
                                }
                            },
                        )
                    }.toString(),
                ),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: ToolArgumentException) {
            toolError(e.message ?: "Invalid arguments")
        } catch (e: ScreenshotException) {
            toolError(e.message ?: "Screenshot failed")
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "take_screenshot failed")
            toolError("take_screenshot failed: ${e.message ?: e.javaClass.simpleName}")
        }
    }
}
