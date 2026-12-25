package com.doublesymmetry.trackplayer.service

import android.annotation.SuppressLint
import java.util.concurrent.atomic.AtomicInteger
import android.app.*
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.Debug
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.KeyEvent
import android.view.ViewConfiguration
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import androidx.annotation.MainThread
import androidx.annotation.OptIn
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.media3.session.DefaultMediaNotificationProvider
import com.doublesymmetry.trackplayer.R
import androidx.media.utils.MediaConstants
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.CacheBitmapLoader
import androidx.media3.session.LibraryResult
import androidx.media3.common.MediaItem
import androidx.media3.common.util.BitmapLoader
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.PlaybackLooperProvider
import androidx.media3.exoplayer.RenderersFactory
import androidx.media3.exoplayer.metadata.MetadataRenderer
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionCommands
import androidx.media3.session.SessionResult
import com.lovegaoshi.kotlinaudio.models.*
import com.lovegaoshi.kotlinaudio.player.QueuedAudioPlayer
import com.doublesymmetry.trackplayer.HeadlessJsMediaService
import com.doublesymmetry.trackplayer.extensions.NumberExt.Companion.toMilliseconds
import com.doublesymmetry.trackplayer.extensions.NumberExt.Companion.toSeconds
import com.doublesymmetry.trackplayer.extensions.asLibState
import com.doublesymmetry.trackplayer.extensions.find
import com.doublesymmetry.trackplayer.model.MetadataAdapter
import com.doublesymmetry.trackplayer.model.PlaybackMetadata
import com.doublesymmetry.trackplayer.model.Track
import com.doublesymmetry.trackplayer.model.TrackAudioItem
import com.doublesymmetry.trackplayer.module.MusicEvents
import com.doublesymmetry.trackplayer.module.MusicEvents.Companion.METADATA_PAYLOAD_KEY
import com.doublesymmetry.trackplayer.R as TrackPlayerR
import com.doublesymmetry.trackplayer.utils.AppForegroundTracker
import com.doublesymmetry.trackplayer.utils.AutoConnectionDetector
import com.doublesymmetry.trackplayer.utils.PendingRemoteRequest
import com.doublesymmetry.trackplayer.utils.BundleUtils
import com.doublesymmetry.trackplayer.utils.BundleUtils.setRating
import com.doublesymmetry.trackplayer.utils.CoilBitmapLoader
import com.doublesymmetry.trackplayer.utils.buildMediaItem
import com.doublesymmetry.trackplayer.video.TrackPlayerVideoView
import com.facebook.react.bridge.Arguments
import com.facebook.react.jstasks.HeadlessJsTaskConfig
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import androidx.media3.common.PlaybackException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.flow
import timber.log.Timber
import java.util.concurrent.TimeUnit
import androidx.core.net.toUri

@OptIn(UnstableApi::class)
@MainThread
class MusicService : HeadlessJsMediaService() {
    companion object {
        @JvmStatic
        var instance: MusicService? = null
            private set
        const val EMPTY_NOTIFICATION_ID = 1

        // Action for a host app that starts this service with Context.startForegroundService()
        // (a home-screen widget playing without UI). It tells onStartCommand that the system now
        // waits for a startForeground(), which an action-less start cannot: media3 also starts
        // the service with an action-less intent, after it has already promoted.
        const val ACTION_FOREGROUND_START = "com.doublesymmetry.trackplayer.FOREGROUND_START"

        // Every placeholder ExoPlayer in the process shares this one playback thread. Built
        // per player, each placeholder owns an "ExoPlayer:Playback" thread for as long as it
        // lives, so any placeholder that outlives its service leaks a thread — on the low-RAM
        // Android TV boxes that is what eSound vc 836-843 died of (OutOfMemoryError in
        // pthread_create, PlaybackLooperProvider.obtainLooper, from onCreate). The placeholder
        // never plays anything, so sharing costs nothing. media3's provider is reference
        // counted: the thread starts with the first placeholder and quits with the last.
        private val placeholderLooperProvider = PlaybackLooperProvider()

        // The placeholder gets one renderer, the cheapest there is, instead of the default set.
        // ExoPlayer refuses to build with none, and the defaults (MediaCodec audio and video
        // renderers, the video frame-release helper with its VSync thread, text, image, camera
        // motion) are what onCreate spent its time on in a cold start that no JS asked for: a
        // controller bind or a media button starting the process. On low-end Android TV boxes
        // that start ran out of time inside ExoPlayer.Builder.build(), in
        // DefaultRenderersFactory.buildVideoRenderers (eSound vc 851, "Executing service
        // MusicService" ANRs, ~460 users in Nov 2026). Nothing is ever rendered by the
        // placeholder: controllers' media is refused until setupPlayer() swaps the real player in
        // (onAddMediaItems), and playback is that player's job.
        private val placeholderRenderers = RenderersFactory { eventHandler, _, _, _, metadataOutput ->
            arrayOf(MetadataRenderer(metadataOutput, eventHandler.looper))
        }

        // Timber keeps every planted tree in a process-wide list. Planting one per onCreate
        // grew it by one tree per service lifecycle, and each log line then ran through all.
        private var debugTreePlanted = false

        // ActivityManager kills a service started with startForegroundService() if it has not
        // called startForeground() within 5s (ActiveServices.SERVICE_START_FOREGROUND_TIMEOUT).
        // Kept slightly under that so an expired start is never honoured after the fact.
        private const val FOREGROUND_START_DEADLINE_MS = 4_500L

        // When media3 has not promoted by itself this long after a deferred start, we post the
        // placeholder ourselves. Comfortably inside the 5s deadline, late enough that media3 wins
        // the race whenever it actually has content to show.
        private const val FOREGROUND_PROMOTE_FALLBACK_MS = 3_000L

        // How long the placeholder may stand before we conclude nothing is coming. The placeholder
        // exists only to satisfy the system's startForeground() deadline; if playback has not begun
        // by now, media3 has nothing to render over it and holding it would leave the user an
        // undismissable notification for a player that is not playing.
        private const val PLACEHOLDER_MAX_AGE_MS = 10_000L

        // The longest a start may keep the placeholder, whatever it is still waiting for: past this
        // the song does not come, and nothing else would take the placeholder down.
        private const val PLACEHOLDER_LONGEST_MS = 60_000L
        private const val PLACEHOLDER_CHECK_MS = 1_000L

        // Gemini and the Google Assistant ask from here, in the car and on the phone.
        private const val GOOGLE_APP = "com.google.android.googlequicksearchbox"

        const val STATE_KEY = "state"
        const val ERROR_KEY  = "error"
        const val EVENT_KEY = "event"
        const val DATA_KEY = "data"
        const val TRACK_KEY = "track"
        const val NEXT_TRACK_KEY = "nextTrack"
        const val POSITION_KEY = "position"
        const val DURATION_KEY = "duration"
        const val BUFFERED_POSITION_KEY = "buffered"

        const val TASK_KEY = "TrackPlayer"

        const val MIN_BUFFER_KEY = "minBuffer"
        const val MAX_BUFFER_KEY = "maxBuffer"
        const val PLAY_BUFFER_KEY = "playBuffer"
        const val BACK_BUFFER_KEY = "backBuffer"

        const val FORWARD_JUMP_INTERVAL_KEY = "forwardJumpInterval"
        const val BACKWARD_JUMP_INTERVAL_KEY = "backwardJumpInterval"
        const val PROGRESS_UPDATE_EVENT_INTERVAL_KEY = "progressUpdateEventInterval"

        const val MAX_CACHE_SIZE_KEY = "maxCacheSize"

        const val ANDROID_OPTIONS_KEY = "android"

        const val CUSTOM_ACTIONS_KEY = "customActions"
        const val CUSTOM_ACTIONS_LIST_KEY = "customActionsList"

        const val STOPPING_APP_PAUSES_PLAYBACK_KEY = "stoppingAppPausesPlayback"
        const val APP_KILLED_PLAYBACK_BEHAVIOR_KEY = "appKilledPlaybackBehavior"
        const val AUDIO_OFFLOAD_KEY = "audioOffload"
        const val SHUFFLE_KEY = "shuffle"
        const val STOP_FOREGROUND_GRACE_PERIOD_KEY = "stopForegroundGracePeriod"
        const val PAUSE_ON_INTERRUPTION_KEY = "alwaysPauseOnInterruption"
        const val STRICT_AUDIO_FOCUS_KEY = "strictAudioFocus"
        const val AUTO_UPDATE_METADATA = "autoUpdateMetadata"
        const val AUTO_HANDLE_INTERRUPTIONS = "autoHandleInterruptions"
        const val USE_FFT_PROCESSOR = "useFFTProcessor"
        const val ANDROID_AUDIO_CONTENT_TYPE = "androidAudioContentType"
        const val IS_FOCUS_LOSS_PERMANENT_KEY = "permanent"
        const val IS_PAUSED_KEY = "paused"

        const val PARSE_EMBEDDED_ARTWORK = "androidParseEmbeddedArtwork"
        const val HANDLE_NOISY = "androidHandleAudioBecomingNoisy"
        const val CROSSFADE = "crossfade"
        const val ALWAYS_SHOW_NEXT = "androidAlwaysShowNext"
        const val SKIP_SILENCE = "androidSkipSilence"
        const val WAKE_MODE = "androidWakeMode"

        const val AA_FOR_YOU_KEY = "for-you"
        const val AA_ROOT_KEY = "/"
        const val BROWSE_PENDING_TIMEOUT_MS = 15_000L
        const val BROWSE_FINAL_LEAD_MS = 3_000L
        val BROWSE_RETRY_DELAYS_MS = listOf(2_500L, 6_000L)

        const val DEFAULT_JUMP_INTERVAL = 15.0
        const val DEFAULT_STOP_FOREGROUND_GRACE_PERIOD = 5

        // media3 keeps a process-wide map of live MediaSession ids and refuses a duplicate
        // ("Session ID must be unique"). It registers the id BEFORE building the session's
        // internals, and never unregisters it if that build throws. A rebuild that fails inside
        // onGetSession (ensureMediaSession) is swallowed by media3's MediaSessionServiceStub
        // ("Failed to add a session to session service"), so the default id "" stays taken for
        // the life of the process, and the next MusicService.onCreate dies on it (Lyra vc 78,
        // API 28-36). The counter is process-wide: only the first session built in a process
        // keeps the default id; every later build — an ensureMediaSession rebuild, or the session
        // of any later MusicService in the same process — gets "trackplayer.<n>". The id is never
        // shown to a controller: Android Auto, media buttons and the notification follow the
        // session and its token, not this string.
        private val sessionBuilds = AtomicInteger(0)
        private const val SESSION_ID_PREFIX = "trackplayer."

        // A failed rebuild still leaves a half-built session behind (it holds this service as
        // its context, and may hold a system-side session). If whatever made it fail keeps
        // failing, a controller that keeps reconnecting must not pile those up: rebuilds are
        // spaced out and, after a few consecutive failures, given up for this service instance.
        private const val MAX_SESSION_REBUILD_FAILURES = 3
        private const val SESSION_REBUILD_BACKOFF_MS = 2_000L
    }
    private lateinit var player: QueuedAudioPlayer
    // Expose the internal QueuedAudioPlayer instance for other classes (e.g. TrackPlayerVideoView)
    val audioPlayer: QueuedAudioPlayer
        get() = player
    private val binder = MusicBinder()
    private val scope = MainScope()
    private lateinit var fakePlayer: ExoPlayer
    private var fakePlayerReleased = false
    private lateinit var coldPlayer: ColdPlayer
    private lateinit var mediaSession: MediaLibrarySession
    private var progressUpdateJob: Job? = null
    var mediaTree: Map<String, List<MediaItem>> = HashMap()
    var mediaTreeStyle: List<Int> = listOf(
        MediaConstants.DESCRIPTION_EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM,
        MediaConstants.DESCRIPTION_EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM)
    private var sessionCommands: SessionCommands? = null
    private var playerCommands: Player.Commands? = null
    // The session's media button preferences: every button the app declares,
    // each carrying the slots it may take. A button whose capability is not in
    // `notificationCapabilities` is marked overflow-only, which keeps it out of
    // the compact notification while Android Auto — which renders every action —
    // still shows it. One list, because the platform session the car reads is
    // built from the session-wide one; a per-controller layout never reaches it.
    private var customLayout: List<CommandButton> = listOf()
    private var customActionButtons: List<CommandButton> = listOf()
    private var sessionCapabilities: List<Capability> = emptyList()
    private var lastWake: Long = 0
    private var shuffleState: Boolean = false
    private var heartState: Boolean = false
    private var notificationCapabilities: List<Capability> = emptyList()
    var searchResults: List<MediaItem> = listOf()
    var searchBrowser: MediaSession.ControllerInfo? = null
    var searchQuery: String = ""
    var lastConnectedPackage: String = ""

    // A car that asks for a node the JS side has not built yet must not be told
    // "this node is empty": Android Auto caches that answer and shows "No items"
    // for good. It happens every cold start — the car restores the screen it was
    // on, the service answers before React is up, and the browse event it emits
    // goes nowhere because no JS listener exists yet. So an unbuilt node is held
    // open until setBrowseTree delivers it, and the event is emitted again: when
    // setBrowseTree first shows a listener is there, and on a native schedule,
    // because a first build on a cold start often fails and JS timers do not run
    // while the app has no foreground (React Native drives them from frames). The
    // last emission, just before the car is answered with what exists, carries
    // `final` so JS publishes even an error rather than leaving the node empty.
    private val pendingChildren =
        HashMap<String, MutableList<SettableFuture<LibraryResult<ImmutableList<MediaItem>>>>>()
    private val browseHandler by lazy { Handler(Looper.getMainLooper()) }
    private val reEmittedBrowse = HashSet<String>()

    @MainThread
    fun onBrowseTreeChanged() {
        val resolved = pendingChildren.keys.filter { !mediaTree[it].isNullOrEmpty() }
        resolved.forEach { key ->
            val items = mediaTree[key] ?: listOf()
            pendingChildren.remove(key)?.forEach { it.set(LibraryResult.ofItemList(items, null)) }
            reEmittedBrowse.remove(key)
        }
        pendingChildren.keys.filter { reEmittedBrowse.add(it) }.forEach { key ->
            emit(MusicEvents.BUTTON_BROWSE, Bundle().apply { putString("mediaId", key) })
        }
        notifyChildrenChanged()
    }

