package com.lovegaoshi.kotlinaudio.player.components

import android.media.AudioTrack
import androidx.media3.common.AudioAttributes
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LastAudioTrackProviderTest {
    private var head = 0
    private var released = false
    private val outputs = LastAudioTrackProvider(
        DefaultAudioSink.AudioTrackProvider { _, _, _, _ -> AudioTrack.Builder().build() },
        { if (released) throw IllegalStateException() else head },
    )

    private fun open() {
        outputs.getAudioTrack(
            AudioSink.AudioTrackConfig(2, 44_100, 12, false, false, 8_192), AudioAttributes.DEFAULT, 0, null)
    }

    @Test
    fun aSongHasSoundedOnceItsOutputCounts() {
        assertFalse(outputs.hasSounded())
        open()
        assertFalse(outputs.hasSounded())
        head = 441
        assertTrue(outputs.hasSounded())
    }

    /** Its last buffer written, the output stops and counts from 0: the song is not one about to start. */
    @Test
    fun aSongAtItsEndHasStillSounded() {
        open()
        head = 441
        assertTrue(outputs.hasSounded())
        head = 0
        assertTrue(outputs.hasSounded())
    }

    @Test
    fun aNewOutputHasNotSounded() {
        open()
        head = 441
        assertTrue(outputs.hasSounded())
        head = 0
        open()
        assertFalse("another format", outputs.hasSounded())
        head = 441
        assertTrue(outputs.hasSounded())
        head = 0
        outputs.forget()
        assertFalse("another song", outputs.hasSounded())
    }

    @Test
    fun anOutputClosedBeforeItSoundedHasNotSounded() {
        open()
        released = true
        assertFalse(outputs.hasSounded())
    }
}
