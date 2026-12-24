package com.evolute.evodeck.scenario

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/** Медиа-действия сценариев: PAUSE и PLAY — дискретные кнопки, toggle только у PLAY_PAUSE. */
class MediaMappingTest {

    @Test
    fun `pause sends discrete pause instead of toggle`() {
        assertEquals(KeyEvent.KEYCODE_MEDIA_PAUSE, AndroidActionSink.mediaKeyCode(MediaCommand.PAUSE))
        // На паузе toggle-кнопка включала бы музыку — это и был баг.
        assertNotEquals(
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            AndroidActionSink.mediaKeyCode(MediaCommand.PAUSE)
        )
    }

    @Test
    fun `play sends discrete play instead of toggle`() {
        assertEquals(KeyEvent.KEYCODE_MEDIA_PLAY, AndroidActionSink.mediaKeyCode(MediaCommand.PLAY))
        assertNotEquals(
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            AndroidActionSink.mediaKeyCode(MediaCommand.PLAY)
        )
    }

    @Test
    fun `explicit play pause stays a toggle`() {
        assertEquals(
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            AndroidActionSink.mediaKeyCode(MediaCommand.PLAY_PAUSE)
        )
    }

    @Test
    fun `next prev and stop keep their keys`() {
        assertEquals(KeyEvent.KEYCODE_MEDIA_NEXT, AndroidActionSink.mediaKeyCode(MediaCommand.NEXT))
        assertEquals(KeyEvent.KEYCODE_MEDIA_PREVIOUS, AndroidActionSink.mediaKeyCode(MediaCommand.PREV))
        assertEquals(KeyEvent.KEYCODE_MEDIA_STOP, AndroidActionSink.mediaKeyCode(MediaCommand.STOP))
    }
}