    // Platform error shown by Android Auto in place of the browse tree, e.g. a
    // signed-out or non-premium user. `code` is a PlaybackException error code;
    // null clears the error. The resolution action opens the app on the phone.
    //
    // Android Auto reads the platform session, which media3 cannot address per
    // controller, so the error is necessarily session-wide — the phone's media
    // controls see it too. It is therefore applied only while a car controller
    // is connected, and lifted the moment the last one leaves.
    private var browseError: PlaybackException? = null
    private val autoControllers = HashSet<MediaSession.ControllerInfo>()

    @MainThread
    fun setBrowseError(code: Int?, message: String?, actionLabel: String?) {
        browseError = if (code == null) null else {
            val extras = Bundle()
            val openApp = if (::mediaSession.isInitialized) mediaSession.sessionActivity else null
            if (actionLabel != null && openApp != null) {
                extras.putString(
                    MediaConstants.PLAYBACK_STATE_EXTRAS_KEY_ERROR_RESOLUTION_ACTION_LABEL,
                    actionLabel
                )
                extras.putParcelable(
                    MediaConstants.PLAYBACK_STATE_EXTRAS_KEY_ERROR_RESOLUTION_ACTION_INTENT,
                    openApp
                )
            }
            PlaybackException(message, null, code, extras)
        }
        applyBrowseError()
    }

    @MainThread
    private fun applyBrowseError() {
        if (!::mediaSession.isInitialized) return
        mediaSession.setPlaybackException(if (autoControllers.isEmpty()) null else browseError)
    }

    fun setEqualizerPreset(preset: Int) {
        player.setEqualizerPreset(preset)
    }

    fun getCurrentEqualizerPreset(): Int {
        return player.getCurrentEQPreset()
    }

    fun getEqualizerPresets(): List<String> {
        return player.getEqualizerPresets()
    }

    fun setLoudnessEnhance(gain: Int) {
        player.setLoudnessEnhance(gain)
    }

    // Cross-platform Equalizer Band API

    fun setEqualizerEnabled(enabled: Boolean) {
        player.setEqualizerEnabled(enabled)
    }

    fun getEqualizerEnabled(): Boolean {
        return player.getEqualizerEnabled()
    }

    fun setEqualizerBand(band: Int, gain: Float) {
        player.setEqualizerBand(band, gain)
    }

    fun setEqualizerBands(gains: List<Float>) {
        player.setEqualizerBands(gains)
    }

    fun getEqualizerBands(): List<Float> {
        return player.getEqualizerBands()
    }

    fun getEqualizerFrequencies(): List<Int> {
        return player.getEqualizerFrequencies()
    }

    fun getEqualizerBandLevelRange(): List<Float> {
        return player.getEqualizerBandLevelRange()
    }

    fun applyEqualizerPreset(presetIndex: Int) {
        player.applyEqualizerPreset(presetIndex)
    }

    fun getEqualizerPresetNames(): List<String> {
        return player.getEqualizerPresetNames()
    }

    fun resetEqualizer() {
        player.resetEqualizer()
    }

    // Audio Effects (BassBoost, Loudness, Virtualizer)

    fun setBassBoostEnabled(enabled: Boolean) {
        player.setBassBoostEnabled(enabled)
    }

    fun setBassBoostLevel(level: Float) {
        player.setBassBoostLevel(level)
    }

    fun setLoudnessEnabled(enabled: Boolean) {
        player.setLoudnessEnabled(enabled)
    }

    fun setLoudnessLevel(level: Float) {
        player.setLoudnessLevel(level)
    }

    fun setVirtualizerEnabled(enabled: Boolean) {
        player.setVirtualizerEnabled(enabled)
    }

    fun setVirtualizerLevel(level: Float) {
        player.setVirtualizerLevel(level)
    }

    fun setBalance(balance: Float) {
        player.setBalance(balance)
    }

    fun crossFadePrepare(previous: Boolean = false, seekTo: Double = 0.0) {
        player.crossFadePrepare(previous, seekTo)
    }

    fun getTrailingSilenceMs(): Long = player.getTrailingSilenceMs()

    /** Prepares [track] on the inactive player for the skip that loads it; 0 if not staged. */
    @MainThread
    fun prepareUpcomingTrack(track: Track, expectedOutgoingMediaId: String, expectedOutgoingUrl: String): Int =
        player.prepareUpcomingTrack(track.toAudioItem(), expectedOutgoingMediaId, expectedOutgoingUrl)

    @MainThread
    fun cancelUpcomingTrack(id: Int) {
        player.cancelUpcoming(id)
    }

    /**
     * Makes the staged track the current one, paused, and tells JS the track changed
     * as a load would. False when it no longer matches: nothing changed then.
     */
    @MainThread
    fun promotePreparedTrack(id: Int, expectedIncomingMediaId: String, expectedIncomingUrl: String): Boolean {
        val lastPosition = player.position.toSeconds()
        if (!player.promoteUpcoming(id, expectedIncomingMediaId, expectedIncomingUrl)) return false
        // The heart is left as it is: the app sets it for the track that is playing
        // (updateOptions heartState) when the track changes, and the rating staged
        // with the track may be older than that.
        emitPlaybackTrackChangedEvents(player.currentIndex, player.previousIndex, lastPosition)
        return true
    }

    fun switchExoPlayer(
        fadeDuration: Long = 2500,
        fadeInterval: Long = 20,
        fadeToVolume: Float = 1f,
        waitUntil: Long = 0
    ) {
        player.switchExoPlayer(
            fadeDuration = fadeDuration,
            fadeInterval = fadeInterval,
            fadeToVolume = fadeToVolume,
            waitUntil = waitUntil,
            playerOperation = {
                player.play()
                emitPlaybackTrackChangedEvents(null, null, 0.0)
            })

    }

    fun acquireWakeLock() { acquireWakeLockNow(this) }

    fun abandonWakeLock() { wakeLock?.release() }

    fun getBitmapLoader(): BitmapLoader {
        return mediaSession.bitmapLoader
    }

    fun getCurrentBitmap(): ListenableFuture<Bitmap>? {
        return player.exoPlayer.currentMediaItem?.mediaMetadata?.let {
            mediaSession.bitmapLoader.loadBitmapFromMetadata(
                it
            )
        }
    }

    @ExperimentalCoroutinesApi
    override fun onCreate() {
        try {
            instance = this
            if (!debugTreePlanted) {
                debugTreePlanted = true
                Timber.plant(Timber.DebugTree())
            }
            Timber.tag("APM").d("RNTP musicservice created.")
            fakePlayer = ExoPlayer.Builder(this, placeholderRenderers)
                .setPlaybackLooperProvider(placeholderLooperProvider)
                .build()
            coldPlayer = ColdPlayer(fakePlayer)
            mediaSession = buildMediaSession(coldPlayer)
            registerAudioDeviceCallback()
            super.onCreate()
            // Same provider media3 would have built for itself (see
            // MediaSessionService.getMediaNotificationManager), wrapped so the async artwork
            // callback cannot kill the process — case 3b in onUpdateNotification below.
            setMediaNotificationProvider(
                ForegroundSafeNotificationProvider(
                    DefaultMediaNotificationProvider.Builder(applicationContext).build()
                )
            )
        } catch (e: SecurityException) {
            // Rethrow unchanged in kind — this is still fatal — but carry the binder census,
            // which is the whole diagnosis and is otherwise unobtainable. See binderCensus().
            throw SecurityException(binderCensus(), e)
        }
    }

    /**
     * Describes the process' binder object population, for attaching to a [SecurityException]
     * that escapes [onCreate].
     *
     * A SecurityException here is almost never a permission problem of ours. Once the process'
     * binder-proxy map passes its ceiling, AOSP's `BinderProxy.ProxyMap.set()` calls
     * `dumpProxyInterfaceCounts()` -> `getSortedInterfaceCounts()` ->
     * `ActivityManager.getService().enableAppFreezer(false)` — and an ordinary app is not
     * allowed to call enableAppFreezer, so that diagnostic throws. It lands on whichever
     * binder read happened to trip the threshold; creating the MediaSession is a burst of
     * fresh proxies (PendingIntent, MediaSessionManager.createSession, MediaSessionCompat),
     * which is why it keeps landing here. On API <= 35 the same condition surfaced honestly,
     * as BinderProxyMapSizeException("... BinderProxy leak?").
     *
     * So the crash reports name this service while the real fault is a binder-proxy leak
     * somewhere in the process — and AOSP's own histogram is exactly what threw, so nothing
     * about it reaches the report. These counters are cheap in-process reads (no binder call)
     * and Play vitals shows this message verbatim, which is how we find out (a) that the
     * diagnosis is right and (b) what the ceiling actually is on the OEM builds that hit it —
     * AOSP's CRASH_AT_SIZE is 25000, but a vendor build may differ.
     */
    private fun binderCensus(): String =
        "SecurityException creating MusicService — binder-proxy ceiling, not a permission. " +
            "proxies=${Debug.getBinderProxyObjectCount()} " +
            "local=${Debug.getBinderLocalObjectCount()} " +
            "deathRecipients=${Debug.getBinderDeathObjectCount()} " +
            "(AOSP CRASH_AT_SIZE=25000)"

    /**
     * Use [appKilledPlaybackBehavior] instead.
     */
    @Deprecated("This will be removed soon")
    var stoppingAppPausesPlayback = true
        private set

    enum class AppKilledPlaybackBehavior(val string: String) {
        CONTINUE_PLAYBACK("continue-playback"),
        PAUSE_PLAYBACK("pause-playback"),
        STOP_PLAYBACK_AND_REMOVE_NOTIFICATION("stop-playback-and-remove-notification")
    }

    private var appKilledPlaybackBehavior = AppKilledPlaybackBehavior.STOP_PLAYBACK_AND_REMOVE_NOTIFICATION
    private var stopForegroundGracePeriod: Int = DEFAULT_STOP_FOREGROUND_GRACE_PERIOD

    val tracks: List<Track>
        get() = player.items.map { (it as TrackAudioItem).track }

    val currentTrack: Track
        get() {
            return try {
                (player.currentItem as TrackAudioItem).track
            } catch (e: Exception) {
                Track(this, Bundle(), 0)
            }
        }

    val state
        get() = player.playerState


    val playbackError
        get() = player.playbackError

    val event
        get() = player.playerEventHolder

    var playWhenReady: Boolean
        get() = player.playWhenReady
        set(value) {
            player.playWhenReady = value
        }

    private var latestOptions: Bundle? = null
    private var compactCapabilities: List<Capability> = emptyList()
    private var commandStarted = false

    // elapsedRealtime of the last onStartCommand that the system delivered through
    // Context.startForegroundService() — i.e. a start it will kill us for if no matching
    // Service.startForeground() follows within FOREGROUND_START_DEADLINE_MS. Read (and
    // consumed) by onUpdateNotification; 0 means no start is pending.
    private var pendingForegroundStartAt = 0L

    /**
     * Whether the system is currently waiting for the Service.startForeground() that must follow
     * a Context.startForegroundService(). The timestamp self-expires so a start that never
     * reached onUpdateNotification cannot leak into a later, unrelated promotion decision.
     */
    private fun hasPendingForegroundStart(): Boolean =
        pendingForegroundStartAt != 0L &&
            SystemClock.elapsedRealtime() - pendingForegroundStartAt < FOREGROUND_START_DEADLINE_MS

    private val foregroundWatchdogHandler by lazy { Handler(Looper.getMainLooper()) }

    // Whether promoteForPendingStart is posted. It is armed once per outstanding start: Android
    // does not restart its deadline for a second startForegroundService() while it is still
    // waiting, so re-posting the fallback on every start pushed it past that deadline.
    private var fallbackArmed = false

    /**
     * media3 has called startForeground(): the start the system was waiting on is answered, so
     * nothing is owed and the fallback is not needed any more. Checked when a notification update
     * arrives and again right after media3's posted promotion has run.
     */
    private fun notePromotionSeen() {
        if (!isForegroundService()) return
        foregroundStartOwed = false
        if (fallbackArmed) {
            fallbackArmed = false
            foregroundWatchdogHandler.removeCallbacks(promoteForPendingStart)
        }
    }

    private val confirmPromotion = Runnable { notePromotionSeen() }

    /**
     * Last-resort half of the deferred foreground start. Case 3a in onUpdateNotification only
     * helps when media3 actually asks us to update the notification; on a cold start with nothing
     * loaded yet it never does — it has no session content to render — so nobody calls
     * startForeground() and ActivityManager kills the process with
     * "Context.startForegroundService() did not then call Service.startForeground()".
     * (Reproduced on a Pixel 6a, Android 16: force-stop, then a MEDIA_BUTTON start → am_anr.)
     *
     * So we satisfy the contract ourselves with a placeholder, and let media3 take it from there.
     * It reuses media3's OWN notification id and channel — the constants are public API — so the
     * real notification REPLACES this one instead of appearing next to it. If media3 has already
     * promoted by the time this runs, it does nothing.
     */
    private val promoteForPendingStart = Runnable {
        fallbackArmed = false
        // Nothing to do once media3 holds the foreground, or once the start the system was waiting
        // on has been answered: a promotion media3 made and then dropped again (paused) must not be
        // covered by this placeholder afterwards.
        if (isForegroundService() || !foregroundStartOwed) return@Runnable
        try {
            postPlaceholderForeground()
            placeholderStanding = true
            Timber.tag("APM").d("promoteForPendingStart: honoured the deferred foreground start")
            // The placeholder has done its one job the moment it is posted. Give media3 a window
            // to replace it with the real notification; if playback never starts, take it down
            // ourselves rather than leave an ongoing notification for a silent player.
            foregroundWatchdogHandler.removeCallbacks(retirePlaceholder)
            servedStartAt = SystemClock.elapsedRealtime()
            startStage = -1
            foregroundWatchdogHandler.post(retirePlaceholder)
        } catch (e: Exception) {
            // Same reasoning as the catch in onUpdateNotification: on Android 12+ a promotion the
            // system no longer considers allowed throws, and crashing here would be strictly worse
            // than the ANR we are trying to avoid.
            Timber.tag("APM").e(e, "promoteForPendingStart: could not promote")
        }
    }

