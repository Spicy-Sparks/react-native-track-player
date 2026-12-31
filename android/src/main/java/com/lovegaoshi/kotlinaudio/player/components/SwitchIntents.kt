package com.lovegaoshi.kotlinaudio.player.components

import android.os.SystemClock

/**
 * The newest Next or Previous the listener gave, as soon as Android has it.
 *
 * JS decides which song a skip plays, and learns of the skip some tens of ms after Android does.
 * In that gap it can still start the song of the skip before: one that was already replaced comes
 * out for a moment. So the skip is noted here first, and a start that belongs to an older one is
 * held at the audio output while it is still silent (SwitchHoldAudioSink).
 *
 * Times are SystemClock.uptimeMillis(), the clock Android stamps touches with. They are the only
 * identity a skip has: `remote-next` carries its own to JS, a touch is read by JS on the same
 * clock, and the load that answers it brings the time back (Track `switchAt`).
 */
class SwitchIntents(private val clock: () -> Long = SystemClock::uptimeMillis) {
    @Volatile
    private var latest = 0L

    /** The last touch noted, and the skip that was the newest before it. */
    private var touch = 0L
    private var beforeTouch = 0L

    fun now(): Long = clock()

    /** A Next or Previous from the notification, a headset or a car. Returns its own time. */
    @Synchronized
    fun noteCommand(): Long {
        latest = maxOf(clock(), latest + 1)
        return latest
    }

    /** A finger on the Next or Previous button of the app, down at [at]. */
    @Synchronized
    fun noteTouch(at: Long) {
        if (at <= latest) return
        beforeTouch = latest
        touch = at
        latest = at
    }

    /** That finger slid off, or dragged the player instead: no skip comes of it. */
    @Synchronized
    fun dropTouch() {
        if (latest == touch) latest = beforeTouch
    }

    /** The listener asked for the song that is there (a seek): nothing is on its way. */
    @Synchronized
    fun clear() {
        latest = 0L
    }

    /**
     * Whether the listener has skipped again since [startedFor]. A skip that led nowhere (the end
     * of the queue) must not keep a song silent, so it only counts for [HOLD_MS].
     */
    fun supersedes(startedFor: Long): Boolean {
        val newest = latest
        return newest > startedFor && clock() - newest < HOLD_MS
    }

    companion object {
        const val HOLD_MS = 1500L

        /** One listener, one process: the touch view, the service and the players share it. */
        val shared = SwitchIntents()
    }
}
