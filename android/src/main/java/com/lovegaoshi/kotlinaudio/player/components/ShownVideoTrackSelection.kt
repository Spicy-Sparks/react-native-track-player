package com.lovegaoshi.kotlinaudio.player.components

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.TrackGroup
import androidx.media3.common.util.Clock
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.source.chunk.MediaChunk
import androidx.media3.exoplayer.source.chunk.MediaChunkIterator
import androidx.media3.exoplayer.trackselection.AdaptiveTrackSelection
import androidx.media3.exoplayer.upstream.BandwidthMeter
import com.google.common.collect.ImmutableList

/**
 * Holds a video to its smallest rendition while no view shows it, and lets it adapt while one
 * does. A stream can be an HLS master whose every variant carries video: with nothing on screen
 * ExoPlayer still picked the best, 1080p at ~5 Mbit/s for a song in audio mode, which a mobile
 * link cannot keep up with, so the song kept stopping to buffer.
 *
 * The choice is made here, segment by segment, and not in the player's TrackSelectionParameters.
 * Changing those selects the tracks again, and the HLS source then throws away all it has
 * buffered, audio included: the song went silent for about a second whenever the view came or went.
 *
 * @param videoShown Whether a view shows the video. Asked on the playback thread.
 */
@UnstableApi
class ShownVideoTrackSelectionFactory(
    private val clock: Clock = Clock.DEFAULT,
    private val videoShown: () -> Boolean,
) : AdaptiveTrackSelection.Factory() {

    override fun createAdaptiveTrackSelection(
        group: TrackGroup,
        tracks: IntArray,
        type: Int,
        bandwidthMeter: BandwidthMeter,
        adaptationCheckpoints: ImmutableList<AdaptiveTrackSelection.AdaptationCheckpoint>,
    ): AdaptiveTrackSelection =
        if (group.type == C.TRACK_TYPE_VIDEO) {
            ShownVideoTrackSelection(group, tracks, type, bandwidthMeter, adaptationCheckpoints, clock, videoShown)
        } else {
            super.createAdaptiveTrackSelection(group, tracks, type, bandwidthMeter, adaptationCheckpoints)
        }
}

@UnstableApi
private class ShownVideoTrackSelection(
    group: TrackGroup,
    tracks: IntArray,
    type: Int,
    bandwidthMeter: BandwidthMeter,
    adaptationCheckpoints: List<AdaptationCheckpoint>,
    clock: Clock,
    private val videoShown: () -> Boolean,
) : AdaptiveTrackSelection(
    group,
    tracks,
    type,
    bandwidthMeter,
    RISE_AFTER_MS,
    DEFAULT_MAX_DURATION_FOR_QUALITY_DECREASE_MS.toLong(),
    DEFAULT_MIN_DURATION_TO_RETAIN_AFTER_DISCARD_MS.toLong(),
    DEFAULT_MAX_WIDTH_TO_DISCARD,
    DEFAULT_MAX_HEIGHT_TO_DISCARD,
    DEFAULT_BANDWIDTH_FRACTION,
    DEFAULT_BUFFERED_FRACTION_TO_LIVE_EDGE_FOR_QUALITY_INCREASE,
    adaptationCheckpoints,
    clock,
) {
    private companion object {
        /** How much has to be buffered to take a better rendition for the next segment. */
        const val RISE_AFTER_MS = 4_000L

        /**
         * How much of the small rendition is still played once a view shows the video. The music
         * stops if the better one, its playlist and then a segment, is not there by then.
         */
        const val SHARPEN_AFTER_MS = 8_000L

        /** Marks the segments picked while nothing showed the video. */
        val HELD = Any()
    }

    private var shown = false
    private var retainAfterDiscardUs = 0L

    // A rendition above this bitrate is taken only if it downloads in half the usual time.
    private var riseWithCareFrom = Int.MAX_VALUE

    // With no rendition to its liking, the selection takes the smallest one.
    override fun canSelectFormat(format: Format, trackBitrate: Int, effectiveBitrate: Long): Boolean =
        shown && super.canSelectFormat(
            format,
            trackBitrate,
            if (format.bitrate > riseWithCareFrom) effectiveBitrate / 2 else effectiveBitrate,
        )

    override fun getSelectionData(): Any? = if (shown) null else HELD

    override fun updateSelectedTrack(
        playbackPositionUs: Long,
        bufferedDurationUs: Long,
        availableDurationUs: Long,
        queue: List<MediaChunk>,
        mediaChunkIterators: Array<MediaChunkIterator>,
    ) {
        shown = videoShown()
        // Below the buffer ExoPlayer itself waits for before it takes a better rendition.
        val short = bufferedDurationUs < DEFAULT_MIN_DURATION_FOR_QUALITY_INCREASE_MS * 1_000L
        riseWithCareFrom = queue.lastOrNull()?.trackFormat?.bitrate?.takeIf { short } ?: Int.MAX_VALUE
        // A long buffer puts off the step down, for good if it stays long.
        val buffered = if (shown) bufferedDurationUs else 0L
        super.updateSelectedTrack(playbackPositionUs, buffered, availableDurationUs, queue, mediaChunkIterators)
    }

    // Once a view shows the video, the small segments still ahead are replaced without waiting
    // for the usual 25 s to play, which is what a change of bandwidth keeps.
    override fun evaluateQueueSize(playbackPositionUs: Long, queue: List<MediaChunk>): Int {
        shown = videoShown()
        val held = if (shown) queue.lastOrNull { it.trackSelectionData === HELD } else null
        val sharpenAfterUs = held?.let { maxOf(SHARPEN_AFTER_MS * 1_000, it.endTimeUs - it.startTimeUs) } ?: 0L
        if (held != null && held.startTimeUs - playbackPositionUs >= sharpenAfterUs) {
            retainAfterDiscardUs = sharpenAfterUs
            riseWithCareFrom = held.trackFormat.bitrate
        } else {
            retainAfterDiscardUs = super.getMinDurationToRetainAfterDiscardUs()
            riseWithCareFrom = Int.MAX_VALUE
        }
        return super.evaluateQueueSize(playbackPositionUs, queue)
    }

    override fun getMinDurationToRetainAfterDiscardUs(): Long = retainAfterDiscardUs
}
