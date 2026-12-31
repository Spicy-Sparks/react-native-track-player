package com.lovegaoshi.kotlinaudio.player.components

import androidx.media3.exoplayer.audio.AudioSink
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SwitchHoldAudioSinkTest {
    private var now = 10_000L
    private val intents = SwitchIntents { now }
    private val hold = SwitchHold(intents)
    private var sounded = false

    /** What reaches the real output. It starts by itself in handleBuffer once told to play, as media3's does. */
    private val calls = mutableListOf<String>()
    private var playing = false
    private val output = Proxy.newProxyInstance(
        AudioSink::class.java.classLoader, arrayOf(AudioSink::class.java)
    ) { _, method, _ ->
        when (method.name) {
            "play" -> { calls += "play"; playing = true; null }
            "pause" -> { calls += "pause"; playing = false; null }
            "flush", "reset" -> { calls += method.name; null }
            "handleBuffer" -> { if (playing) sounded = true; true }
            "hasPendingData" -> true
            else -> null
        }
    } as AudioSink
    private val sink = SwitchHoldAudioSink(output, hold, { sounded }, { sounded = false })

    private fun buffer() = sink.handleBuffer(ByteBuffer.allocate(4), 0, 1)

    @Test
    fun aSongNobodyReplacedStartsAtOnce() {
        hold.startsFor(intents.noteCommand())
        sink.play()
        buffer()
        assertEquals(listOf("play"), calls)
        assertTrue(sounded)
    }

    /** The song of the first of two quick skips: JS starts it, Android already knows better. */
    @Test
    fun aSongAlreadyReplacedStaysSilentAndTheNextOneStarts() {
        val first = intents.noteCommand()
        now += 140
        val second = intents.noteCommand()
        hold.startsFor(first)
        sink.play()
        repeat(5) { buffer(); sink.hasPendingData() }
        assertEquals("no sound, and the player is not told of a pause", emptyList<String>(), calls)

        // The next song is announced while the old one is still in the output.
        hold.startsFor(second)
        repeat(3) { buffer(); sink.hasPendingData() }
        assertEquals("the old song is not let out by the arrival of the next", emptyList<String>(), calls)

        sink.flush()
        buffer()
        assertEquals(listOf("flush", "play"), calls)
        assertTrue(sounded)
    }

    /** The skip lands between the start and the first sound: the output is stopped before it is heard. */
    @Test
    fun aSongReplacedBeforeItsFirstSoundIsStopped() {
        hold.startsFor(intents.noteCommand())
        sink.play()
        now += 20
        intents.noteCommand()
        buffer()
        assertEquals(listOf("play", "pause"), calls)
        assertEquals(false, sounded)
    }

    /** The output counts a few ms more before it stops: not a reason to let the old song out again. */
    @Test
    fun aSongCaughtAsItStartsStaysSilent() {
        hold.startsFor(intents.noteCommand())
        sink.play()
        now += 20
        intents.noteCommand()
        buffer()
        sounded = true
        buffer()
        sink.hasPendingData()
        assertEquals(listOf("play", "pause"), calls)
    }

    @Test
    fun aFingerThatSlidOffLetsTheSongStart() {
        hold.startsFor(intents.noteCommand())
        now += 20
        intents.noteTouch(now)
        sink.play()
        buffer()
        intents.dropTouch()
        buffer()
        assertEquals(listOf("play"), calls)
    }

    /** What is already heard plays on until the next song takes over. */
    @Test
    fun aSongAlreadyHeardIsNotCut() {
        hold.startsFor(intents.noteCommand())
        sink.play()
        buffer()
        now += 5000
        intents.noteCommand()
        buffer()
        sink.hasPendingData()
        assertEquals(listOf("play"), calls)
    }

    @Test
    fun aSkipThatLedNowhereLetsTheSongStart() {
        hold.startsFor(intents.now())
        now += 10
        intents.noteTouch(now)
        sink.play()
        now += SwitchIntents.HOLD_MS
        sink.hasPendingData()
        assertEquals(listOf("play"), calls)
    }

    /** Three quick skips: the second song is replaced too, before it had a chance to sound. */
    @Test
    fun aNextSongReplacedInTurnIsHeldAsWell() {
        val first = intents.noteCommand()
        now += 100
        val second = intents.noteCommand()
        hold.startsFor(first)
        sink.play()
        buffer()
        now += 100
        val third = intents.noteCommand()
        hold.startsFor(second)
        sink.flush()
        buffer()
        assertEquals(listOf("flush"), calls)
        hold.startsFor(third)
        buffer()
        sink.flush()
        buffer()
        assertEquals(listOf("flush", "flush", "play"), calls)
    }

    /** The next song never arrives: the held one still starts when the skip expires. */
    @Test
    fun aHoldEndsAlsoWhenTheNextSongWasAnnounced() {
        val first = intents.noteCommand()
        now += 100
        val second = intents.noteCommand()
        hold.startsFor(first)
        sink.play()
        hold.startsFor(second)
        buffer()
        now += SwitchIntents.HOLD_MS
        sink.hasPendingData()
        assertEquals(listOf("play"), calls)
    }

    /** The listener pauses while the song is held: when the hold ends nothing may start it. */
    @Test
    fun aPauseDuringTheHoldStands() {
        hold.startsFor(intents.now())
        now += 10
        intents.noteTouch(now)
        sink.play()
        sink.pause()
        now += SwitchIntents.HOLD_MS
        buffer()
        sink.hasPendingData()
        assertEquals(listOf("pause"), calls)
    }

    /** Previous on a song well under way: a seek to its start, which opens a new output. */
    @Test
    fun theSameSongFromItsStartIsNotHeld() {
        hold.startsFor(intents.now())
        sink.play()
        buffer()
        now += 8000
        intents.noteTouch(now)
        intents.clear()
        sink.flush()
        buffer()
        assertEquals(listOf("play", "flush"), calls)
    }
}
