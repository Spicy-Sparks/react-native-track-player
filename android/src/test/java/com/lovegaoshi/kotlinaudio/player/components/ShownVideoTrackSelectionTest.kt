package com.lovegaoshi.kotlinaudio.player.components

import android.content.Context
import android.net.Uri
import android.os.Handler
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.FileDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.upstream.BandwidthMeter
import androidx.media3.test.utils.FakeAudioRenderer
import androidx.media3.test.utils.FakeClock
import androidx.media3.test.utils.FakeVideoRenderer
import androidx.media3.test.utils.TestExoPlayerBuilder
import androidx.media3.test.utils.robolectric.TestPlayerRunHelper.advance
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * A song whose HLS stream carries video in three sizes and the audio apart, as YouTube's do,
 * played by a real ExoPlayer: one minute, in segments of 4 s.
 */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ShownVideoTrackSelectionTest {
    private val context: Context = RuntimeEnvironment.getApplication()

    /** Every segment asked for, as "file@first byte". */
    private val requests = CopyOnWriteArrayList<String>()

    @Volatile
    private var videoShown = false
    private var player: ExoPlayer? = null
    private val stalls = ArrayList<Long>()

    /** The link, in bit/s. The renditions take 100, 200 and 300 kbit/s. */
    private val link = object : BandwidthMeter {
        @Volatile
        var bitrate = 10_000_000L
        override fun getBitrateEstimate() = bitrate
        override fun getTransferListener(): TransferListener? = null
        override fun addEventListener(handler: Handler, listener: BandwidthMeter.EventListener) = Unit
        override fun removeEventListener(listener: BandwidthMeter.EventListener) = Unit
    }

    private fun play(): ExoPlayer {
        val files = ResolvingDataSource.Factory(FileDataSource.Factory()) { spec ->
            val name = spec.uri.lastPathSegment!!
            if (name.endsWith(".mp4") && spec.position > 0) requests += "${name.removeSuffix(".mp4")}@${spec.position}"
            spec
        }
        val clock = FakeClock(/* isAutoAdvancing = */ true)
        val player = TestExoPlayerBuilder(context)
            .setClock(clock)
            .setBandwidthMeter(link)
            .setTrackSelector(DefaultTrackSelector(context, ShownVideoTrackSelectionFactory(clock) { videoShown }))
            .setMediaSourceFactory(HlsMediaSource.Factory(files))
            .setRenderersFactory { handler, video, audio, _, _ ->
                val events = clock.createHandler(handler.looper, null)
                arrayOf(FakeVideoRenderer(events, video), FakeAudioRenderer(events, audio))
            }
            .build()
        this.player = player
        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_BUFFERING && player.currentPosition > 0) stalls += player.currentPosition
            }
        })
        val master = javaClass.getResource("/hls/master.m3u8")!!
        player.setMediaItem(MediaItem.fromUri(Uri.parse(master.toString())))
        player.prepare()
        player.play()
        return player
    }

    @After
    fun release() {
        player?.release()
    }

    private fun asked(rendition: String) = requests.filter { it.startsWith("$rendition@") }

    private fun assertAudioUntouched() {
        assertEquals("audio segments asked for twice", asked("audio").distinct(), asked("audio"))
        assertEquals("silences", emptyList<Long>(), stalls)
    }

    @Test
    fun `without a view only the smallest video is downloaded`() {
        val player = play()
        advance(player).untilState(Player.STATE_ENDED)
        assertEquals(15, asked("low").size)
        assertTrue(requests.toString(), asked("mid").isEmpty() && asked("high").isEmpty())
        assertAudioUntouched()
    }

    @Test
    fun `with a view on from the start the video is taken at its best`() {
        videoShown = true
        val player = play()
        advance(player).untilState(Player.STATE_ENDED)
        assertEquals(15, asked("high").size)
        assertTrue(requests.toString(), asked("low").isEmpty())
        assertAudioUntouched()
    }

    @Test
    fun `a view that appears sharpens the video and leaves the audio alone`() {
        val player = play()
        advance(player).untilPosition(0, 10_000)
        videoShown = true
        advance(player).untilPosition(0, 22_000)
        assertEquals(72, player.videoFormat?.height)
        advance(player).untilState(Player.STATE_ENDED)
        assertAudioUntouched()
    }

    @Test
    fun `a view that goes away and comes back never touches the audio`() {
        videoShown = true
        val player = play()
        for (position in 5_000L..50_000L step 5_000L) {
            advance(player).untilPosition(0, position)
            videoShown = !videoShown
        }
        advance(player).untilState(Player.STATE_ENDED)
        assertTrue(requests.toString(), asked("low").isNotEmpty() && asked("high").isNotEmpty())
        assertAudioUntouched()
    }

    @Test
    fun `the video steps down even with a long buffer`() {
        videoShown = true
        val player = play()
        advance(player).untilPosition(0, 3_000)
        videoShown = false
        val before = requests.size
        advance(player).untilState(Player.STATE_ENDED)
        val after = requests.drop(before).filterNot { it.startsWith("audio@") }
        assertTrue("$after", after.isNotEmpty() && after.all { it.startsWith("low@") })
        assertAudioUntouched()
    }

    @Test
    fun `a view that appears while the song is still loading sharpens it too`() {
        val player = play()
        advance(player).untilPosition(0, 100)
        videoShown = true
        advance(player).untilPosition(0, 13_000)
        assertEquals(72, player.videoFormat?.height)
        assertAudioUntouched()
    }

    // What is thrown away has to be there again in 8 s, or the music stops.
    @Test
    fun `a weak link keeps the small video already downloaded`() {
        link.bitrate = 250_000
        val player = play()
        advance(player).untilPosition(0, 6_000)
        videoShown = true
        advance(player).untilPosition(0, 14_000)
        assertEquals(asked("low").distinct(), asked("low"))
        assertTrue(requests.toString(), asked("mid").isEmpty() && asked("high").isEmpty())

        link.bitrate = 10_000_000
        advance(player).untilPosition(0, 26_000)
        assertEquals("it sharpens when the link recovers", 72, player.videoFormat?.height)
        assertAudioUntouched()
    }
}
