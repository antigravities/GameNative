package com.winlator.xserver

import android.app.Application
import com.winlator.xserver.InputDeviceManagerButtonReleaseTest.HeadlessDrawable
import com.winlator.xserver.InputDeviceManagerButtonReleaseTest.RecordingOutput
import com.winlator.xserver.events.Event
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35], shadows = [HeadlessDrawable::class])
class InputDeviceManagerDisabledWindowTest {
    private val server = XServer(ScreenInfo(640, 480), false)
    private val desktopOutput = RecordingOutput()
    private val gameOutput = RecordingOutput()
    private val desktopClient = XClient(server, null, desktopOutput)
    private val gameClient = XClient(server, null, gameOutput)

    /** Wine's desktop window, disabled like the renderer does it for explorer.exe, with a game window on top. */
    private fun openGame(gameEvents: Int, width: Short = 640) {
        val pointerEvents = Event.POINTER_MOTION or Event.BUTTON_PRESS or Event.BUTTON_RELEASE
        val desktop = createWindow(DESKTOP, server.windowManager.rootWindow, desktopClient, pointerEvents)
        desktop.disableAllDescendants()
        createWindow(GAME, desktop, gameClient, gameEvents, width)
    }

    private fun createWindow(id: Int, parent: Window, client: XClient, events: Int, width: Short = 640): Window {
        val window = server.windowManager.createWindow(
            id, parent, 0, 0, width, 480, WindowAttributes.WindowClass.INPUT_ONLY, null, 0, client,
        )
        client.setEventListenerForWindow(window, Bitmask(events.toLong()))
        server.windowManager.mapWindow(window)
        return window
    }

    @Test
    fun `disabled desktop gets the motion over a click-through window but no clicks`() {
        openGame(gameEvents = Event.KEY_PRESS)

        server.pointer.setPosition(10, 20)
        server.injectPointerButtonPress(Pointer.Button.BUTTON_LEFT)
        server.pointer.setPosition(30, 40)
        server.injectPointerButtonRelease(Pointer.Button.BUTTON_LEFT)

        assertEquals("only the two moves", 2 * EVENT_SIZE, desktopOutput.buffer.position())
        for ((offset, x, y) in listOf(Triple(0, 10, 20), Triple(EVENT_SIZE, 30, 40))) {
            assertEquals(MOTION_NOTIFY, desktopOutput.buffer.get(offset).toInt())
            assertEquals(DESKTOP, desktopOutput.buffer.getInt(offset + 12))
            assertEquals(x, desktopOutput.buffer.getShort(offset + 20).toInt())
            assertEquals(y, desktopOutput.buffer.getShort(offset + 22).toInt())
        }
        assertEquals(0, gameOutput.buffer.position())
    }

    @Test
    fun `a window that takes the mouse keeps the motion to itself`() {
        openGame(gameEvents = Event.POINTER_MOTION)

        server.pointer.setPosition(10, 20)

        assertEquals(MOTION_NOTIFY, gameOutput.buffer.get(0).toInt())
        assertEquals(GAME, gameOutput.buffer.getInt(12))
        assertEquals(0, desktopOutput.buffer.position())
    }

    @Test
    fun `motion on the bare desktop next to a window is still dropped`() {
        openGame(gameEvents = Event.KEY_PRESS, width = 320)

        server.pointer.setPosition(400, 20)

        assertEquals(0, desktopOutput.buffer.position())
        assertEquals(0, gameOutput.buffer.position())
    }

    private companion object {
        const val DESKTOP = 42
        const val GAME = 43
        const val MOTION_NOTIFY = 6
        const val EVENT_SIZE = 32
    }
}
