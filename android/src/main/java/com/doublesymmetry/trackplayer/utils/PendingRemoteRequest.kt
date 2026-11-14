package com.doublesymmetry.trackplayer.utils

import android.os.Bundle
import android.os.SystemClock

/**
 * The latest remote request that asks for something to play (a song or a
 * search picked in Android Auto, a voice request, a media resumption), kept
 * until JS has claimed it.
 *
 * A request that itself starts the process reaches MusicService before any JS
 * exists, and one made while JS is still starting comes before its listeners:
 * either way the event is emitted into nothing. In the car that read as a tap
 * that did nothing (the second one played), and "start music automatically"
 * never did on a cold start. So each one is also kept here, numbered
 * (`requestSeq` in its payload): JS claims each one it handles, and on start,
 * once its listeners are up, takes the one still unclaimed, if it is recent.
 *
 * Only the latest one: an older request was overtaken by it. A JS that knows
 * nothing of this (an older bundle) changes nothing: the events go out as
 * before, and an unclaimed request is simply never taken.
 */
object PendingRemoteRequest {
    /** Older than this, a request is not acted on: the listener has moved on. */
    private const val MAX_AGE_MS = 30_000L

    const val SEQ_KEY = "requestSeq"

    private var lastSeq = 0
    private var pending: Bundle? = null
    private var pendingEvent: String? = null
    private var pendingAt = 0L

    /** Keeps the request and returns its payload, numbered, to emit. */
    @JvmStatic
    @Synchronized
    fun record(event: String, data: Bundle): Bundle {
        lastSeq += 1
        val numbered = Bundle(data).apply { putInt(SEQ_KEY, lastSeq) }
        pending = numbered
        pendingEvent = event
        pendingAt = SystemClock.elapsedRealtime()
        return numbered
    }

    /** JS has handled the request with this number: nothing is left to take for it. */
    @JvmStatic
    @Synchronized
    fun claim(seq: Int) {
        if (pending?.getInt(SEQ_KEY) == seq) clear()
    }

    /**
     * The request still unclaimed, as (event, payload), if it is recent enough to
     * act on. Taking it clears it.
     */
    @JvmStatic
    @Synchronized
    fun take(): Pair<String, Bundle>? {
        val data = pending ?: return null
        val event = pendingEvent ?: return null
        val age = SystemClock.elapsedRealtime() - pendingAt
        clear()
        return if (age <= MAX_AGE_MS) Pair(event, data) else null
    }

    private fun clear() {
        pending = null
        pendingEvent = null
        pendingAt = 0L
    }
}