    /**
     * Whether the player is actually making sound, or is about to.
     *
     * [isPlaybackOngoing] does NOT answer this. It reads media3's
     * `MediaNotificationManager.isStartedInForeground` (see [isForegroundService]) — i.e. "has
     * media3 promoted the service", which is a different question and diverges in exactly the
     * case this whole placeholder mechanism exists for: media3 DECLINING to promote while the app
     * is backgrounded. There, audio plays under our placeholder with media3's flag still false.
     *
     * `playWhenReady` is included alongside `isPlaying` on purpose: between two tracks the player
     * is briefly buffering and not yet "playing", while the intent to play is unchanged. Asking
     * only `isPlaying` would read a normal track transition as silence.
     */
    private fun playerWantsToPlay(): Boolean =
        ::player.isInitialized && (player.isPlaying || player.playWhenReady)

    /**
     * Calls startForeground() with a placeholder on media3's own notification id and channel, so
     * a real media notification replaces it instead of appearing next to it.
     */
    private fun postPlaceholderForeground() {
        val channelId = DefaultMediaNotificationProvider.DEFAULT_CHANNEL_ID
        ensureNotificationChannel(channelId)
        val placeholder = NotificationCompat.Builder(this, channelId)
            .setSmallIcon(androidx.media3.session.R.drawable.media3_icon_circular_play)
            .setContentTitle(getString(R.string.playback_channel_name))
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
            .setOngoing(true)
            .build()
        ServiceCompat.startForeground(
            this,
            DefaultMediaNotificationProvider.DEFAULT_NOTIFICATION_ID,
            placeholder,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        )
        foregroundStartOwed = false
    }

    /**
     * True from an onStartCommand() that found us not foreground until the service actually calls
     * startForeground(). Unlike [pendingForegroundStartAt] it does not expire and does not depend
     * on whether the app is foregrounded: it tracks the system's own `fgRequired` flag, which
     * stays set until startForeground() whatever time has passed.
     */
    @Volatile
    private var foregroundStartOwed = false

    /**
     * Stopping a service the system is still waiting on is not a timeout, it is a crash.
     *
     * AOSP ActiveServices.bringDownServiceLocked(): a service brought down while `fgRequired` is
     * still set sends SERVICE_FOREGROUND_CRASH_MSG, i.e. crashApplication("Context.
     * startForegroundService() did not then call Service.startForeground()"). On Android 8-11 that
     * reaches the app as a bare RemoteServiceException from ActivityThread$H.handleMessage, from
     * 12 on as ForegroundServiceDidNotStartInTimeException. The timeout itself is only an ANR; the
     * crash is always a stop that came first. It is decided in system_server when the stop is
     * requested, so onDestroy() is already too late — this has to run before every stop.
     *
     * Callers that stop us early are ordinary: the headless JS task finishing
     * (HeadlessJsMediaService.onHeadlessJsTaskFinish), onTaskRemoved, and media3 itself
     * (pauseAllPlayersAndStopSelf, which its default onTaskRemoved uses).
     *
     * So pay what is owed and take it straight down: startForeground() then stopForeground(REMOVE).
     * Legal on every version because the system asked for it, and invisible to the user.
     */
    private fun honourOwedForegroundStart(reason: String) {
        if (!foregroundStartOwed) return
        foregroundStartOwed = false
        if (isForegroundService()) return
        try {
            postPlaceholderForeground()
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            placeholderStanding = false
            Timber.tag("APM").d("honourOwedForegroundStart: paid before $reason")
        } catch (e: Exception) {
            Timber.tag("APM").e(e, "honourOwedForegroundStart: could not pay before $reason")
        }
    }

    // Service.stopSelf() is final, so every stop is covered at its caller instead: here for
    // media3's own, in onBeforeStopSelf for the headless task, and inline in onTaskRemoved.
    override fun pauseAllPlayersAndStopSelf() {
        honourOwedForegroundStart("pauseAllPlayersAndStopSelf")
        super.pauseAllPlayersAndStopSelf()
    }

    override fun onBeforeStopSelf() {
        honourOwedForegroundStart("headless task finished")
    }

