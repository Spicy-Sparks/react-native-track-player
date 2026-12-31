package com.lovegaoshi.kotlinaudio.player.components

import android.content.Context
import android.media.AudioTrack
import androidx.media3.common.AudioAttributes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import java.nio.ByteBuffer

/** Which skip the song in one player was started for. Written on the main thread. */
class SwitchHold(val intents: SwitchIntents = SwitchIntents.shared) {
    @Volatile
    var startedFor = 0L
        private set

    /** [switchAt]: the skip this song answers, when JS knows it. Otherwise it is chosen now. */
    fun startsFor(switchAt: Long?) {
        startedFor = switchAt ?: intents.now()
    }
}

/** Remembers the output the sink opened last, to tell a song that sounds from one that does not. */
@UnstableApi
class LastAudioTrackProvider(
    private val opener: DefaultAudioSink.AudioTrackProvider = DefaultAudioSink.AudioTrackProvider.DEFAULT,
    private val headOf: (AudioTrack) -> Int = { it.playbackHeadPosition },
) : DefaultAudioSink.AudioTrackProvider {
    private var track: AudioTrack? = null
    private var sounded = false

    override fun getAudioTrack(
        config: AudioSink.AudioTrackConfig,
        attributes: AudioAttributes,
        audioSessionId: Int,
        context: Context?,
    ): AudioTrack = opener.getAudioTrack(config, attributes, audioSessionId, context).also {
        track = it
        sounded = false
    }

    fun forget() {
        track = null
        sounded = false
    }

    /** Kept once true: an output that has played to its end counts from 0 again. */
    fun hasSounded(): Boolean {
        if (sounded) return true
        sounded = try {
            track?.let(headOf) ?: 0
        } catch (released: IllegalStateException) {
            // The sink closed it on its own (a change of format): what follows has not sounded yet.
            0
        } != 0
        return sounded
    }
}

/**
 * Keeps a song silent while a newer skip is on its way to replace it.
 *
 * Only its first sound is held: a song already heard plays on until the next one takes over. One
 * caught as it starts stays held, whatever little of it came out before the output stopped. The
 * player itself is not paused, so neither JS nor the media session see a pause nobody asked for;
 * its position waits at the start. The hold ends by itself: the next song takes the output, or the
 * skip expires (SwitchIntents) and the song starts.
 *
 * SwitchHold moves to the next song a moment before the output does, with the old one still in here.
 * So a held song is judged by the skip it was held for until the output is emptied (flush).
 *
 * All calls come from the playback thread. While a song waits for its output, ExoPlayer asks every
 * 10 ms (handleBuffer, hasPendingData), which is when a hold is taken up or let go.
 */
@UnstableApi
class SwitchHoldAudioSink(
    sink: AudioSink,
    private val hold: SwitchHold,
    private val hasSounded: () -> Boolean,
    private val onFlushed: () -> Unit = {},
) : ForwardingAudioSink(sink) {
    private var wanted = false
    private var held = false
    private var heldFor = 0L

    private fun mustWait(): Boolean {
        if (held) return hold.intents.supersedes(heldFor)
        // Asked also when no skip is waiting: at its end the output no longer knows.
        if (hasSounded()) return false
        heldFor = hold.startedFor
        return hold.intents.supersedes(heldFor)
    }

    private fun settle() {
        if (!wanted) return
        val wait = mustWait()
        if (wait == held) return
        held = wait
        if (wait) super.pause() else super.play()
    }

    override fun play() {
        wanted = true
        held = false
        held = mustWait()
        if (!held) super.play()
    }

    override fun pause() {
        wanted = false
        held = false
        super.pause()
    }

    override fun handleBuffer(
        buffer: ByteBuffer,
        presentationTimeUs: Long,
        encodedAccessUnitCount: Int,
    ): Boolean {
        // Before the sink: with `play` already given, it starts a new output by itself in here.
        settle()
        return super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
    }

    override fun hasPendingData(): Boolean {
        settle()
        return super.hasPendingData()
    }

    override fun flush() {
        onFlushed()
        heldFor = hold.startedFor
        super.flush()
    }

    override fun reset() {
        onFlushed()
        wanted = false
        held = false
        super.reset()
    }
}