    /**
     * Takes the placeholder down when nothing replaced it.
     *
     * Only ever runs after [promoteForPendingStart] posted one. If playback started in the
     * meantime this must not touch it: media3 may own the notification by now, or the sound may
     * be coming out under our own placeholder because media3 declined to promote. Both are
     * "something is playing", and only the second is invisible to [isPlaybackOngoing].
     *
     * Getting that wrong is not a cosmetic slip. Dropping the foreground state out from under a
     * backgrounded service that IS playing is how the system comes to kill it — the user hears
     * playback stop and has to press play again. The guard used to be `isPlaybackOngoing()`
     * alone, which meant a promotion media3 refused (the case this code was written for) retired
     * itself ten seconds later, mid-song.
     *
     * Otherwise the start that forced the promotion led nowhere, and the service should stop
     * being foreground instead of holding an ongoing notification the user cannot dismiss.
     */
    private val retirePlaceholder = object : Runnable {
        override fun run() {
            if (isShuttingDown || !placeholderStanding) return
            val now = SystemClock.elapsedRealtime()
            val stage = when {
                !::player.isInitialized -> 0
                player.player.currentTimeline.isEmpty -> 1
                else -> 2
            }
            if (stage != startStage) {
                startStage = stage
                startStageAt = now
            }
            // A slow phone needs more than ten seconds to start JS alone, so the ten seconds count
            // from the last step the start made: the player created, then the song loaded.
            val underWay = stage == 0 || now - startStageAt < PLACEHOLDER_MAX_AGE_MS || playerWantsToPlay()
            if (underWay && now - servedStartAt < PLACEHOLDER_LONGEST_MS) {
                foregroundWatchdogHandler.postDelayed(this, PLACEHOLDER_CHECK_MS)
                return
            }
            servedStartAt = 0L
            try {
                // A song that plays or loads gets media3's controls and the foreground with them. One
                // that was loaded and never played, or failed, keeps its paused controls, which can be
                // dismissed. Without a song there is nothing to show and the placeholder goes.
                var coming = false
                if (stage == 2 && !isMediaSessionReleased) {
                    val state = player.player.playbackState
                    coming = playerWantsToPlay() && (state == Player.STATE_BUFFERING || state == Player.STATE_READY)
                    if (coming) {
                        onUpdateNotification(mediaSession, true)
                    } else {
                        // Straight to media3: our own policy would keep the foreground while the app
                        // is visible, and a paused song would then hold it after the app is left.
                        super@MusicService.onUpdateNotification(mediaSession, false)
                        placeholderStanding = false
                    }
                }
                // When Android refuses media3's promotion of a song that is coming, the placeholder
                // is what keeps the foreground: it stays, and the next player event replaces it.
                if (placeholderStanding && !coming) {
                    ServiceCompat.stopForeground(this@MusicService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                    placeholderStanding = false
                }
                Timber.tag("APM").d("retirePlaceholder: ${if (coming) "the song is on its way" else "nothing began playing"} (stage $stage)")
            } catch (e: Exception) {
                Timber.tag("APM").e(e, "retirePlaceholder: could not demote")
            }
        }
    }

    /**
     * When the start that brought up the placeholder was served, 0 once media3 has taken over or
     * [retirePlaceholder] has decided. In between the song is on its way: the service must not leave
     * the foreground, because from the background it may not go back to it, and the song would play
     * without it.
     */
    private var servedStartAt = 0L

    /** How far that start has come (see [retirePlaceholder]), and since when. */
    private var startStage = -1
    private var startStageAt = 0L

    /**
     * True only while OUR placeholder is the notification on screen.
     *
     * Without it [retirePlaceholder] would be free to tear down a notification media3 posted —
     * media3 shows one for an idle player too, so "not playing" is not enough to conclude the
     * notification is ours. Cleared as soon as media3 renders its own over the top.
     */
    @Volatile
    private var placeholderStanding = false

    private fun ensureNotificationChannel(channelId: String) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(channelId) != null) return
        // media3 creates this channel itself, but not necessarily before we need it on a cold
        // start. Creating an existing channel is a no-op, so this never fights media3.
        manager.createNotificationChannel(
            NotificationChannel(
                channelId,
                getString(R.string.playback_channel_name),
                NotificationManager.IMPORTANCE_LOW
            )
        )
    }

    // Marks the brief window after a new audio output device (Bluetooth/wired/USB) becomes
    // available, during which the OS may auto-issue a play command. RemotePlay fired inside
    // this window is tagged with `autoResume: true` so JS can ignore it if the user had paused.
    private var routeChangeWindowEndAtMs: Long = 0L
    private val routeChangeWindowMs: Long = 2_000L
    private var audioDeviceRegistration: Job? = null
    private var audioDeviceCallback: AudioDeviceCallback? = null

    private val isInRouteChangeWindow: Boolean
        get() = SystemClock.elapsedRealtime() < routeChangeWindowEndAtMs

    private fun buttonPlayBundle(): Bundle = Bundle().apply {
        putBoolean("autoResume", isInRouteChangeWindow)
    }

    private fun registerAudioDeviceCallback() {
        if (audioDeviceCallback != null) return
        val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        val cb = object : AudioDeviceCallback() {
            private var receivedInitialDevices = false

            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
                if (audioDeviceCallback !== this) return
                // Registration reports devices that were already connected.
                if (!receivedInitialDevices) {
                    receivedInitialDevices = true
                    return
                }
                val relevant = addedDevices?.any { isAutoResumeRoute(it.type) } == true
                if (relevant) {
                    routeChangeWindowEndAtMs = SystemClock.elapsedRealtime() + routeChangeWindowMs
                }
            }
        }
        val handler = Handler(Looper.getMainLooper())
        audioDeviceCallback = cb
        audioDeviceRegistration = scope.watchAudioDevices(
            register = { am.registerAudioDeviceCallback(cb, handler) },
            unregister = { am.unregisterAudioDeviceCallback(cb) },
            onFailure = { Timber.tag("APM").w(it, "Audio route monitoring unavailable") }
        )
    }

    private fun unregisterAudioDeviceCallback() {
        // Ignore queued main-thread callbacks immediately, without waiting on Binder.
        audioDeviceRegistration?.cancel()
        audioDeviceRegistration = null
        audioDeviceCallback = null
    }

    private fun isAutoResumeRoute(type: Int): Boolean {
        return type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
            type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
            type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
            type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
            type == AudioDeviceInfo.TYPE_USB_HEADSET ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && type == AudioDeviceInfo.TYPE_BLE_HEADSET)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Timber.tag("APM").d("onStartCommand: ${intent?.action}, ${intent?.`package`}")

        // Media notification action buttons (media3 DefaultActionFactory) AND external /
        // Bluetooth media buttons reach the service as ACTION_MEDIA_BUTTON intents carrying
        // a KeyEvent. Handle them on EVERY onStartCommand and on ALL SDK levels. Previously
        // onMediaKeyEvent ran only when SDK < TIRAMISU, and media3's own dispatch
        // (super.onStartCommand) ran only once via the write-once `commandStarted` latch —
        // so on Android 13+ every notification button after the first service start was
        // silently dropped (next/prev/play/pause dead from the notification, while
        // hardware/BT keys still worked through onMediaButtonEvent).
        val isMediaButton = intent?.action == Intent.ACTION_MEDIA_BUTTON

        // A media button (Bluetooth, wired remote, notification button, Android Auto) that
        // arrives while the app is backgrounded reached us through media3's MediaButtonReceiver,
        // which starts this service with ContextCompat.startForegroundService(). That call opens
        // the system's 5s startForeground() deadline, so record it here — onUpdateNotification
        // must honour it (see case 3b there). Recorded before the key is dispatched: whether
        // onMediaKeyEvent consumes the key or not has no bearing on the system's deadline.
        //
        // isForegroundService() excludes the case that does NOT open a deadline: a service that
        // is already foreground satisfies the contract by definition. Without that guard a
        // background pause from a headset would raise the flag too, and case 3a would hold the
        // promotion for one update against media3's wish to demote — harmless, but a behaviour
        // change this fix has no business making.
        //
        // NOT restricted to media buttons. The system opens the startForeground() deadline for
        // ANY Context.startForegroundService(), and a media button is only one of the callers:
        // media3's own MediaNotificationManager uses it, so does a controller connection, so does
        // host app code (a widget, a headless task). Arming only on ACTION_MEDIA_BUTTON left every
        // other caller unwatched — and when media3 then declined to promote (backgrounded, not yet
        // foreground) nobody called startForeground() at all. That is this app's single largest
        // ANR: "Context.startForegroundService() did not then call Service.startForeground()",
        // 3.709 users in 7 days on the bigger of the two apps, with the main thread sitting idle
        // in nativePollOnce — not blocked, just never asked to promote.
        //
        // Widening this is safe because the promotion it schedules is idempotent (it returns
        // immediately if we are already foreground), reuses media3's own notification id and
        // channel so a real notification replaces it, and now retires itself if nothing ever
        // starts playing.
        // Owed regardless of foreground state: see honourOwedForegroundStart. The app itself only
        // binds, so an onStartCommand that finds us not foreground comes from a
        // startForegroundService() — media buttons, media3's notification manager, a widget.
        val notForeground = !isForegroundService()
        val backgrounded = !AppForegroundTracker.foregrounded
        if (notForeground) foregroundStartOwed = true
        if (backgrounded && notForeground) pendingForegroundStartAt = SystemClock.elapsedRealtime()
        // Arm the fallback, once per outstanding start (see fallbackArmed). If media3 promotes on
        // its own first (case 3a) it is cancelled as soon as that is seen; if it never does — the
        // cold-start case — this is what keeps the system from killing us. The deadline also runs
        // for a start that arrives while the app is visible, or that it has only just left (the
        // process counts as foreground for ~700 ms after Home): the user can leave before content
        // loads, and media3 has nothing to promote with an empty timeline. In the foreground only
        // the starts that come through startForegroundService() arm it (isDeadlineStart).
        // Next/previous and custom notification actions are plain startService() calls with no
        // deadline that may not refresh the notification: a placeholder there would cover the
        // paused controls and then take them down. The service's own onStartCommand(null, ...)
        // wakes owe nothing either.
        val deadlineStart = isDeadlineStart(intent)
        if (notForeground && deadlineStart && !::player.isInitialized) {
            // Without a player media3 has nothing to show for seconds, so there is no race to let
            // it win. When the process is frozen within those seconds, as some phones do to one
            // started in the background, the fallback never runs and the system kills the process
            // at its deadline. A foreground service is not frozen. Only for a start with a
            // deadline: a connecting controller also gets here, and most of those lead nowhere.
            // One that connected just before may have armed the fallback: this start does not wait
            // for it.
            foregroundWatchdogHandler.removeCallbacks(promoteForPendingStart)
            promoteForPendingStart.run()
        } else if (notForeground && (backgrounded || deadlineStart) && !fallbackArmed) {
            fallbackArmed = true
            foregroundWatchdogHandler.postDelayed(promoteForPendingStart, FOREGROUND_PROMOTE_FALLBACK_MS)
        }

        val openingFromPlay = isMediaButton && !commandStarted && !::player.isInitialized &&
            backgrounded && isPlayKey(intent) && mediaButtonKey(intent)?.let {
                it.action == KeyEvent.ACTION_DOWN && it.repeatCount == 0
            } == true
        if (openingFromPlay) {
            val request = PendingRemoteRequest.record(MusicEvents.BUTTON_PLAY, buttonPlayBundle().apply {
                putBoolean("coldStart", true)
            })
            emit(MusicEvents.BUTTON_PLAY, request)
        }
        val mediaKeyConsumed = !openingFromPlay && isMediaButton && onMediaKeyEvent(intent) == true

        if (!commandStarted) {
            commandStarted = true
            // Start the headless JS task without forwarding the already retained key.
            super.onStartCommand(if (openingFromPlay) null else intent, flags, startId)
        } else if (isMediaButton && !mediaKeyConsumed) {
            // Keycodes onMediaKeyEvent leaves unconsumed must still reach media3 so it can
            // apply its own default for them. Since the one-button media keys are counted
            // and consumed here (see onPlayPauseKeyTap), what is left is the long tail of
            // transport keys this file does not translate.
            super.onStartCommand(intent, flags, startId)
        }
        return START_STICKY
    }

    @MainThread
    fun setupPlayer(playerOptions: Bundle?) {
        if (this::player.isInitialized) {
            print("Player was initialized. Prevent re-initializing again")
            return
        }
        Timber.tag("APM").d("RNTP musicservice set up")
        val fftSampleRate = playerOptions?.getDouble(USE_FFT_PROCESSOR)?.toInt() ?: 0
        val mPlayerOptions = PlayerOptions(
            crossfade = playerOptions?.getBoolean(CROSSFADE, false) ?: false,
            cacheSize = playerOptions?.getDouble(MAX_CACHE_SIZE_KEY)?.toLong() ?: 0,
            audioContentType = when(playerOptions?.getString(ANDROID_AUDIO_CONTENT_TYPE)) {
                "music" -> C.AUDIO_CONTENT_TYPE_MUSIC
                "speech" -> C.AUDIO_CONTENT_TYPE_SPEECH
                "sonification" -> C.AUDIO_CONTENT_TYPE_SONIFICATION
                "movie" -> C.AUDIO_CONTENT_TYPE_MOVIE
                "unknown" -> C.AUDIO_CONTENT_TYPE_UNKNOWN
                else -> C.AUDIO_CONTENT_TYPE_MUSIC
            },
            // Default to WAKE_MODE_NETWORK (2) — see PlayerOptions.kt for rationale.
            wakeMode = playerOptions?.getInt(WAKE_MODE, 2) ?: 2,
            handleAudioBecomingNoisy = playerOptions?.getBoolean(HANDLE_NOISY, true) ?: true,
            alwaysShowNext = playerOptions?.getBoolean(ALWAYS_SHOW_NEXT, true) ?: true,
            handleAudioFocus = playerOptions?.getBoolean(AUTO_HANDLE_INTERRUPTIONS) ?: true,
            useFFTProcessor = fftSampleRate,
            bufferOptions = BufferOptions(
                playerOptions?.getDouble(MIN_BUFFER_KEY)?.toMilliseconds()?.toInt(),
                playerOptions?.getDouble(MAX_BUFFER_KEY)?.toMilliseconds()?.toInt(),
                playerOptions?.getDouble(PLAY_BUFFER_KEY)?.toMilliseconds()?.toInt(),
                playerOptions?.getDouble(BACK_BUFFER_KEY)?.toMilliseconds()?.toInt(),
            ),

            skipSilence = playerOptions?.getBoolean(SKIP_SILENCE) ?: false
        )
        player = QueuedAudioPlayer(this@MusicService, mPlayerOptions)
        // A video view already on screen keeps drawing on a rebuilt player.
        TrackPlayerVideoView.bindTo(player)
        player.fftEmitter = {v -> emit(MusicEvents.FFT_UPDATED, Bundle().apply {
            // pass the raw data: putDoubleArray("data", v)
            putDoubleArray("data", v)

        })}
        // Set up callback for notPlayable tracks
        player.onNotPlayableTrackActive = { index, item ->
            val bundle = Bundle().apply {
                putInt("index", index)
                if (item is TrackAudioItem) {
                    putBundle("track", item.track.originalItem)
                }
            }
            emit(MusicEvents.PLAYBACK_NOT_PLAYABLE_TRACK_ACTIVE, bundle)
        }
        releaseFakePlayer()
        // A cold-start onTaskRemoved can release the (built-once) MediaSession before we
        // reach here, while the process keeps living. Rebuild it if so — otherwise media3
        // is left holding a released session and can never refresh the notification
        // (metadata + play/pause state) even though playback itself works.
        ensureMediaSession()
        // Only a live session takes the player. If the rebuild failed, the next one (from a
        // controller's onGetSession) is built on player.player directly.
        if (!isMediaSessionReleased) mediaSession.player = player.player
        observeEvents()
    }

    @MainThread
    fun updateOptions(options: Bundle) {
        latestOptions = options
        val androidOptions = options.getBundle(ANDROID_OPTIONS_KEY)

        if (androidOptions?.containsKey(PARSE_EMBEDDED_ARTWORK) == true) {
            player.parseEmbeddedArtwork = androidOptions.getBoolean(PARSE_EMBEDDED_ARTWORK)
        }
        if (androidOptions?.containsKey(AUDIO_OFFLOAD_KEY) == true) {
            player.setAudioOffload(androidOptions.getBoolean(AUDIO_OFFLOAD_KEY))
        }
        if (androidOptions?.containsKey(SKIP_SILENCE) == true) {
            player.skipSilence = androidOptions.getBoolean(SKIP_SILENCE)
        }

        appKilledPlaybackBehavior =
            AppKilledPlaybackBehavior::string.find(androidOptions?.getString(APP_KILLED_PLAYBACK_BEHAVIOR_KEY)) ?:
                    AppKilledPlaybackBehavior.CONTINUE_PLAYBACK

        BundleUtils.getIntOrNull(androidOptions, STOP_FOREGROUND_GRACE_PERIOD_KEY)?.let { stopForegroundGracePeriod = it }

        // TODO: This handles a deprecated flag. Should be removed soon.
        options.getBoolean(STOPPING_APP_PAUSES_PLAYBACK_KEY).let {
            stoppingAppPausesPlayback = options.getBoolean(STOPPING_APP_PAUSES_PLAYBACK_KEY)
            if (stoppingAppPausesPlayback) {
                appKilledPlaybackBehavior = AppKilledPlaybackBehavior.PAUSE_PLAYBACK
            }
        }

        player.alwaysPauseOnInterruption = androidOptions?.getBoolean(PAUSE_ON_INTERRUPTION_KEY) ?: false
        // Opt-in: only a JS side that reads RemoteDuck `denied`/`playWhenReady` may turn it on.
        player.strictAudioFocus = androidOptions?.getBoolean(STRICT_AUDIO_FOCUS_KEY) ?: false
        val newShuffleState = androidOptions?.getBoolean(SHUFFLE_KEY) ?: false
        // Don't set player.shuffleMode - shuffle is managed by JS layer through queue reordering
        // Only track shuffleState for notification icon display
        shuffleState = newShuffleState

        // Update heart state if provided
        if (androidOptions?.containsKey("heartState") == true) {
            heartState = androidOptions.getBoolean("heartState")
        }

        // setup progress update events if configured
        progressUpdateJob?.cancel()
        val updateInterval = BundleUtils.getDoubleOrNull(options, PROGRESS_UPDATE_EVENT_INTERVAL_KEY)
        if (updateInterval != null && updateInterval > 0) {
            progressUpdateJob = scope.launch {
                progressUpdateEventFlow(updateInterval).collect { emit(MusicEvents.PLAYBACK_PROGRESS_UPDATED, it) }
            }
        }

        val capabilities = options.getIntegerArrayList("capabilities")?.map { Capability.entries[it] } ?: emptyList()
        notificationCapabilities = options.getIntegerArrayList("notificationCapabilities")?.map { Capability.entries[it] } ?: emptyList()
        compactCapabilities = options.getIntegerArrayList("compactCapabilities")?.map { Capability.entries[it] } ?: emptyList()
        val customActions = options.getBundle(CUSTOM_ACTIONS_KEY)
        val customActionsList = customActions?.getStringArrayList(CUSTOM_ACTIONS_LIST_KEY)
        if (notificationCapabilities.isEmpty()) notificationCapabilities = capabilities

        val playerCommandsBuilder = Player.Commands.Builder().addAll(
            // HACK: without COMMAND_GET_CURRENT_MEDIA_ITEM, notification cannot be created
            Player.COMMAND_GET_CURRENT_MEDIA_ITEM,
            Player.COMMAND_GET_TRACKS,
            Player.COMMAND_GET_TIMELINE,
            Player.COMMAND_GET_METADATA,
            Player.COMMAND_GET_AUDIO_ATTRIBUTES,
            Player.COMMAND_GET_VOLUME,
            Player.COMMAND_GET_DEVICE_VOLUME,
            Player.COMMAND_GET_TEXT,
            Player.COMMAND_SEEK_TO_MEDIA_ITEM,
            Player.COMMAND_SET_MEDIA_ITEM,
            Player.COMMAND_PREPARE,
            Player.COMMAND_RELEASE,
            Player.COMMAND_CHANGE_MEDIA_ITEMS,
        )
        notificationCapabilities.forEach {
            when (it) {
                Capability.PLAY, Capability.PAUSE -> {
                    playerCommandsBuilder.add(Player.COMMAND_PLAY_PAUSE)
                }
                Capability.STOP -> {
                    playerCommandsBuilder.add(Player.COMMAND_STOP)
                }
                Capability.SKIP_TO_NEXT -> {
                    playerCommandsBuilder.add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
                    playerCommandsBuilder.add(Player.COMMAND_SEEK_TO_NEXT)
                }
                Capability.SKIP_TO_PREVIOUS -> {
                    playerCommandsBuilder.add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
                    playerCommandsBuilder.add(Player.COMMAND_SEEK_TO_PREVIOUS)
                }
                Capability.JUMP_FORWARD -> {
                    playerCommandsBuilder.add(Player.COMMAND_SEEK_FORWARD)
                }
                Capability.JUMP_BACKWARD -> {
                    playerCommandsBuilder.add(Player.COMMAND_SEEK_BACK)
                }
                Capability.SEEK_TO -> {
                    playerCommandsBuilder.add(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)
                }
                else -> { }
            }
        }
        customActionButtons = customActionsList?.map {
                v -> CustomButton(
            displayName = v,
            sessionCommand = v,
            iconRes = BundleUtils.getCustomIcon(
                this,
                customActions,
                v,
                TrackPlayerR.drawable.ifl_24px
            )
        ).commandButton
        } ?: listOf()

        sessionCapabilities = capabilities
        customLayout = buildCustomButtons()

        val sessionCommandsBuilder = MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS.buildUpon()
        customLayout.forEach {
                v ->
            v.sessionCommand?.let { sessionCommandsBuilder.add(it) }
        }

        sessionCommands = sessionCommandsBuilder.build()
        playerCommands = playerCommandsBuilder.build()

        applyMediaButtons()

        // Use safe call to avoid race condition
        mediaSession.mediaNotificationControllerInfo?.let { controllerInfo ->
            // https://github.com/androidx/media/blob/c35a9d62baec57118ea898e271ac66819399649b/demos/session_service/src/main/java/androidx/media3/demo/session/DemoMediaLibrarySessionCallback.kt#L107
            sessionCommands?.let { sc ->
                playerCommands?.let { pc ->
                    mediaSession.setAvailableCommands(controllerInfo, sc, pc)
                }
            }
        }
    }

    // Every declared button, with the slots it may take. `capabilities` decides
    // whether a button exists at all; `notificationCapabilities` only decides
    // whether it may take a notification slot — a button missing from it is
    // overflow-only, so the notification stays plain transport while the car
    // still gets the button.
    @MainThread
    private fun buildCustomButtons(): List<CommandButton> {
        val buttons = customActionButtons.toMutableList()

        // Add heart button if SetRating capability is present
        if (sessionCapabilities.contains(Capability.SET_RATING)) {
            val heartIcon = if (heartState) TrackPlayerR.drawable.heart_24px else TrackPlayerR.drawable.hearte_24px
            buttons.add(0, CustomButton(
                displayName = "Heart",
                sessionCommand = "heart",
                iconRes = heartIcon,
                slots = slotsFor(Capability.SET_RATING)
            ).commandButton)
        }

        // Add shuffle button if capability is present
        if (sessionCapabilities.contains(Capability.SHUFFLE)) {
            val shuffleIcon = if (shuffleState) TrackPlayerR.drawable.shuffle_on_24px else TrackPlayerR.drawable.shuffle_24px
            buttons.add(0, CustomButton(
                displayName = "Shuffle",
                sessionCommand = "shuffle",
                iconRes = shuffleIcon,
                slots = slotsFor(Capability.SHUFFLE)
            ).commandButton)
        }

        return buttons
    }

    private fun slotsFor(capability: Capability): IntArray =
        if (notificationCapabilities.contains(capability)) intArrayOf()
        else intArrayOf(CommandButton.SLOT_OVERFLOW)

    // Android Auto connects as a LEGACY controller (controllerVersion 0), so its
    // buttons come from the platform session's PlaybackState custom actions,
    // which media3 builds from the SESSION-WIDE preferences — a per-controller
    // layout never reaches it.
    @MainThread
    private fun applyMediaButtons() {
        if (!::mediaSession.isInitialized) return
        try {
            mediaSession.setMediaButtonPreferences(customLayout)
        } catch (e: Exception) {
            // Ignore errors in button update - the layout is non-critical
        }
    }

    @MainThread
    private fun progressUpdateEventFlow(interval: Double) = flow {
        while (true) {
            if (player.isPlaying) {
                val bundle = progressUpdateEvent()
                emit(bundle)
            }

            delay((interval * 1000).toLong())
        }
    }

    @MainThread
    private suspend fun progressUpdateEvent(): Bundle {
        return withContext(Dispatchers.Main) {
            Bundle().apply {
                putDouble(POSITION_KEY, player.position.toSeconds())
                putDouble(DURATION_KEY, player.duration.toSeconds())
                putDouble(BUFFERED_POSITION_KEY, player.bufferedPosition.toSeconds())
                putInt(TRACK_KEY, player.currentIndex)
            }
        }
    }

    @MainThread
    fun add(track: Track) {
        add(listOf(track))
    }

    @MainThread
    fun add(tracks: List<Track>) {
        val items = tracks.map { it.toAudioItem() }
        player.add(items)
    }

    @MainThread
    fun add(tracks: List<Track>, atIndex: Int) {
        val items = tracks.map { it.toAudioItem() }
        player.add(items, atIndex)
    }

    @MainThread
    fun load(track: Track) {
        player.load(track.toAudioItem())
    }

    @MainThread
    fun move(fromIndex: Int, toIndex: Int) {
        player.move(fromIndex, toIndex)
    }

    @MainThread
    fun remove(index: Int) {
        remove(listOf(index))
    }

    @MainThread
    fun remove(indexes: List<Int>) {
        player.remove(indexes)
    }

    @MainThread
    fun clear() {
        player.clear()
    }

    @MainThread
    fun play() {
        player.play()
    }

    @MainThread
    fun pause() {
        player.pause()
    }

    @MainThread
    fun stop() {
        player.stop()
    }

    @MainThread
    fun removeUpcomingTracks() {
        player.removeUpcomingItems()
    }

    @MainThread
    fun removePreviousTracks() {
        player.removePreviousItems()
    }

    @MainThread
    fun skip(index: Int) {
        player.jumpToItem(index)
    }

    @MainThread
    fun skipToNext() {
        player.next()
    }

    @MainThread
    fun skipToPrevious() {
        player.previous()
    }

    @MainThread
    fun seekTo(seconds: Float) {
        player.seek((seconds * 1000).toLong(), TimeUnit.MILLISECONDS)
    }

    @MainThread
    fun seekBy(offset: Float) {
        player.seekBy((offset.toLong()), TimeUnit.SECONDS)
    }

    @MainThread
    fun retry() {
        player.prepare()
    }

    @MainThread
    fun getCurrentTrackIndex(): Int = player.currentIndex

    @MainThread
    fun getRate(): Float = player.playbackSpeed

    @MainThread
    fun setRate(value: Float) {
        player.playbackSpeed = value
    }

    @MainThread
    fun getPitch(): Float = player.playbackPitch

    @MainThread
    fun setPitch(value: Float) {
        player.playbackPitch = value
    }

    @MainThread
    fun getRepeatMode(): RepeatMode = player.repeatMode

    @MainThread
    fun setRepeatMode(value: RepeatMode) {
        player.repeatMode = value
    }

    @MainThread
    fun setShuffleState(enabled: Boolean) {
        if (shuffleState != enabled) {
            shuffleState = enabled
            updateCustomLayout()
        }
    }

    @MainThread
    fun setHeartState(saved: Boolean) {
        if (heartState != saved) {
            heartState = saved
            updateCustomLayout()
        }
    }

    @MainThread
    private fun updateCustomLayout() {
        // Check if mediaSession is initialized before accessing it
        if (!::mediaSession.isInitialized) return

        try {
            customLayout = buildCustomButtons()
            applyMediaButtons()
        } catch (e: Exception) {
            // Ignore errors in custom layout update - notification is non-critical
        }
    }

    @MainThread
    fun getVolume(): Float = player.volume

    @MainThread
    fun setVolume(value: Float) {
        player.volume = value
    }

    @MainThread
    fun setAnimatedVolume(value: Float, duration: Long = 500L, interval: Long = 20L, emitEventMsg: String = ""): Deferred<Unit> {
        val eventMsgBundle = Bundle()
        eventMsgBundle.putString(DATA_KEY, emitEventMsg)
        return player.fadeVolume(value, duration, interval) {
            emit(
                MusicEvents.PLAYBACK_ANIMATED_VOLUME_CHANGED,
                eventMsgBundle
            )
        }
    }

    fun fadeOutPause (duration: Long = 500L, interval: Long = 20L) {
        player.fadeVolume(0f, duration, interval) {
            player.pause()
        }
    }

    fun fadeOutNext (duration: Long = 500L, interval: Long = 20L, toVolume: Float = 1f) {
        player.fadeVolume(0f, duration, interval) {
            player.next()
            player.fadeVolume(toVolume, duration, interval)
        }
    }

    fun fadeOutPrevious (duration: Long = 500L, interval: Long = 20L, toVolume: Float = 1f) {
        player.fadeVolume(0f, duration, interval) {
            player.previous()
            player.fadeVolume(toVolume, duration, interval)
        }
    }

    fun fadeOutJump (index: Int, duration: Long = 500L, interval: Long = 20L, toVolume: Float = 1f) {
        player.fadeVolume(0f, duration, interval) {
            player.jumpToItem(index)
            player.fadeVolume(toVolume, duration, interval)
        }
    }
    @MainThread
    fun getDurationInSeconds(): Double = player.duration.toSeconds()

    @MainThread
    fun getPositionInSeconds(): Double = player.position.toSeconds()

    @MainThread
    fun getBufferedPositionInSeconds(): Double = player.bufferedPosition.toSeconds()

    /** Whether the player holds the audio focus: "held", "lent" (a transient loss) or "none". */
    val audioFocusState: String
        @MainThread
        get() = player.audioFocusState

    @MainThread
    fun getPlayerStateBundle(state: AudioPlayerState): Bundle {
        val bundle = Bundle()
        bundle.putString(STATE_KEY, state.asLibState.state)
        if (state == AudioPlayerState.ERROR) {
            bundle.putBundle(ERROR_KEY, getPlaybackErrorBundle())
        }
        return bundle
    }

    @MainThread
    fun updateMetadataForTrack(index: Int, track: Track) {
        player.replaceItem(index, track.toAudioItem())
    }

    /**
     * Merge metadata into the CURRENT track instead of replacing it.
     *
     * The old signature took a Track the module had just built out of the metadata bundle
     * (title/artist/artwork) and handed it to replaceItem. That bundle carries no `url`, so
     * the queue item lost its source: the player kept going for a few seconds on what was
     * already buffered, then stopped with nothing to reload — and since artwork/title
     * refreshes happen all the time (async cover load, now-playing refresh), it hit at
     * random and looked like "playback dies in the background". Traced on eSound 5.0.21
     * with a Track logged as `mediaId=null url=null` appearing in the queue milliseconds
     * before a fatal `Source error`.
     *
     * `Track.setMetadata` merges, so the uri, headers and flags of the live item survive.
     */
    @MainThread
    fun updateNowPlayingMetadata(context: Context, metadata: Bundle) {
        val index = player.currentIndex
        val current = tracks.getOrNull(index) ?: return
        current.setMetadata(context, metadata, 0)
        updateMetadataForTrack(index, current)
    }

    @MainThread
    fun setTrackPlayable(index: Int, playable: Boolean) {
        val track = tracks.getOrNull(index) ?: return
        val wasNotPlayable = track.notPlayable
        track.notPlayable = !playable
        player.replaceItem(index, track.toAudioItem())

        // If current track: notPlayable -> playable, load it
        if (wasNotPlayable && playable && player.currentIndex == index) {
            player.load(track.toAudioItem())
        }
        // If current track: playable -> notPlayable, stop and emit event
        else if (!wasNotPlayable && !playable && player.currentIndex == index) {
            player.stop()
            emit(MusicEvents.PLAYBACK_NOT_PLAYABLE_TRACK_ACTIVE, Bundle().apply {
                putInt("index", index)
                putBundle("track", track.originalItem)
            })
        }
    }

    @MainThread
    fun clearNotificationMetadata() {
    }

    private fun emitPlaybackTrackChangedEvents(
        index: Int?,
        previousIndex: Int?,
        oldPosition: Double
    ) {
        val a = Bundle()
        a.putDouble(POSITION_KEY, oldPosition)
        if (index != null) {
            a.putInt(NEXT_TRACK_KEY, index)
        }

        if (previousIndex != null) {
            a.putInt(TRACK_KEY, previousIndex)
        }

        emit(MusicEvents.PLAYBACK_TRACK_CHANGED, a)

        val b = Bundle()
        b.putDouble("lastPosition", oldPosition)
        if (tracks.isNotEmpty()) {
            b.putInt("index", player.currentIndex)
            b.putBundle("track", tracks[player.currentIndex].originalItem)
            if (previousIndex != null) {
                b.putInt("lastIndex", previousIndex)
                b.putBundle("lastTrack", tracks[previousIndex].originalItem)
            }
        }
        emit(MusicEvents.PLAYBACK_ACTIVE_TRACK_CHANGED, b)
    }

    private fun emitQueueEndedEvent() {
        val bundle = Bundle()
        bundle.putInt(TRACK_KEY, player.currentIndex)
        bundle.putDouble(POSITION_KEY, player.position.toSeconds())
        emit(MusicEvents.PLAYBACK_QUEUE_ENDED, bundle)
    }

    /**
     * Whether this service is currently running as a foreground service.
     *
     * Backed by media3's own bookkeeping ([MediaSessionService.isPlaybackOngoing] returns
     * `MediaNotificationManager.isStartedInForeground`), which is authoritative here: media3 is
     * the only code that ever promotes or demotes this service — the flag is set right after its
     * `Service.startForeground()` and cleared in its `stopForeground()`.
     *
     * It deliberately does NOT ask ActivityManager. The previous implementation scanned
     * `ActivityManager.getRunningServices()`, a synchronous binder call into system_server (it
     * takes the AMS lock) issued from the main thread on every notification update — i.e. on
     * every play/pause, track change and metadata change. On slow devices, or whenever
     * system_server is under contention, that call is exactly the kind of main-thread block that
     * produces an ANR. This reads a boolean field in our own process instead.
     */
    fun isForegroundService(): Boolean = isPlaybackOngoing()

    @MainThread
    private fun observeEvents() {
        scope.launch {
            event.stateChange.collect {
                emit(MusicEvents.PLAYBACK_STATE, getPlayerStateBundle(it))

                if (it == AudioPlayerState.ENDED && player.nextItem == null) {
                    emitQueueEndedEvent()
                }
            }
        }

        scope.launch {
            event.audioItemTransition.collect {
                if (it !is AudioItemTransitionReason.REPEAT) {
                    emitPlaybackTrackChangedEvents(
                        player.currentIndex,
                        player.previousIndex,
                        (it?.oldPosition ?: 0).toSeconds()
                    )
                }
            }
        }

        scope.launch {
            event.onAudioFocusChanged.collect {
                Bundle().apply {
                    putBoolean(IS_FOCUS_LOSS_PERMANENT_KEY, it.isFocusLostPermanently)
                    putBoolean(IS_PAUSED_KEY, it.isPaused)
                    it.playWhenReady?.let { intent -> putBoolean("playWhenReady", intent) }
                    if (it.denied) putBoolean("denied", true)
                    emit(MusicEvents.BUTTON_DUCK, this)
                }
            }
        }

        scope.launch {
            event.onPlayerActionTriggeredExternally.collect {
                when (it) {
                    is MediaSessionCallback.RATING -> {
                        Bundle().apply {
                            setRating(this, "rating", it.rating)
                            emit(MusicEvents.BUTTON_SET_RATING, this)
                        }
                    }
                    is MediaSessionCallback.SEEK -> {
                        Bundle().apply {
                            putDouble("position", it.positionMs.toSeconds())
                            emit(MusicEvents.BUTTON_SEEK_TO, this)
                        }
                    }
                    MediaSessionCallback.PLAY -> emit(MusicEvents.BUTTON_PLAY, buttonPlayBundle())
                    MediaSessionCallback.PAUSE -> emit(MusicEvents.BUTTON_PAUSE)
                    MediaSessionCallback.NEXT -> emit(MusicEvents.BUTTON_SKIP_NEXT)
                    MediaSessionCallback.PREVIOUS -> emit(MusicEvents.BUTTON_SKIP_PREVIOUS)
                    MediaSessionCallback.STOP -> emit(MusicEvents.BUTTON_STOP)
                    MediaSessionCallback.FORWARD -> {
                        Bundle().apply {
                            val interval = latestOptions?.getDouble(FORWARD_JUMP_INTERVAL_KEY, DEFAULT_JUMP_INTERVAL) ?:
                            DEFAULT_JUMP_INTERVAL
                            putInt("interval", interval.toInt())
                            emit(MusicEvents.BUTTON_JUMP_FORWARD, this)
                        }
                    }
                    MediaSessionCallback.REWIND -> {
                        Bundle().apply {
                            val interval = latestOptions?.getDouble(BACKWARD_JUMP_INTERVAL_KEY, DEFAULT_JUMP_INTERVAL) ?:
                            DEFAULT_JUMP_INTERVAL
                            putInt("interval", interval.toInt())
                            emit(MusicEvents.BUTTON_JUMP_BACKWARD, this)
                        }
                    }

                    is MediaSessionCallback.PLAY_FROM_ID -> {
                        val request = Bundle().apply { putString("id", it.mediaId) }
                        emit(MusicEvents.BUTTON_PLAY_FROM_ID, PendingRemoteRequest.record(MusicEvents.BUTTON_PLAY_FROM_ID, request))
                    }
                    is MediaSessionCallback.CUSTOMACTION -> {
                        when (it.customAction) {
                            "shuffle" -> emit(MusicEvents.BUTTON_SHUFFLE)
                            "heart" -> emit(MusicEvents.BUTTON_SET_RATING, Bundle())
                            else -> Bundle().apply {
                                putString("customAction", it.customAction)
                                emit(MusicEvents.BUTTON_CUSTOM_ACTION, this)
                            }
                        }
                    }
                }
            }
        }

        scope.launch {
            event.onTimedMetadata.collect {
                val data = MetadataAdapter.fromMetadata(it)
                val bundle = Bundle().apply {
                    putParcelableArrayList(METADATA_PAYLOAD_KEY, ArrayList(data))
                }
                emit(MusicEvents.METADATA_TIMED_RECEIVED, bundle)

                // TODO: Handle the different types of metadata and publish to new events
                val metadata = PlaybackMetadata.fromId3Metadata(it)
                    ?: PlaybackMetadata.fromIcy(it)
                    ?: PlaybackMetadata.fromVorbisComment(it)
                    ?: PlaybackMetadata.fromQuickTime(it)

                if (metadata != null) {
                    Bundle().apply {
                        putString("source", metadata.source)
                        putString("title", metadata.title)
                        putString("url", metadata.url)
                        putString("artist", metadata.artist)
                        putString("album", metadata.album)
                        putString("date", metadata.date)
                        putString("genre", metadata.genre)
                        emit(MusicEvents.PLAYBACK_METADATA, this)
                    }
                }
            }
        }

        scope.launch {
            event.onCommonMetadata.collect {
                val data = MetadataAdapter.fromMediaMetadata(it)
                val bundle = Bundle().apply {
                    putBundle(METADATA_PAYLOAD_KEY, data)
                }
                emit(MusicEvents.METADATA_COMMON_RECEIVED, bundle)
            }
        }

        scope.launch {
            event.playWhenReadyChange.collect {
                Bundle().apply {
                    putBoolean("playWhenReady", it.playWhenReady)
                    // Why the pause happened, which is the difference between "the item
                    // finished" and "a call took audio focus". media3 tells us
                    // (PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM) and AudioPlayer
                    // already computes it, but it stopped here: the JS side only ever saw a
                    // bare `playWhenReady:false` and had to guess the end of a track from how
                    // close the last known position was to the reported duration. That guess
                    // is wrong whenever a stream ends short of its declared length, and the
                    // queue died with the track finished. Pass the reason through.
                    putBoolean("pausedBecauseReachedEnd", it.pausedBecauseReachedEnd)
                    // And why else it paused: the audio route disappearing is the one
                    // reason after which nothing should quietly resume.
                    putBoolean("pausedBecauseBecameNoisy", it.pausedBecauseBecameNoisy)
                    emit(MusicEvents.PLAYBACK_PLAY_WHEN_READY_CHANGED, this)
                }
            }
        }

        scope.launch {
            event.playbackError.collect {
                emit(MusicEvents.PLAYBACK_ERROR, getPlaybackErrorBundle())
            }
        }
    }

    private fun getPlaybackErrorBundle(): Bundle {
        val bundle = Bundle()
        val error = playbackError
        if (error?.message != null) {
            bundle.putString("message", error.message)
        }
        if (error?.code != null) {
            bundle.putString("code", "android-" + error.code)
        }
        return bundle
    }

    @SuppressLint("VisibleForTests")
    @MainThread
    fun emit(event: String, data: Bundle? = null) {
        existingReactContext?.emitDeviceEvent(event, data?.let { Arguments.fromBundle(it) })
    }

    @SuppressLint("VisibleForTests")
    @MainThread
    private fun emitList(event: String, data: List<Bundle> = emptyList()) {
        val context = existingReactContext ?: return
        val payload = Arguments.createArray()
        data.forEach { payload.pushMap(Arguments.fromBundle(it)) }

        context.emitDeviceEvent(event, payload)
    }

    override fun getTaskConfig(intent: Intent?): HeadlessJsTaskConfig {
        return HeadlessJsTaskConfig(TASK_KEY, Arguments.createMap(), 0, true)
    }

    @MainThread
    override fun onBind(intent: Intent?): IBinder? {
        val intentAction = intent?.action
        Timber.tag("APM").d("onbind: $intentAction")
        return if (intentAction != null) {
            super.onBind(intent)
        } else {
            binder
        }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        Timber.tag("APM").d("unbind: ${intent?.action}")
        return super.onUnbind(intent)
    }

    override fun onUpdateNotification(session: MediaSession, startInForegroundRequired: Boolean) {
        // Our placeholder holds the foreground for a song that is on its way. Until that song plays,
        // media3 would leave the foreground: it removes the notification while it has nothing to
        // show, and demotes for a song that is loaded and not playing yet. The song would then play
        // in a background service. retirePlaceholder ends this when none comes. With an empty queue
        // media3 removes the notification even while it asks for the foreground, as it does in the
        // ten minutes after a pause.
        if (placeholderStanding && servedStartAt != 0L &&
            (!startInForegroundRequired || session.player.currentTimeline.isEmpty)
        ) return
        // Foreground-service promotion policy. Three cases, because the illegal
        // operation on Android 12+ is *starting* a foreground service from the
        // background — not keeping (or updating) one that is already running:
        //
        //  1. App foregrounded → force promotion. This is the androidx/media #843
        //     workaround (https://github.com/androidx/media/issues/843#issuecomment-1860555950):
        //     media3 sometimes fails to promote and the service gets killed.
        //  2. App backgrounded and we ALREADY are a foreground service → follow media3's
        //     own signal. While it is playing that signal is `true`, so the service stays
        //     foreground for the whole background session; when playback pauses media3
        //     passes `false` and we demote as usual. Calling startForeground() on a service
        //     that is already foreground is an update, not a background start, so this
        //     cannot throw ForegroundServiceStartNotAllowedException.
        //  3a. App backgrounded, NOT a foreground service, but the system is WAITING for a
        //     startForeground() it already asked for → promote. media3's MediaButtonReceiver
        //     starts this service with ContextCompat.startForegroundService() when a media
        //     button arrives in the background; from that moment the promotion is not a
        //     background start at all, it is the second half of one the system initiated, and
        //     ActivityManager kills us after 5s if it never comes ("Context.startForegroundService()
        //     did not then call Service.startForeground()"). The old policy could not see this
        //     case: `foregrounded` is false and isForegroundService() is still false, because
        //     playback has not begun — the button *was* the request to begin it — so it fell into
        //     case 3 and silently starved the start. That is the residual ANR on every version.
        //  3b. App backgrounded and NOT a foreground service → promote when media3 asks for it, i.e.
        //     when a song plays, and take a refusal. Android allows this start in the cases that
        //     matter: the play key or the system's media controls after a long pause (both give the
        //     app a few seconds in which it may start one), another foreground service of the app
        //     holding the process (its embed media service, handing the track over), any start on
        //     Android 8-11. Never trying, as this did until 4.1.110, left those songs playing in a
        //     background service, which Android freezes or kills. The refused ones throw
        //     ForegroundServiceStartNotAllowedException: the catch below takes it, and
        //     ForegroundSafeNotificationProvider (installed in onCreate) the one from media3's
        //     deferred artwork callback, which never comes through here and crashed the app before
        //     that provider was there (bump 4.1.57).
        //
        // Case 2 is what 4.1.57 got wrong by passing a flat `foregrounded`: it demoted a
        // healthy, *playing* foreground service ~30s into every background session. The
        // process then fell to the cached bucket (oom_score_adj 700) and Android froze it,
        // so JS stopped running — media-button skips queued up and were delivered in a
        // burst minutes later, the queue never auto-advanced, and JS timers never fired.
        // Measured on a Pixel 6a: FGS held at +3s/+10s, gone by +30s while still PLAYING.
        //
        // Note the shape of the expression below: every branch can only turn `required` from
        // false to TRUE. Nothing here can demote a service that media3 wants foreground — that
        // is what 4.1.57 got wrong, and the freeze it caused must not come back.
        val pendingForegroundStart = hasPendingForegroundStart()
        val required = AppForegroundTracker.foregrounded || pendingForegroundStart || startInForegroundRequired
        // Honoured exactly once, whatever super does with it below: if the promotion succeeds the
        // deadline is satisfied and the flag is stale; if it throws, retrying on a later
        // notification update would be a genuine background start, which is the illegal one.
        if (pendingForegroundStart) pendingForegroundStartAt = 0L
        // The placeholder fallback stays armed until a promotion is actually SEEN. `required` does
        // not mean media3 will promote: media3 1.8.0 returns without promoting when the session has
        // nothing to show (an empty timeline while content is still loading), and otherwise
        // promotes later, on a posted callback. Cancelling the fallback here left nobody to call
        // startForeground() before the system deadline ("did not then call
        // Service.startForeground()", eSound 850). A promotion made since the last update is seen
        // here, before super can demote again; the one this update triggers is checked just after
        // media3's posted promotion has run.
        notePromotionSeen()
        try {
            super.onUpdateNotification(session, required)
            notePromotionSeen()
            foregroundWatchdogHandler.post(confirmPromotion)
            // media3 has rendered its own notification over ours, so the placeholder is gone and
            // retirePlaceholder must not take down what replaced it.
            placeholderStanding = false
            servedStartAt = 0L
            foregroundWatchdogHandler.removeCallbacks(retirePlaceholder)
        } catch (e: IllegalStateException) {
            // On Android 12+ media3 may still try to promote the notification to a foreground
            // service while the app is backgrounded/restricted, throwing
            // ForegroundServiceStartNotAllowedException (a subclass of IllegalStateException).
            // Swallow it instead of crashing; the notification simply isn't promoted to FGS.
            Timber.tag("APM").w(e, "onUpdateNotification: foreground start not allowed")
            // media3 threw before it posted anything: show the notification without the service.
            if (!placeholderStanding) {
                try {
                    super.onUpdateNotification(session, false)
                } catch (again: IllegalStateException) {
                    Timber.tag("APM").w(again, "onUpdateNotification: no notification either")
                }
            }
        }
    }

    private fun isPlayerSetUp(): Boolean = ::player.isInitialized

    /**
     * The placeholder as the session drives it, which can hold a song asked for before any JS
     * (see onSetMediaItems). media3 answers such a request in one turn of the main thread:
     * onSetMediaItems first, the same for "prepare" and "play", then this player. So only play()
     * tells that the song is wanted, and nothing is held any more when the turn is over, whichever
     * way it ended. Meanwhile the placeholder stands still: prepared or played with nothing in it,
     * it would tell whoever asked that playback has stopped.
     */
    private class ColdPlayer(placeholder: Player) : ForwardingPlayer(placeholder) {
        private var onPlay: (() -> Unit)? = null

        fun hold(onPlay: () -> Unit) {
            this.onPlay = onPlay
            Handler(applicationLooper).postAtFrontOfQueue { this.onPlay = null }
        }

        override fun setMediaItems(mediaItems: List<MediaItem>, resetPosition: Boolean) {
            if (onPlay == null) super.setMediaItems(mediaItems, resetPosition)
        }

        override fun prepare() {
            if (onPlay == null) super.prepare()
        }

        override fun play() {
            val held = onPlay
            if (held == null) super.play() else held()
        }
    }

    // The name comes from the caller, the uid from the system.
    private fun isGoogleApp(controller: MediaSession.ControllerInfo): Boolean =
        controller.packageName == GOOGLE_APP &&
            packageManager.getPackagesForUid(controller.uid)?.contains(GOOGLE_APP) == true

    // onCreate builds a placeholder ExoPlayer for the MediaSession, and only setupPlayer() used to
    // release it. A service created and destroyed without ever being set up — a controller or
    // media-button bind in the background, which is most starts on Android TV — leaked it, and each
    // one keeps its own "ExoPlayer:Playback" thread. eSound's TV builds (vc 836-840) died with
    // OutOfMemoryError in pthread_create at ~240 of those threads, and mobile processes were seen at
    // 220-300 as well. Released exactly once, whichever comes first.
    @MainThread
    private fun releaseFakePlayer() {
        if (!::fakePlayer.isInitialized || fakePlayerReleased) return
        fakePlayerReleased = true
        fakePlayer.release()
    }

    // Guards against releasing the MediaSession more than once. androidx.media3 throws
    // IllegalArgumentException("session is already released") on a double release. This
    // happened because onTaskRemoved() releases the session and then calls onDestroy(),
    // which released it again (and the system may also invoke onDestroy() on its own).
    private var isMediaSessionReleased = false

    // Set once the service is being deliberately torn down (STOP_PLAYBACK_AND_REMOVE_NOTIFICATION
    // path or onDestroy). While shutting down we must NOT rebuild the MediaSession: a system
    // MediaController (SystemUI / Assistant / Bluetooth) reconnecting mid-teardown calls
    // onGetSession(), and rebuilding there resurrects a zombie session on the fakePlayer in a
    // dying service — the controllers keep re-poking it, pinning the CPU (Samsung "Excessive CPU").
    @Volatile
    private var isShuttingDown = false

    @MainThread
    private fun releaseMediaSession() {
        if (isMediaSessionReleased || !::mediaSession.isInitialized) return
        isMediaSessionReleased = true
        try {
            mediaSession.release()
        } catch (e: IllegalStateException) {
            // Already released elsewhere — safe to ignore.
        } catch (e: IllegalArgumentException) {
            // "session is already released" — safe to ignore.
        }
    }

    private fun buildMediaSession(forPlayer: Player): MediaLibrarySession {
        val openAppIntent = packageManager.getLaunchIntentForPackage(packageName)?.apply {
            // addFlags (not `flags =`) so the launcher intent's own
            // FLAG_ACTIVITY_NEW_TASK is preserved — overwriting it made the
            // notification-body tap unreliable on Android 15 / OEM (86cagqyc9).
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            // Add the Uri data so apps can identify that it was a notification click
            data = "trackplayer://notification.click".toUri()
            action = Intent.ACTION_VIEW
        }
        // Counted before building, so a build that fails still retires its id.
        val build = sessionBuilds.getAndIncrement()
        return MediaLibrarySession.Builder(this, forPlayer, APMMediaSessionCallback())
            .setBitmapLoader(CacheBitmapLoader(CoilBitmapLoader(this)))
            // https://github.com/androidx/media/issues/1218
            .setSessionActivity(PendingIntent.getActivity(this, 0, openAppIntent, getPendingIntentFlags()))
            .apply { if (build > 0) setId("$SESSION_ID_PREFIX$build") }
            .build()
    }

    // The MediaSession is built once in onCreate(). A spurious onTaskRemoved (e.g. an
    // aggressive OEM relaunching a stale task during a cold start, before setupPlayer())
    // releases it while the process keeps living, permanently orphaning it: media3 then
    // holds a released session and silently drops every notification metadata / playback
    // state update, even though the ExoPlayer set up afterwards still plays audio and
    // handles button presses. Rebuild the session whenever it is needed but has been
    // released so media3 always has a live session to drive the notification.
    private var sessionRebuildFailures = 0
    private var lastSessionRebuildFailureAt = 0L

    @MainThread
    private fun ensureMediaSession() {
        // Never resurrect the session while tearing the service down — that is the zombie-rebuild
        // churn (session released by onTaskRemoved, then rebuilt from a reconnecting controller's
        // onGetSession, spinning the CPU). The cold-start recovery this method exists for only runs
        // while the service is alive (setupPlayer / a live controller), where isShuttingDown is false.
        if (isShuttingDown) return
        if (::mediaSession.isInitialized && !isMediaSessionReleased) return
        if (sessionRebuildFailures >= MAX_SESSION_REBUILD_FAILURES) return
        // Lazy check against the last failure's timestamp, not a scheduled retry: the next
        // controller to ask is what triggers the next attempt.
        val now = SystemClock.elapsedRealtime()
        if (sessionRebuildFailures > 0 && now - lastSessionRebuildFailureAt < SESSION_REBUILD_BACKOFF_MS) return
        val forPlayer: Player = if (::player.isInitialized) player.player else coldPlayer
        try {
            mediaSession = buildMediaSession(forPlayer)
        } catch (e: Exception) {
            // Was rethrown into media3's connect(), which swallows it anyway; here it is counted
            // and logged, and the caller sees that the session is still released.
            sessionRebuildFailures++
            lastSessionRebuildFailureAt = now
            Timber.tag("APM").e(e, "MediaSession rebuild failed ($sessionRebuildFailures/$MAX_SESSION_REBUILD_FAILURES)")
            return
        }
        isMediaSessionReleased = false
        sessionRebuildFailures = 0
    }

    @MainThread
    override fun onTaskRemoved(rootIntent: Intent?) {
        onUnbind(rootIntent)
        Timber
            .tag("APM")
            .d("onTaskRemoved: ${::player.isInitialized}, $appKilledPlaybackBehavior")
        if (!::player.isInitialized) {
            releaseMediaSession()
            return
        }

        when (appKilledPlaybackBehavior) {
            AppKilledPlaybackBehavior.PAUSE_PLAYBACK -> player.pause()
            AppKilledPlaybackBehavior.STOP_PLAYBACK_AND_REMOVE_NOTIFICATION -> {
                Timber.tag("APM").d("onTaskRemoved: Killing service")
                // Mark shutdown BEFORE releasing so a controller reconnecting mid-teardown
                // (onGetSession) can't rebuild a zombie session and pin the CPU.
                isShuttingDown = true
                releaseMediaSession()
                player.clear()
                player.stop()
                // HACK: the service first stops, then starts, then call onTaskRemove. Why system
                // registers the service being restarted?
                player.destroy()
                scope.cancel()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                } else {
                    @Suppress("DEPRECATION")
                    stopForeground(true)
                }
                onDestroy()
                honourOwedForegroundStart("onTaskRemoved")
                // https://github.com/androidx/media/issues/27#issuecomment-1456042326
                stopSelf()
                // Kill the process outright instead of exitProcess(0)/System.exit(0).
                // System.exit() tears the ART runtime down, and that teardown blocks in
                // ThreadList::WaitForOtherNonDaemonThreadsToExit until EVERY non-daemon
                // thread has ended. Any library thread that never ends (image/HTTP pools,
                // billing, an app's own executor) leaves the process alive with no main
                // thread — a zombie that still owns the package's broadcast receivers, so
                // every later broadcast delivered to it ANRs. eSound 5.0.20 Play dumps show
                // exactly that: no main thread, tid=1 parked in
                // WaitForOtherNonDaemonThreadsToExit, and repeated ANRs on the widget's
                // APPWIDGET_UPDATE. killProcess() cannot block: the process is gone at once.
                // Trade-off: shutdown hooks do not run — nothing here relies on them, and
                // the process is being destroyed on purpose anyway.
                android.os.Process.killProcess(android.os.Process.myPid())
            }
            else -> {}
        }
    }

    @SuppressLint("VisibleForTests")
    private fun selfWake(clientPackageName: String): Boolean {
        // FORK PATCH: AVOID STARTING APP IN FOREGROUND, PREFER STARTING HEADLESS
        return false

//        val reactActivity = reactContext?.currentActivity
//        if (
//        // HACK: validate reactActivity is present; if not, send wake intent
//            (reactActivity == null || reactActivity.isDestroyed)
//            && Settings.canDrawOverlays(this)
//        ) {
//            val currentTime = System.currentTimeMillis()
//            if (currentTime - lastWake < 100000) {
//                return false
//            }
//            lastWake = currentTime
//            val activityIntent = packageManager.getLaunchIntentForPackage(packageName)
//            activityIntent!!.data = "trackplayer://service-bound".toUri()
//            activityIntent.action = Intent.ACTION_VIEW
//            activityIntent.flags = Intent.FLAG_ACTIVITY_NEW_TASK
//            var activityOptions = ActivityOptions.makeBasic()
//            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
//                activityOptions = activityOptions.setPendingIntentBackgroundActivityStartMode(
//                    ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED)
//            }
//            this.startActivity(activityIntent, activityOptions.toBundle())
//            return true
//        }
//        return false
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? {
        Timber.tag("APM").d("onGetSession: ${controllerInfo.packageName}")
        ensureMediaSession()
        // A rebuild that failed, is backing off or was given up leaves only a released session:
        // answer "no session", which media3 handles on every path (bind, media button, connect),
        // instead of handing out a dead one. During shutdown the old behaviour is kept.
        if (isMediaSessionReleased && !isShuttingDown) return null
        return mediaSession
    }

    fun notifyChildrenChanged() {
        mediaSession.connectedControllers.forEach {
                controller ->
            mediaTree.forEach {
                    it -> mediaSession.notifyChildrenChanged(controller, it.key, it.value.size, null)
            }

        }
    }

    @MainThread
    override fun onHeadlessJsTaskFinish(taskId: Int) {
        // This is empty so ReactNative doesn't kill this service
    }

    @MainThread
    override fun onDestroy() {
        Timber.tag("APM").d("RNTP service is destroyed.")
        // Prevent any late onGetSession() from rebuilding a zombie session during/after destroy.
        isShuttingDown = true
        // A pending placeholder promotion must not fire against a dying service, and neither must
        // its retirement — the teardown below drops the foreground state anyway.
        foregroundWatchdogHandler.removeCallbacks(promoteForPendingStart)
        fallbackArmed = false
        foregroundWatchdogHandler.removeCallbacks(confirmPromotion)
        foregroundWatchdogHandler.removeCallbacks(retirePlaceholder)
        foregroundWatchdogHandler.removeCallbacks(emitPlayPauseTaps)
        browseHandler.removeCallbacksAndMessages(null)
        pendingChildren.values.flatten().forEach { it.set(LibraryResult.ofItemList(listOf(), null)) }
        pendingChildren.clear()
        reEmittedBrowse.clear()
        playPauseTapCount = 0
        placeholderStanding = false
        servedStartAt = 0L
        pendingForegroundStartAt = 0L
        unregisterAudioDeviceCallback()
        if (::player.isInitialized) {
            // moved down ->
            // mediaSession.release()
            player.destroy()
        }

        // FORK PATCH
        // -> Attempt to fix https://github.com/doublesymmetry/react-native-track-player/issues/2485
        releaseMediaSession()
        // After the session that may still be pointing at it.
        releaseFakePlayer()

        instance = null
        progressUpdateJob?.cancel()
        super.onDestroy()
    }

    // FORK PATCH — single / double / triple tap on the one-button media key.
    //
    // KEYCODE_MEDIA_PLAY_PAUSE and KEYCODE_HEADSETHOOK are what a wired headset remote
    // and most Bluetooth earbuds send: one button, and the press count picks the action.
    // media3 implements that translation itself, which is why these two keycodes used to
    // be left unconsumed (`-> null`) so MediaSessionImpl could apply it.
    //
    // That delegation only works when media3's own player is the one playing. An app whose
    // audio lives elsewhere — eSound plays most of its catalogue through an embed WebView
    // that publishes its own media session, and stops TrackPlayer while it does — leaves
    // this session's ExoPlayer idle on an empty timeline. media3 then applies the tap to
    // THAT player: COMMAND_SEEK_TO_NEXT is unavailable without a timeline, so the
    // double-tap is dropped silently, and the single-tap toggle plays nothing. Measured on
    // a Pixel 6a (eSound, embed playback): KEYCODE_MEDIA_NEXT — which this file emits
    // itself — skipped the track, while HEADSETHOOK did nothing at all, single or double.
    //
    // So count the taps here and emit the same JS events the dedicated keys emit. JS owns
    // the queue for every engine, so the action lands where playback actually is. The
    // window matches media3's, so the feel of a press is unchanged.
    private var playPauseTapCount = 0
    private var lastPlayPauseDownTime = -1L
    private var lastPlayPauseEventTime = -1L
    private var lastUntimedPlayPause: KeyEvent? = null

    // A TV has no one-button remote: media3 skips tap counting on leanback and so do we,
    // or every play/pause on the couch would wait out the double-tap window.
    private val isLeanback: Boolean by lazy {
        packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
    }

    private val emitPlayPauseTaps = Runnable {
        when (playPauseTapCount) {
            0 -> { }
            1 -> emit(MusicEvents.BUTTON_PLAY_PAUSE)
            2 -> emit(MusicEvents.BUTTON_SKIP_NEXT)
            else -> emit(MusicEvents.BUTTON_SKIP_PREVIOUS)
        }
        playPauseTapCount = 0
    }

    private fun onPlayPauseKeyTap(keyEvent: KeyEvent) {
        // A held button repeats; only the press itself counts.
        if (keyEvent.repeatCount != 0) return

        // media3's own notification buttons build their KeyEvent as KeyEvent(ACTION_DOWN, keyCode)
        // (DefaultActionFactory), so downTime and eventTime are 0 on EVERY tap. The timestamp
        // check below took each such tap for a repeat of the one before and dropped it: the
        // notification's play/pause worked once per service, then never again — on Android 7-12,
        // whose system media controls fire the notification's buttons, and on OEM skins above.
        // A notification button is no one-button remote either (media3 does not count taps from
        // its notification controller), so it toggles at once. Its only repeat is the same press
        // handed on by super.onStartCommand to the session callback: the same Intent, whose
        // extras return the same KeyEvent instance.
        if (keyEvent.downTime == 0L && keyEvent.eventTime == 0L) {
            if (keyEvent === lastUntimedPlayPause) return
            lastUntimedPlayPause = keyEvent
            emit(MusicEvents.BUTTON_PLAY_PAUSE)
            return
        }

        // One press can reach the service twice — once as the ACTION_MEDIA_BUTTON start and
        // once through the session callback — depending on how the framework routed it.
        // Both carry the same KeyEvent, so the second sighting must not count as a second tap.
        if (keyEvent.downTime == lastPlayPauseDownTime && keyEvent.eventTime == lastPlayPauseEventTime) return
        lastPlayPauseDownTime = keyEvent.downTime
        lastPlayPauseEventTime = keyEvent.eventTime

        if (isLeanback) {
            emit(MusicEvents.BUTTON_PLAY_PAUSE)
            return
        }

        playPauseTapCount++
        foregroundWatchdogHandler.removeCallbacks(emitPlayPauseTaps)
        foregroundWatchdogHandler.postDelayed(
            emitPlayPauseTaps,
            ViewConfiguration.getDoubleTapTimeout().toLong()
        )
    }

    // Whether this start came through startForegroundService(), i.e. the system now waits for a
    // startForeground() (see the arming of promoteForPendingStart in onStartCommand):
    //  - a play key: media3's MediaButtonReceiver accepts nothing else from API 26, and its
    //    DefaultActionFactory uses getForegroundService() only for play;
    //  - ACTION_FOREGROUND_START, set by a host app that starts the service that way (Lyra's
    //    widget). An action-less intent does not count: media3 starts itself with one after it
    //    has already called startForeground(), and arming then could cover a paused notification.
    private fun isDeadlineStart(intent: Intent?): Boolean = when (intent?.action) {
        ACTION_FOREGROUND_START -> true
        Intent.ACTION_MEDIA_BUTTON -> isPlayKey(intent)
        else -> false
    }

    private fun mediaButtonKey(intent: Intent?): KeyEvent? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT)
        }

    private fun isPlayKey(intent: Intent?): Boolean =
        when (mediaButtonKey(intent)?.keyCode) {
            KeyEvent.KEYCODE_MEDIA_PLAY,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            KeyEvent.KEYCODE_HEADSETHOOK -> true
            else -> false
        }

    fun onMediaKeyEvent(intent: Intent?): Boolean? {
        val keyEvent = mediaButtonKey(intent)

        if (keyEvent?.action == KeyEvent.ACTION_DOWN) {
            return when (keyEvent.keyCode) {
                // The one-button media keys: a wired headset remote and most Bluetooth
                // earbuds send these, and the NUMBER of presses picks the action
                // (1 play/pause, 2 next, 3 previous). Counted here, in onPlayPauseKeyTap.
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                KeyEvent.KEYCODE_HEADSETHOOK -> {
                    onPlayPauseKeyTap(keyEvent)
                    true
                }
                KeyEvent.KEYCODE_MEDIA_STOP -> {
                    emit(MusicEvents.BUTTON_STOP)
                    true
                }
                KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                    emit(MusicEvents.BUTTON_PAUSE)
                    true
                }
                KeyEvent.KEYCODE_MEDIA_PLAY -> {
                    emit(MusicEvents.BUTTON_PLAY, buttonPlayBundle())
                    true
                }
                KeyEvent.KEYCODE_MEDIA_NEXT -> {
                    emit(MusicEvents.BUTTON_SKIP_NEXT)
                    true
                }
                KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                    emit(MusicEvents.BUTTON_SKIP_PREVIOUS)
                    true
                }
                KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, KeyEvent.KEYCODE_MEDIA_SKIP_FORWARD, KeyEvent.KEYCODE_MEDIA_STEP_FORWARD -> {
                    emit(MusicEvents.BUTTON_JUMP_FORWARD)
                    true
                }
                KeyEvent.KEYCODE_MEDIA_REWIND, KeyEvent.KEYCODE_MEDIA_SKIP_BACKWARD, KeyEvent.KEYCODE_MEDIA_STEP_BACKWARD -> {
                    emit(MusicEvents.BUTTON_JUMP_BACKWARD)
                    true
                }
                else -> null
            }
        }
        return null
    }

    public fun setSearchResults (mediaItems: Array<MediaItem>) {
        Timber.tag("APM").d("set search results")
        searchResults = mediaItems.toList()
        scope.launch {
            // Tell the browser that results are ready (or changed)
            val browser = searchBrowser
            if (browser != null) {
                Timber.tag("APM").d("notify search results are ready")
                mediaSession.notifySearchResultChanged(browser, searchQuery, 10, null)
            }
        }
    }

    @MainThread
    inner class MusicBinder : Binder() {
        val service = this@MusicService
    }

    private inner class APMMediaSessionCallback: MediaLibrarySession.Callback {
        // HACK: I'm sure most of the callbacks were not implemented correctly.
        // ATM I only care that andorid auto still functions.

        private val rootItem = buildMediaItem(title = "root", mediaId = AA_ROOT_KEY, isPlayable = false)
        private val forYouItem = buildMediaItem(title = "For You", mediaId = AA_FOR_YOU_KEY, isPlayable = false)

        // FORK PATCH: AutoConnectionDetector, which watches CarConnection directly, is what
        // drives the pause when the car goes away. onDisconnected is only a BACKSTOP for
        // the case that detector cannot cover: its provider being unavailable, or the
        // React context being torn down and rebuilt around the moment the car goes away.
        // Late is still better than never, which is what the app shipped with while this
        // was commented out — music kept playing on the phone speaker after every drive.
        //
        // A controller going away is NOT the car going away, though. Android Auto sends
        // its transport commands through the legacy MediaSessionCompat path, and media3
        // keeps a legacy controller only until 5 minutes after its last command
        // (MediaSessionLegacyStub: DEFAULT_CONNECTION_TIMEOUT_MS, ConnectionTimeoutHandler)
        // — then drops it and calls this, with the car still attached. Forwarded as-is,
        // that paused the music five minutes after the last tap on the car screen, in the
        // middle of a song, and pressing play armed the next five minutes. That timeout is
        // also why this callback always seemed to arrive "a long time after" a real
        // disconnect. So while the detector still sees the car, the drop is ignored: a
        // real disconnect flips the detector first, and when the detector is not watching
        // at all it reports no car, so the backstop still fires exactly where it is needed.
        //
        // Only auto controllers are reported. Every other controller — system UI, the
        // app's own notification, a Wear companion — disconnects constantly in normal
        // use, and forwarding those would have the JS side tear down the Android Auto
        // session while the car is still connected. The JS handler ignores a second
        // disconnect, so whichever of the two paths arrives first wins.
        @OptIn(UnstableApi::class)
        override fun onDisconnected(
            session: MediaSession,
            controller: MediaSession.ControllerInfo
        ) {
            val isAutomotiveController = session.isAutomotiveController(controller)
            val isAutoCompanionController = session.isAutoCompanionController(controller)
            if (autoControllers.remove(controller) && autoControllers.isEmpty() && browseError != null) {
                applyBrowseError()
            }
            if (isAutomotiveController || isAutoCompanionController) {
                if (AutoConnectionDetector.reportsCarConnected()) {
                    Timber.tag("APM").d("auto controller ${controller.packageName} dropped, car still connected: not a disconnect")
                } else {
                    emit(MusicEvents.CONNECTOR_DISCONNECTED, Bundle().apply {
                        putString("package", controller.packageName)
                        putBoolean("isAutomotiveController", isAutomotiveController)
                        putBoolean("isAutoCompanionController", isAutoCompanionController)
                        putBoolean("isMediaNotificationController", false)
                    })
                }
            }
            super.onDisconnected(session, controller)
        }
        // Configure commands available to the controller in onConnect()
        @OptIn(UnstableApi::class)
        override fun onConnect(
            session: MediaSession,
            controller: MediaSession.ControllerInfo
        ): MediaSession.ConnectionResult {
            Timber.tag("APM").d("connection via: ${controller.packageName}")
            val isMediaNotificationController = session.isMediaNotificationController(controller)
            val isAutomotiveController = session.isAutomotiveController(controller)
            val isAutoCompanionController = session.isAutoCompanionController(controller)
            emit(MusicEvents.CONNECTOR_CONNECTED, Bundle().apply {
                putString("package", controller.packageName)
                putBoolean("isMediaNotificationController", isMediaNotificationController)
                putBoolean("isAutomotiveController", isAutomotiveController)
                putBoolean("isAutoCompanionController", isAutoCompanionController)
            })
            if (controller.packageName in arrayOf(
                    "com.android.systemui",
                    // https://github.com/googlesamples/android-media-controller
                    "com.example.android.mediacontroller",
                    // Android Auto
                    "com.google.android.projection.gearhead"
                )) {
                lastConnectedPackage = controller.packageName
                // HACK: attempt to wake up activity (for legacy APM). if not, start headless.
                if (!isLeanback && !selfWake(controller.packageName)) {
                    onStartCommand(null, 0, 0)
                }
            }
            if (isAutomotiveController || isAutoCompanionController) {
                autoControllers.add(controller)
                if (browseError != null) browseHandler.post { applyBrowseError() }
            }
            return if (
                isMediaNotificationController ||
                isAutomotiveController ||
                isAutoCompanionController
            ) {
                MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                    .setMediaButtonPreferences(customLayout)
                    .setAvailableSessionCommands(sessionCommands ?: MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS)
                    .setAvailablePlayerCommands(playerCommands ?: MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS)
                    .build()
            } else {
                super.onConnect(session, controller)
            }
        }

        override fun onCustomCommand(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            customCommand: SessionCommand,
            args: Bundle
        ): ListenableFuture<SessionResult> {
            when (customCommand.customAction) {
                "shuffle" -> emit(MusicEvents.BUTTON_SHUFFLE)
                "heart" -> emit(MusicEvents.BUTTON_SET_RATING, Bundle())
                else -> emit(MusicEvents.BUTTON_CUSTOM_ACTION, Bundle().apply { putString("customAction", customCommand.customAction) })
            }
            return super.onCustomCommand(session, controller, customCommand, args)
        }

        override fun onGetLibraryRoot(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<MediaItem>> {
            val rootExtras = Bundle().apply {
                putBoolean("android.media.browse.CONTENT_STYLE_SUPPORTED", true)
                putInt("android.media.browse.CONTENT_STYLE_BROWSABLE_HINT", mediaTreeStyle[0])
                putInt("android.media.browse.CONTENT_STYLE_PLAYABLE_HINT",  mediaTreeStyle[1])
            }
            val libraryParams = LibraryParams.Builder().setExtras(rootExtras).build()
            Timber.tag("APM").d("acquiring root: ${browser.packageName}")
            // https://github.com/androidx/media/issues/1731#issuecomment-2411109462
            val mRootItem = when (browser.packageName) {
                "com.google.android.googlequicksearchbox" -> {
                    if (mediaTree[AA_FOR_YOU_KEY] == null) rootItem else forYouItem
                }
                else -> rootItem
            }
            return Futures.immediateFuture(LibraryResult.ofItem(mRootItem, libraryParams))
        }

        override fun onGetChildren(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            parentId: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
            emit(MusicEvents.BUTTON_BROWSE, Bundle().apply { putString("mediaId", parentId) })
            val built = mediaTree[parentId]
            Timber.tag("APM").d("children: ${browser.packageName}, $parentId, built=${built?.size ?: -1}")
            if (!built.isNullOrEmpty()) {
                return Futures.immediateFuture(LibraryResult.ofItemList(built, null))
            }
            // Not built yet: wait for JS (see pendingChildren). If it never comes,
            // answer with whatever exists after the timeout; a later setBrowseTree
            // still reaches the car through notifyChildrenChanged.
            val future = SettableFuture.create<LibraryResult<ImmutableList<MediaItem>>>()
            pendingChildren.getOrPut(parentId) { mutableListOf() }.add(future)
            BROWSE_RETRY_DELAYS_MS.forEach { delay ->
                browseHandler.postDelayed({
                    if (!future.isDone) {
                        emit(MusicEvents.BUTTON_BROWSE, Bundle().apply { putString("mediaId", parentId) })
                    }
                }, delay)
            }
            browseHandler.postDelayed({
                if (!future.isDone) {
                    emit(MusicEvents.BUTTON_BROWSE, Bundle().apply {
                        putString("mediaId", parentId)
                        putBoolean("final", true)
                    })
                }
            }, BROWSE_PENDING_TIMEOUT_MS - BROWSE_FINAL_LEAD_MS)
            browseHandler.postDelayed({
                if (!future.isDone) {
                    pendingChildren[parentId]?.let {
                        it.remove(future)
                        if (it.isEmpty()) {
                            pendingChildren.remove(parentId)
                            reEmittedBrowse.remove(parentId)
                        }
                    }
                    future.set(LibraryResult.ofItemList(mediaTree[parentId] ?: listOf(), null))
                }
            }, BROWSE_PENDING_TIMEOUT_MS)
            return future
        }

        override fun onGetItem(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            mediaId: String
        ): ListenableFuture<LibraryResult<MediaItem>> {
            Timber.tag("APM").d("acquiring item: ${browser.packageName}, $mediaId")
            // emit(MusicEvents.BUTTON_PLAY_FROM_ID, Bundle().apply { putString("id", mediaId) })
            return Futures.immediateFuture(LibraryResult.ofItem(rootItem, null))
        }

        override fun onSearch(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<Void>> {
            Timber.tag("APM").d("searching: ${browser.packageName}, $query")
            searchBrowser = browser
            searchQuery = query
            emit(MusicEvents.BUTTON_SEARCH, Bundle().apply {
                putString("query", query)
            })
            return Futures.immediateFuture(LibraryResult.ofVoid())
        }

        override fun onAddMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>
        ): ListenableFuture<MutableList<MediaItem>> {
            Timber.tag("APM")
                .d("addMediaItem: ${controller.packageName}, ${mediaItems.firstOrNull()?.mediaId}, ${mediaItems.size}")
            // Until setupPlayer() the session drives the placeholder, which renders nothing:
            // media accepted here would "play" in silence and be dropped by the player swap.
            // A request to play still reaches JS: onSetMediaItems records it before this runs.
            if (!isPlayerSetUp()) {
                return Futures.immediateFailedFuture(UnsupportedOperationException("player not set up"))
            }
            return super.onAddMediaItems(mediaSession, controller, mediaItems)
        }

        override fun onSetMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>,
            startIndex: Int,
            startPositionMs: Long
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            Timber.tag("APM").d("setMediaItem: ${controller.packageName}, ${mediaItems.firstOrNull()?.mediaId}")
            if (mediaItems.isEmpty()) {
                return Futures.immediateFailedFuture(UnsupportedOperationException("no media items"))
            }
            // Kept as well as emitted (PendingRemoteRequest): one that starts the
            // process comes before any JS can hear it.
            fun tellJs() {
                if (mediaItems[0].requestMetadata.searchQuery == null) {
                    val request = Bundle().apply { putString("id", mediaItems[0].mediaId) }
                    emit(MusicEvents.BUTTON_PLAY_FROM_ID, PendingRemoteRequest.record(MusicEvents.BUTTON_PLAY_FROM_ID, request))
                } else {
                    val request = Bundle().apply { putString("query", mediaItems[0].requestMetadata.searchQuery) }
                    emit(MusicEvents.BUTTON_PLAY_FROM_SEARCH, PendingRemoteRequest.record(MusicEvents.BUTTON_PLAY_FROM_SEARCH, request))
                }
            }
            // Before any JS there is nobody to hear the request, and the Google app is not one
            // of the controllers onConnect starts JS for: it also connects just to browse. A
            // song asked of Gemini was kept for a JS that never came, and Gemini gave up after
            // 10 s, every time, until the app was opened (124ckhdh402). A "prepare" is neither
            // kept nor starts anything. Only a platform controller's request (playFromSearch and
            // the like) is answered in one turn, as ColdPlayer needs, and Gemini's is one.
            if (!isPlayerSetUp() && !isLeanback && isGoogleApp(controller) &&
                controller.controllerVersion == MediaSession.ControllerInfo.LEGACY_CONTROLLER_VERSION) {
                coldPlayer.hold {
                    tellJs()
                    // As onPlaybackResumption does. The promotion it arms is wanted here: Android
                    // lets the service go foreground for 10 s from this request, and the song may
                    // come later.
                    if (!commandStarted) this@MusicService.onStartCommand(null, 0, 0)
                }
                return Futures.immediateFuture(
                    MediaSession.MediaItemsWithStartPosition(ImmutableList.of(), C.INDEX_UNSET, C.TIME_UNSET)
                )
            }
            tellJs()
            return super.onSetMediaItems(
                mediaSession,
                controller,
                mediaItems,
                startIndex,
                startPositionMs
            )
        }

        override fun onMediaButtonEvent(
            session: MediaSession,
            controllerInfo: MediaSession.ControllerInfo,
            intent: Intent
        ): Boolean {
            return onMediaKeyEvent(intent) ?: super.onMediaButtonEvent(session, controllerInfo, intent)
        }

        override fun onGetSearchResult(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
            Timber.tag("APM").d("searching2: ${browser.packageName}, $query")
            return Futures.immediateFuture(LibraryResult.ofItemList(searchResults, null))
        }

        override fun onPlaybackResumption(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            Timber.tag("APM").d("triggered onPlaybackResumption")
            // Kept for JS either way (PendingRemoteRequest): with the player not
            // set up yet, there is no JS to hear it at all.
            val request = PendingRemoteRequest.record(MusicEvents.PLAYBACK_RESUME, Bundle().apply {
                putString("package", controller.packageName)
            })
            try {
                this@MusicService.player
                emit(MusicEvents.PLAYBACK_RESUME, request)
            } catch (e: Exception) {
                // player has not been initialized; forcefully trigger onStartCommand
                this@MusicService.onStartCommand(null, 0, 0)
            }
            return super.onPlaybackResumption(mediaSession, controller)
        }
    }

    private fun getPendingIntentFlags(): Int {
        return PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_CANCEL_CURRENT
    }
}

