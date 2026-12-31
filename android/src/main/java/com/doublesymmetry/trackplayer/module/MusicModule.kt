package com.doublesymmetry.trackplayer.module

import androidx.media3.common.PlaybackException
import android.annotation.SuppressLint
import android.content.*
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.support.v4.media.RatingCompat
import androidx.media3.common.MediaItem
import androidx.media.utils.MediaConstants
import com.lovegaoshi.kotlinaudio.models.Capability
import com.lovegaoshi.kotlinaudio.models.RepeatMode
import com.doublesymmetry.trackplayer.model.State
import com.doublesymmetry.trackplayer.model.Track
import com.doublesymmetry.trackplayer.module.MusicEvents.Companion.EVENT_INTENT
import com.doublesymmetry.trackplayer.service.MusicService
import com.doublesymmetry.trackplayer.utils.AppForegroundTracker
import com.doublesymmetry.trackplayer.utils.AutoConnectionDetector
import com.doublesymmetry.trackplayer.utils.RejectionException
import com.doublesymmetry.trackplayer.NativeTrackPlayerSpec
import com.facebook.react.bridge.*
import androidx.media3.common.Player
import androidx.media3.session.MediaBrowser
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import com.doublesymmetry.trackplayer.utils.buildMediaItem
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import timber.log.Timber
import java.util.*
import androidx.core.net.toUri
import com.facebook.react.module.annotations.ReactModule
import com.lovegaoshi.kotlinaudio.models.AudioPlayerState
import com.lovegaoshi.kotlinaudio.player.components.SwitchIntents


/**
 * @author Milen Pivchev @mpivchev
 */
@ReactModule(name = MusicModule.NAME)
class MusicModule(reactContext: ReactApplicationContext) : NativeTrackPlayerSpec(reactContext),
    ServiceConnection {
    private var playerOptions: Bundle? = null
    private var isServiceBound = false
    private var playerSetUpPromise: Promise? = null

    // Everything setupPlayer() attaches to the system, so a LATER setupPlayer() can detach it
    // first. Each of these holds binder objects, and the process has a ceiling on those: once
    // BinderProxy.ProxyMap passes its watermark, AOSP dumps its histogram, and from API 36 that
    // dump calls enableAppFreezer() — which an ordinary app may not do, so it throws
    // SecurityException on whatever binder read happened to trip it. See MusicService.onCreate:
    // creating the MediaSession is a burst of fresh proxies, so that is where it lands, and the
    // crash names a service that did nothing wrong.
    //
    // setupPlayer() runs more than once per process. It rejects while the service is bound, but
    // onServiceDisconnected clears that flag, so every service death lets the app set up again —
    // and before this, each pass added a receiver, a binding and a browser that nothing ever
    // released. A long session with a few service deaths walked straight into the ceiling.
    private var eventReceiver: MusicEvents? = null
    // Distinct from isServiceBound, which is the CONNECTED state the callbacks report. This one
    // is "we called bindService and owe an unbindService", which stays true across a disconnect.
    private var bindingRegistered = false
    private var browserFuture: ListenableFuture<MediaBrowser>? = null
    private val scope = MainScope()
    private lateinit var musicService: MusicService
    private val context = reactContext

    override fun getName() = NAME

    companion object {
        const val NAME = "TrackPlayer"
    }

    override fun addListener(eventType: String) {
        // No implementation needed for TurboModule
        // This implements the abstract method required by NativeTrackPlayerSpec
    }

    override fun removeListeners(count: Double) {
        // No implementation needed for TurboModule
        // This implements the abstract method required by NativeTrackPlayerSpec
    }

    override fun initialize() {
        AppForegroundTracker.start()
        AutoConnectionDetector.install(context)
    }

    override fun onServiceConnected(name: ComponentName, service: IBinder) {
        launchInScope {
            // If a binder already exists, don't get a new one
            if (!::musicService.isInitialized) {
                // Safe cast, not a hard one. The binder is only ours when it comes from a
                // MusicService living in THIS process: if the package was replaced underneath a
                // running process, the system can hand back a proxy to the outgoing one, which is
                // a BinderProxy and not a MusicBinder. A hard cast turns that into a crash inside
                // this coroutine, which nothing catches. Failing setupPlayer() instead leaves the
                // app able to retry once the new service is up.
                val binder = service as? MusicService.MusicBinder
                if (binder == null) {
                    Timber.tag("RNTP")
                        .w("onServiceConnected: %s is not our MusicBinder, ignoring", service)
                    playerSetUpPromise?.reject(
                        "player_setup_failed",
                        "The music service connection did not return this process' player."
                    )
                    playerSetUpPromise = null
                    return@launchInScope
                }
                musicService = binder.service
                musicService.setupPlayer(playerOptions)
                playerSetUpPromise?.resolve(null)
            }

            isServiceBound = true
        }
    }

    /**
     * Called when a connection to the Service has been lost.
     */
    override fun onServiceDisconnected(name: ComponentName) {
        launchInScope {
            isServiceBound = false
        }
    }

    /**
     * Detach everything [setupPlayer] attached. Called before a new setup and when the React
     * context goes away, so the binder objects these hold are handed back instead of accumulating
     * for the life of the process — see the fields' comment for what accumulating costs.
     *
     * Every step is guarded on its own: teardown runs on paths that are already going wrong (a
     * dead service, a context being torn down), and a throw here would replace a recoverable
     * state with a crash. Android also throws IllegalArgumentException for a receiver or a
     * connection it does not consider registered, which is the state we want anyway.
     */
    private fun releaseBindings() {
        eventReceiver?.let {
            try {
                context.unregisterReceiver(it)
            } catch (e: IllegalArgumentException) {
                Timber.tag("RNTP").d(e, "Event receiver was already unregistered")
            }
        }
        eventReceiver = null

        browserFuture?.let {
            try {
                MediaController.releaseFuture(it)
            } catch (e: Exception) {
                Timber.tag("RNTP").w(e, "Could not release the media browser")
            }
        }
        browserFuture = null

        if (bindingRegistered) {
            try {
                context.unbindService(this)
            } catch (e: IllegalArgumentException) {
                Timber.tag("RNTP").d(e, "Service connection was already unbound")
            }
            bindingRegistered = false
        }
    }

    /**
     * The React context is going away — with it the receiver's emit target, so nothing is served
     * by keeping any of this attached.
     */
    override fun invalidate() {
        releaseBindings()
        super.invalidate()
    }

    /**
     * Checks wither service is bound, or rejects. Returns whether promise was rejected.
     */
    private fun verifyServiceBoundOrReject(promise: Promise): Boolean {
        if (!isServiceBound) {
            promise.reject(
                "player_not_initialized",
                "The player is not initialized. Call setupPlayer first."
            )
            return true
        }

        return false
    }

    private fun bundleToTrack(bundle: Bundle): Track {
        return Track(context, bundle, 0)
    }

    private fun hashmapToMediaItem(hashmap: HashMap<String, String>): MediaItem {
        val mediaUri = hashmap["mediaUri"]
        val iconUri = hashmap["iconUri"]

        val extras = Bundle()
        hashmap["groupTitle"]?.let {
            extras.putString(
                MediaConstants.DESCRIPTION_EXTRAS_KEY_CONTENT_STYLE_GROUP_TITLE, it)
        }
        hashmap["contentStyle"]?.toInt()?.let {
            extras.putInt(
                MediaConstants.DESCRIPTION_EXTRAS_KEY_CONTENT_STYLE_SINGLE_ITEM, it)
        }
        hashmap["childrenPlayableContentStyle"]?.toInt()?.let {
            extras.putInt(
                MediaConstants.DESCRIPTION_EXTRAS_KEY_CONTENT_STYLE_PLAYABLE, it)
        }
        hashmap["childrenBrowsableContentStyle"]?.toInt()?.let {
            extras.putInt(
                MediaConstants.DESCRIPTION_EXTRAS_KEY_CONTENT_STYLE_BROWSABLE, it)
        }

        // playbackProgress should contain a string representation of a number between 0 and 1 if present
        hashmap["playbackProgress"]?.toDouble()?.let {
            if (it > 0.98) {
                extras.putInt(
                    MediaConstants.DESCRIPTION_EXTRAS_KEY_COMPLETION_STATUS,
                    MediaConstants.DESCRIPTION_EXTRAS_VALUE_COMPLETION_STATUS_FULLY_PLAYED)
            } else if (it == 0.0) {
                extras.putInt(
                    MediaConstants.DESCRIPTION_EXTRAS_KEY_COMPLETION_STATUS,
                    MediaConstants.DESCRIPTION_EXTRAS_VALUE_COMPLETION_STATUS_NOT_PLAYED)
            } else {
                extras.putInt(
                    MediaConstants.DESCRIPTION_EXTRAS_KEY_COMPLETION_STATUS,
                    MediaConstants.DESCRIPTION_EXTRAS_VALUE_COMPLETION_STATUS_PARTIALLY_PLAYED)
                extras.putDouble(
                    MediaConstants.DESCRIPTION_EXTRAS_KEY_COMPLETION_PERCENTAGE, it)
            }
        }
        return buildMediaItem(
            isPlayable = hashmap["playable"]?.toInt() != 1,
            title = hashmap["title"],
            mediaId = hashmap["mediaId"] ?: "no-media-id",
            imageUri = iconUri?.toUri(),
            artist = hashmap["subtitle"],
            subtitle = hashmap["subtitle"],
            sourceUri = mediaUri?.toUri(),
            extras = extras
        )
    }

    private fun readableArrayToMediaItems(data: ArrayList<HashMap<String, String>>): MutableList<MediaItem> {
        return data.map {
            hashmapToMediaItem(it)
        }.toMutableList()
    }

    private fun rejectWithException(callback: Promise, exception: Exception) {
        when (exception) {
            is RejectionException -> {
                callback.reject(exception.code, exception)
            }
            else -> {
                callback.reject("runtime_exception", exception)
            }
        }
    }

    private fun readableArrayToTrackList(data: ReadableArray?): MutableList<Track> {
        val bundleList = Arguments.toList(data)
        if (bundleList !is ArrayList) {
            throw RejectionException("invalid_parameter", "Was not given an array of tracks")
        }
        return bundleList.map {
            if (it is Bundle) {
                bundleToTrack(it)
            } else {
                throw RejectionException(
                    "invalid_track_object",
                    "Track was not a dictionary type"
                )
            }
        }.toMutableList()
    }

    /* ****************************** API ****************************** */
    override fun getTypedExportedConstants(): MutableMap<String, Any> {
        return HashMap<String, Any>().apply {
            // Capabilities
            this["CAPABILITY_PLAY"] = Capability.PLAY.ordinal
            this["CAPABILITY_PLAY_FROM_ID"] = Capability.PLAY_FROM_ID.ordinal
            this["CAPABILITY_PLAY_FROM_SEARCH"] = Capability.PLAY_FROM_SEARCH.ordinal
            this["CAPABILITY_PAUSE"] = Capability.PAUSE.ordinal
            this["CAPABILITY_STOP"] = Capability.STOP.ordinal
            this["CAPABILITY_SEEK_TO"] = Capability.SEEK_TO.ordinal
            this["CAPABILITY_SKIP"] = OnErrorAction.SKIP.ordinal
            this["CAPABILITY_SKIP_TO_NEXT"] = Capability.SKIP_TO_NEXT.ordinal
            this["CAPABILITY_SKIP_TO_PREVIOUS"] = Capability.SKIP_TO_PREVIOUS.ordinal
            this["CAPABILITY_SET_RATING"] = Capability.SET_RATING.ordinal
            this["CAPABILITY_JUMP_FORWARD"] = Capability.JUMP_FORWARD.ordinal
            this["CAPABILITY_JUMP_BACKWARD"] = Capability.JUMP_BACKWARD.ordinal

            // States
            this["STATE_NONE"] = State.None.state
            this["STATE_READY"] = State.Ready.state
            this["STATE_PLAYING"] = State.Playing.state
            this["STATE_PAUSED"] = State.Paused.state
            this["STATE_STOPPED"] = State.Stopped.state
            this["STATE_BUFFERING"] = State.Buffering.state
            this["STATE_LOADING"] = State.Loading.state

            // Rating Types
            this["RATING_HEART"] = RatingCompat.RATING_HEART
            this["RATING_THUMBS_UP_DOWN"] = RatingCompat.RATING_THUMB_UP_DOWN
            this["RATING_3_STARS"] = RatingCompat.RATING_3_STARS
            this["RATING_4_STARS"] = RatingCompat.RATING_4_STARS
            this["RATING_5_STARS"] = RatingCompat.RATING_5_STARS
            this["RATING_PERCENTAGE"] = RatingCompat.RATING_PERCENTAGE

            // Repeat Modes
            this["REPEAT_OFF"] = Player.REPEAT_MODE_OFF
            this["REPEAT_TRACK"] = Player.REPEAT_MODE_ONE
            this["REPEAT_QUEUE"] = Player.REPEAT_MODE_ALL

            // TODO: not implemented
            this["PITCH_ALGORITHM_LINEAR"] = -1
            this["PITCH_ALGORITHM_MUSIC"] = -1
            this["PITCH_ALGORITHM_VOICE"] = -1
            this["CAPABILITY_LIKE"] = -1
            this["CAPABILITY_DISLIKE"] = -1
            this["CAPABILITY_BOOKMARK"] = -1
            this["CAPABILITY_SHUFFLE"] = Capability.SHUFFLE.ordinal

        }
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    override fun setupPlayer(options: ReadableMap?, background: Boolean, promise: Promise) {
        if (isServiceBound) {
            promise.reject(
                "player_already_initialized",
                "The player has already been initialized via setupPlayer."
            )
            return
        }

        // prevent crash Fatal Exception: android.app.RemoteServiceException$ForegroundServiceDidNotStartInTimeException
        if (!background
            && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
            && AppForegroundTracker.backgrounded) {
            promise.reject(
                "android_cannot_setup_player_in_background",
                "On Android the app must be in the foreground when setting up the player."
            )
            return
        }


        val bundledData = Arguments.toBundle(options)

        playerSetUpPromise = promise
        playerOptions = bundledData

        // A previous setup may still be attached: this method only refuses while the service is
        // CONNECTED, and a service death clears that. Detach first, or every death leaks a
        // receiver, a binding and a browser — and duplicate receivers also mean the JS side gets
        // each event once per surviving registration.
        releaseBindings()

        val receiver = MusicEvents(context)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(
                receiver,
                IntentFilter(EVENT_INTENT), Context.RECEIVER_NOT_EXPORTED
            )
        } else {
            context.registerReceiver(
                receiver,
                IntentFilter(EVENT_INTENT)
            )
        }
        eventReceiver = receiver

        val musicModule = this
        try {
            Intent(context, MusicService::class.java).also { intent ->
                context.bindService(intent, musicModule, Context.BIND_AUTO_CREATE)
                bindingRegistered = true
                val sessionToken =
                    SessionToken(context, ComponentName(context, MusicService::class.java))
                // Nothing reads this browser — the connection itself is the point, it is what
                // brings the media session up alongside the bound service. Keep the future so
                // releaseBindings() can hand the connection back: a MediaBrowser left connected
                // is the heaviest of the three leaks here, holding a controller's worth of
                // binder objects for as long as the process lives.
                browserFuture = MediaBrowser.Builder(context, sessionToken).buildAsync()
            }
        } catch (exception: Exception) {
            Timber.tag("RNTP").w(exception, "Could not initialize service")
            throw exception
        }
    }

    override fun updateOptions(data: ReadableMap?, callback: Promise) = launchInScope {
        if (verifyServiceBoundOrReject(callback)) return@launchInScope

        val options = Arguments.toBundle(data)

        options?.let {
            musicService.updateOptions(it)
        }

        callback.resolve(null)
    }

    override fun setEqualizerPreset(preset: Double, callback: Promise) = launchInScope {
        musicService.setEqualizerPreset(preset.toInt())
        callback.resolve(null)
    }

    override fun getCurrentEqualizerPreset(callback: Promise) = launchInScope {
        callback.resolve(musicService.getCurrentEqualizerPreset())
    }

    override fun getEqualizerPresets(callback: Promise) = launchInScope {
        callback.resolve(Arguments.fromList(musicService.getEqualizerPresets()))
    }

    // Cross-platform Equalizer Band API

    override fun setEqualizerEnabled(enabled: Boolean, callback: Promise) = launchInScope {
        if (verifyServiceBoundOrReject(callback)) return@launchInScope
        musicService.setEqualizerEnabled(enabled)
        callback.resolve(null)
    }

    override fun getEqualizerEnabled(callback: Promise) = launchInScope {
        if (verifyServiceBoundOrReject(callback)) return@launchInScope
        callback.resolve(musicService.getEqualizerEnabled())
    }

    override fun setEqualizerBand(band: Double, gain: Double, callback: Promise) = launchInScope {
        if (verifyServiceBoundOrReject(callback)) return@launchInScope
        musicService.setEqualizerBand(band.toInt(), gain.toFloat())
        callback.resolve(null)
    }

    override fun setEqualizerBands(gains: ReadableArray?, callback: Promise) = launchInScope {
        if (verifyServiceBoundOrReject(callback)) return@launchInScope
        val gainsList = mutableListOf<Float>()
        gains?.let {
            for (i in 0 until it.size()) {
                gainsList.add(it.getDouble(i).toFloat())
            }
        }
        musicService.setEqualizerBands(gainsList)
        callback.resolve(null)
    }

    override fun getEqualizerBands(callback: Promise) = launchInScope {
        if (verifyServiceBoundOrReject(callback)) return@launchInScope
        callback.resolve(Arguments.fromList(musicService.getEqualizerBands()))
    }

    override fun getEqualizerFrequencies(callback: Promise) = launchInScope {
        if (verifyServiceBoundOrReject(callback)) return@launchInScope
        callback.resolve(Arguments.fromList(musicService.getEqualizerFrequencies()))
    }

    override fun applyEqualizerPreset(presetIndex: Double, callback: Promise) = launchInScope {
        if (verifyServiceBoundOrReject(callback)) return@launchInScope
        musicService.applyEqualizerPreset(presetIndex.toInt())
        callback.resolve(null)
    }

    override fun getEqualizerPresetNames(callback: Promise) = launchInScope {
        if (verifyServiceBoundOrReject(callback)) return@launchInScope
        callback.resolve(Arguments.fromList(musicService.getEqualizerPresetNames()))
    }

    override fun resetEqualizer(callback: Promise) = launchInScope {
        if (verifyServiceBoundOrReject(callback)) return@launchInScope
        musicService.resetEqualizer()
        callback.resolve(null)
    }

    override fun setLoudnessEnhance(gain: Double, callback: Promise) = launchInScope {
        musicService.setLoudnessEnhance(gain.toInt())
        callback.resolve(null)
    }

    // Audio Effects (BassBoost, Loudness, Virtualizer)

    override fun setBassBoostEnabled(enabled: Boolean, callback: Promise) = launchInScope {
        if (verifyServiceBoundOrReject(callback)) return@launchInScope
        musicService.setBassBoostEnabled(enabled)
        callback.resolve(null)
    }

    override fun setBassBoostLevel(level: Double, callback: Promise) = launchInScope {
        if (verifyServiceBoundOrReject(callback)) return@launchInScope
        musicService.setBassBoostLevel(level.toFloat())
        callback.resolve(null)
    }

    override fun setLoudnessEnabled(enabled: Boolean, callback: Promise) = launchInScope {
        if (verifyServiceBoundOrReject(callback)) return@launchInScope
        musicService.setLoudnessEnabled(enabled)
        callback.resolve(null)
    }

    override fun setLoudnessLevel(level: Double, callback: Promise) = launchInScope {
        if (verifyServiceBoundOrReject(callback)) return@launchInScope
        musicService.setLoudnessLevel(level.toFloat())
        callback.resolve(null)
    }

    override fun setVirtualizerEnabled(enabled: Boolean, callback: Promise) = launchInScope {
        if (verifyServiceBoundOrReject(callback)) return@launchInScope
        musicService.setVirtualizerEnabled(enabled)
        callback.resolve(null)
    }

    override fun setVirtualizerLevel(level: Double, callback: Promise) = launchInScope {
        if (verifyServiceBoundOrReject(callback)) return@launchInScope
        musicService.setVirtualizerLevel(level.toFloat())
        callback.resolve(null)
    }

    override fun setBalance(balance: Double, callback: Promise) = launchInScope {
        if (verifyServiceBoundOrReject(callback)) return@launchInScope
        musicService.setBalance(balance.toFloat())
        callback.resolve(null)
    }

    override fun add(data: ReadableArray?, insertBeforeIndex: Double, callback: Promise) = launchInScope {
        if (verifyServiceBoundOrReject(callback)) return@launchInScope

        val insertB4Index = insertBeforeIndex.toInt()

        try {
            val tracks = readableArrayToTrackList(data)
            if (insertB4Index < -1 || insertB4Index > musicService.tracks.size) {
                callback.reject("index_out_of_bounds", "The track index is out of bounds")
                return@launchInScope
            }
            val index = if (insertB4Index == -1) musicService.tracks.size else insertB4Index
            musicService.add(
                tracks,
                index
            )
            callback.resolve(index)
        } catch (exception: Exception) {
            rejectWithException(callback, exception)
        }
    }

    override fun load(data: ReadableMap?, callback: Promise) = launchInScope {
        if (verifyServiceBoundOrReject(callback)) return@launchInScope
        if (data == null) {
            callback.resolve(null)
            return@launchInScope
        }
        val bundle = Arguments.toBundle(data)
        if (bundle is Bundle) {
            // Of this load, not of the track: it must not come back with getActiveTrack.
            val switchAt = switchTime(bundle.getDouble(MusicService.SWITCH_AT_KEY))
            bundle.remove(MusicService.SWITCH_AT_KEY)
            musicService.load(bundleToTrack(bundle), switchAt)

            // Update heart state based on rating (for notification icon)
            try {
                val rating = bundle.get("rating")
                val heartState = when (rating) {
                    is Number -> rating.toDouble() > 0
                    is Boolean -> rating
                    else -> false
                }
                musicService.setHeartState(heartState)
            } catch (_: Exception) { }

            callback.resolve(null)
        } else {
            callback.reject("invalid_track_object", "Track was not a dictionary type")
        }
    }

    override fun move(fromIndex: Double, toIndex: Double, callback: Promise) = launchInScope {
        if (verifyServiceBoundOrReject(callback)) return@launchInScope
        musicService.move(fromIndex.toInt(), toIndex.toInt())
        callback.resolve(null)
    }

    override fun remove(data: ReadableArray?, callback: Promise) = launchInScope {
        if (verifyServiceBoundOrReject(callback)) return@launchInScope
        val inputIndexes = Arguments.toList(data)
        if (inputIndexes != null) {
            val size = musicService.tracks.size
            val indexes: ArrayList<Int> = ArrayList()
            for (inputIndex in inputIndexes) {
                val index = inputIndex as? Int ?: inputIndex.toString().toInt()
                if (index < 0 || index >= size) {
                    callback.reject(
                        "index_out_of_bounds",
                        "One or more indexes was out of bounds"
                    )
                    return@launchInScope
                }
                indexes.add(index)
            }
            musicService.remove(indexes)
        }
        callback.resolve(null)
    }

    override fun updateMetadataForTrack(index: Double, map: ReadableMap?, callback: Promise) =
        launchInScope {
            if (verifyServiceBoundOrReject(callback)) return@launchInScope

            val indexInt = index.toInt()
            if (indexInt < 0 || indexInt >= musicService.tracks.size) {
                callback.reject("index_out_of_bounds", "The index is out of bounds")
            } else {
                val context: ReactContext = context
                val track = musicService.tracks[indexInt]
                track.setMetadata(context, Arguments.toBundle(map), 0)
                musicService.updateMetadataForTrack(indexInt, track)

                callback.resolve(null)
            }
        }

    override fun updateNowPlayingMetadata(map: ReadableMap?, callback: Promise) = launchInScope {
        if (verifyServiceBoundOrReject(callback)) return@launchInScope

        if (musicService.tracks.isEmpty()) {
            callback.reject("no_current_item", "There is no current item in the player")
            return@launchInScope
        }

        Arguments.toBundle(map)?.let {
            // Merge into the live track — building a new one from a metadata-only bundle
            // would drop its audio url (see MusicService.updateNowPlayingMetadata).
            musicService.updateNowPlayingMetadata(context, it)

            // Update heart state based on rating (for notification icon)
            try {
                val rating = it.get("rating")
                if (rating != null) {
                    val heartState = when (rating) {
                        is Number -> rating.toDouble() > 0
                        is Boolean -> rating
                        else -> false
                    }
                    musicService.setHeartState(heartState)
                }
            } catch (_: Exception) { }
        }

        callback.resolve(null)
    }

    override fun setTrackPlayable(trackIndex: Double, playable: Boolean, callback: Promise) = launchInScope {
        if (verifyServiceBoundOrReject(callback)) return@launchInScope

        val index = trackIndex.toInt()
        if (index < 0 || index >= musicService.tracks.size) {
            callback.reject("index_out_of_bounds", "The track index is out of bounds")
            return@launchInScope
        }

        musicService.setTrackPlayable(index, playable)
        callback.resolve(null)
    }

    override fun removeUpcomingTracks(callback: Promise) = launchInScope {
        if (verifyServiceBoundOrReject(callback)) return@launchInScope

        musicService.removeUpcomingTracks()
        callback.resolve(null)
    }

    override fun skip(index: Double, initialPosition: Double, callback: Promise) = launchInScope {
        if (verifyServiceBoundOrReject(callback)) return@launchInScope
        musicService.skip(index.toInt())
        if (initialPosition >= 0) {
            musicService.seekTo(initialPosition.toFloat())
        }

        callback.resolve(null)
    }

    override fun skipToNext(initialTime: Double, callback: Promise) = launchInScope {
        if (verifyServiceBoundOrReject(callback)) return@launchInScope

        musicService.skipToNext()

        if (initialTime >= 0) {
            musicService.seekTo(initialTime.toFloat())
        }

        callback.resolve(null)
    }

    override fun skipToPrevious(initialTime: Double, callback: Promise) = launchInScope {
        if (verifyServiceBoundOrReject(callback)) return@launchInScope

        musicService.skipToPrevious()

        if (initialTime >= 0) {
            musicService.seekTo(initialTime.toFloat())
        }

        callback.resolve(null)
    }

    override fun reset(callback: Promise) = launchInScope {
        if (verifyServiceBoundOrReject(callback)) return@launchInScope

        musicService.stop()
        delay(300) // Allow playback to stop
        musicService.clear()

        callback.resolve(null)
    }

    override fun play(callback: Promise) = launchInScope {
        if (verifyServiceBoundOrReject(callback)) return@launchInScope

        musicService.play()
        callback.resolve(null)
    }

    override fun pause(callback: Promise) = launchInScope {
        if (verifyServiceBoundOrReject(callback)) return@launchInScope

        musicService.pause()
        callback.resolve(null)
    }

    override fun stop(callback: Promise) = launchInScope {
        if (verifyServiceBoundOrReject(callback)) return@launchInScope

        musicService.stop()
        callback.resolve(null)
    }

    override fun seekTo(seconds: Double, callback: Promise) = launchInScope {
        if (verifyServiceBoundOrReject(callback)) return@launchInScope

        musicService.seekTo(seconds.toFloat())
        callback.resolve(null)
    }

    override fun seekBy(offset: Double, callback: Promise) = launchInScope {
        if (verifyServiceBoundOrReject(callback)) return@launchInScope

        musicService.seekBy(offset.toFloat())
        callback.resolve(null)
    }

    override fun retry(callback: Promise) = launchInScope {
        if (verifyServiceBoundOrReject(callback)) return@launchInScope

        musicService.retry()
        callback.resolve(null)
    }

    override fun setVolume(volume: Double, callback: Promise) = launchInScope {
        if (verifyServiceBoundOrReject(callback)) return@launchInScope

        musicService.setVolume(volume.toFloat())
        callback.resolve(null)
    }

    override fun getVolume(callback: Promise) = launchInScope {
        if (verifyServiceBoundOrReject(callback)) return@launchInScope

        callback.resolve(musicService.getVolume())
    }

    override fun setRate(rate: Double, callback: Promise) = launchInScope {
        if (verifyServiceBoundOrReject(callback)) return@launchInScope

        musicService.setRate(rate.toFloat())
        callback.resolve(null)
    }

    override fun getPitch(callback: Promise) = launchInScope {
        if (verifyServiceBoundOrReject(callback)) return@launchInScope

        callback.resolve(musicService.getPitch())
    }

    override fun setPitch(rate: Double, callback: Promise) = launchInScope {
        if (verifyServiceBoundOrReject(callback)) return@launchInScope

        musicService.setPitch(rate.toFloat())
        callback.resolve(null)
    }

    override fun getRate(callback: Promise) = launchInScope {
        if (verifyServiceBoundOrReject(callback)) return@launchInScope

        callback.resolve(musicService.getRate())
    }

    override fun setRepeatMode(mode: Double, callback: Promise) = launchInScope {
        if (verifyServiceBoundOrReject(callback)) return@launchInScope

        musicService.setRepeatMode(RepeatMode.fromOrdinal(mode.toInt()))
        callback.resolve(null)
    }

    override fun getRepeatMode(callback: Promise) = launchInScope {
        if (verifyServiceBoundOrReject(callback)) return@launchInScope

        callback.resolve(musicService.getRepeatMode().ordinal)
    }

    override fun setPlayWhenReady(playWhenReady: Boolean, callback: Promise) = launchInScope {
        if (verifyServiceBoundOrReject(callback)) return@launchInScope

        musicService.playWhenReady = playWhenReady
        callback.resolve(null)
    }

    override fun getPlayWhenReady(callback: Promise) = launchInScope {
        if (verifyServiceBoundOrReject(callback)) return@launchInScope

        callback.resolve(musicService.playWhenReady)
    }

    override fun getTrack(index: Double, callback: Promise) = launchInScope {
        if (verifyServiceBoundOrReject(callback)) return@launchInScope

        if( index < 0 || index >= musicService.tracks.size) {
            callback.resolve(null)
            return@launchInScope
        }

        val originalItem = musicService.tracks[index.toInt()].originalItem
        callback.resolve(if(originalItem == null) null else Arguments.fromBundle(originalItem))
    }

    override fun getQueue(callback: Promise) = launchInScope {
        if (verifyServiceBoundOrReject(callback)) return@launchInScope

        callback.resolve(Arguments.fromList(musicService.tracks.map { it.originalItem }))
    }

    override fun setQueue(data: ReadableArray?, callback: Promise) = launchInScope {
        if (verifyServiceBoundOrReject(callback)) return@launchInScope

        try {
            musicService.clear()
            musicService.add(readableArrayToTrackList(data))
            callback.resolve(null)
        } catch (exception: Exception) {
            rejectWithException(callback, exception)
        }
    }

    override fun getActiveTrackIndex(callback: Promise) = launchInScope {
        if (verifyServiceBoundOrReject(callback)) return@launchInScope
        callback.resolve(
            if (musicService.tracks.isEmpty()) null else musicService.getCurrentTrackIndex()
        )
    }

    override fun getActiveTrack(callback: Promise) = launchInScope {
        if (verifyServiceBoundOrReject(callback)) return@launchInScope
        if(musicService.tracks.isEmpty()) {
            callback.resolve(null)
            return@launchInScope
        }

        val activeTrack = musicService.tracks[musicService.getCurrentTrackIndex()].originalItem
        callback.resolve(if(activeTrack == null) null else Arguments.fromBundle(activeTrack))
    }


    override fun getProgress(callback: Promise) = launchInScope {
        if (verifyServiceBoundOrReject(callback)) return@launchInScope
        val bundle = Bundle()
        bundle.putDouble("duration", musicService.getDurationInSeconds())
        bundle.putDouble("position", musicService.getPositionInSeconds())
        bundle.putDouble("buffered", musicService.getBufferedPositionInSeconds())
        callback.resolve(Arguments.fromBundle(bundle))
    }

    override fun getPlaybackState(callback: Promise) = launchInScope {
        if (verifyServiceBoundOrReject(callback)) return@launchInScope
        // Plus where the player stands with the audio focus (Android only): an app preparing
        // this player paused can tell a stop of its other output caused by this player taking
        // the focus from one caused by another app.
        val bundle = musicService.getPlayerStateBundle(musicService.state)
        bundle.putString("audioFocus", musicService.audioFocusState)
        callback.resolve(Arguments.fromBundle(bundle))
    }

    override fun setAnimatedVolume(volume: Double, duration: Double, interval: Double, msg: String, callback: Promise) = launchInScope {
        if (verifyServiceBoundOrReject(callback)) return@launchInScope
        musicService.setAnimatedVolume(volume.toFloat(), duration.toLong(), interval.toLong(), msg).await()
        delay(duration.toLong())
        callback.resolve(null)
    }

    override fun fadeOutPause(duration: Double, interval: Double, callback: Promise) = launchInScope {
        if (verifyServiceBoundOrReject(callback)) return@launchInScope
        musicService.fadeOutPause(duration.toLong(), interval.toLong())
        delay(duration.toLong())
        callback.resolve(null)
    }

    override fun fadeOutNext(duration: Double, interval: Double, toVolume: Double, callback: Promise) = launchInScope {
        if (verifyServiceBoundOrReject(callback)) return@launchInScope
        musicService.fadeOutNext(duration.toLong(), interval.toLong(), toVolume.toFloat())
        delay(duration.toLong())
        callback.resolve(null)
    }

    override fun fadeOutPrevious(duration: Double, interval: Double, toVolume: Double, callback: Promise) = launchInScope {
        if (verifyServiceBoundOrReject(callback)) return@launchInScope
        musicService.fadeOutPrevious(duration.toLong(), interval.toLong(), toVolume.toFloat())
        delay(duration.toLong())
        callback.resolve(null)
    }

    override fun fadeOutJump(
        index: Double,
        duration: Double,
        interval: Double,
        toVolume: Double,
        callback: Promise
    ) = launchInScope {
        if (verifyServiceBoundOrReject(callback)) return@launchInScope
        musicService.fadeOutJump(index.toInt(), duration.toLong(), interval.toLong(), toVolume.toFloat())
        delay(duration.toLong())
        callback.resolve(null)
    }
    
    override fun setBrowseTree(mediaItems: ReadableMap, callback: Promise) = launchInScope {
        if (verifyServiceBoundOrReject(callback)) return@launchInScope
        val mediaItemsMap = mediaItems.toHashMap()
        musicService.mediaTree = mediaItemsMap.mapValues { readableArrayToMediaItems(it.value as ArrayList<HashMap<String, String>>) }
        Timber.tag("APM").d("refreshing browseTree")
        musicService.onBrowseTreeChanged()
        callback.resolve(musicService.mediaTree.toString())
    }

    // code: "authenticationExpired" | "premiumAccountRequired" | null (clears the error)
    override fun setBrowseError(code: String?, message: String?, actionLabel: String?, callback: Promise) = launchInScope {
        if (verifyServiceBoundOrReject(callback)) return@launchInScope
        val errorCode = when (code) {
            null -> null
            "authenticationExpired" -> PlaybackException.ERROR_CODE_AUTHENTICATION_EXPIRED
            "premiumAccountRequired" -> PlaybackException.ERROR_CODE_PREMIUM_ACCOUNT_REQUIRED
            else -> PlaybackException.ERROR_CODE_SETUP_REQUIRED
        }
        musicService.setBrowseError(errorCode, message, actionLabel)
        callback.resolve(null)
    }

    // this method doesn't seem to affect style after onGetRoot is called, and won't change if notifyChildrenChanged is emitted.
    override fun setBrowseTreeStyle(
        browsableStyle: Double,
        playableStyle: Double,
        callback: Promise
    ) = launchInScope {
        fun getStyle(check: Int): Int {
            return when (check) {
                1 -> MediaConstants.DESCRIPTION_EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM
                2 -> MediaConstants.DESCRIPTION_EXTRAS_VALUE_CONTENT_STYLE_CATEGORY_LIST_ITEM
                3 -> MediaConstants.DESCRIPTION_EXTRAS_VALUE_CONTENT_STYLE_CATEGORY_GRID_ITEM
                else -> MediaConstants.DESCRIPTION_EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM
            }
        }
        if (verifyServiceBoundOrReject(callback)) return@launchInScope
        musicService.mediaTreeStyle = listOf(
            getStyle(browsableStyle.toInt()),
            getStyle(playableStyle.toInt())
        )
        callback.resolve(null)
    }

    override fun setSearchResults(mediaItems: ReadableArray, callback: Promise) = launchInScope {
        if (verifyServiceBoundOrReject(callback)) return@launchInScope
        musicService.setSearchResults(readableArrayToMediaItems(mediaItems.toArrayList() as ArrayList<HashMap<String, String>>).toTypedArray())
        callback.resolve(null)
    }

    override fun setPlaybackState(mediaID: String, callback: Promise) = launchInScope {
        // TODO: not implemented!
        if (verifyServiceBoundOrReject(callback)) return@launchInScope
        callback.resolve(null)
    }

    override fun acquireWakeLock(callback: Promise) = launchInScope {
        if (verifyServiceBoundOrReject(callback)) return@launchInScope
        musicService.acquireWakeLock()
        callback.resolve(null)
    }

    override fun abandonWakeLock(callback: Promise) = launchInScope {
        if (verifyServiceBoundOrReject(callback)) return@launchInScope
        musicService.abandonWakeLock()
        callback.resolve(null)
    }

    // Optional exact-source staging: the next track prepared silently on the inactive
    // player, and adopted by the skip that loads it (AudioPlayer.stageUpcoming).
    // Everything that fails answers "not staged" / "not promoted": the skip then
    // loads the track as before.
    override fun prepareUpcomingTrack(track: ReadableMap, expectedOutgoingMediaId: String,
        expectedOutgoingUrl: String, callback: Promise) = launchInScope {
        if (verifyServiceBoundOrReject(callback)) return@launchInScope
        try {
            val bundle = Arguments.toBundle(track)
            if (bundle !is Bundle) {
                callback.resolve(0.0)
                return@launchInScope
            }
            callback.resolve(musicService.prepareUpcomingTrack(
                bundleToTrack(bundle), expectedOutgoingMediaId, expectedOutgoingUrl).toDouble())
        } catch (e: Exception) {
            Timber.tag("APMStage").w(e, "prepareUpcomingTrack failed")
            callback.resolve(0.0)
        }
    }

    override fun cancelUpcomingTrack(id: Double, callback: Promise) = launchInScope {
        if (verifyServiceBoundOrReject(callback)) return@launchInScope
        musicService.cancelUpcomingTrack(id.toInt())
        callback.resolve(null)
    }

    override fun promotePreparedTrack(id: Double, expectedIncomingMediaId: String,
        expectedIncomingUrl: String, callback: Promise) = launchInScope {
        if (verifyServiceBoundOrReject(callback)) return@launchInScope
        callback.resolve(musicService.promotePreparedTrack(id.toInt(), expectedIncomingMediaId, expectedIncomingUrl))
    }

    override fun startPreparedTrack(id: Double, expectedIncomingMediaId: String,
        expectedIncomingUrl: String, switchAt: Double, callback: Promise) = launchInScope {
        if (verifyServiceBoundOrReject(callback)) return@launchInScope
        callback.resolve(musicService.startPreparedTrack(
            id.toInt(), expectedIncomingMediaId, expectedIncomingUrl, switchTime(switchAt)).toDouble())
    }

    override fun dropSwitchTouch(callback: Promise) {
        SwitchIntents.shared.dropTouch()
        callback.resolve(null)
    }

    /** JS sends 0, or nothing, for a load that answers no skip it can place in time. */
    private fun switchTime(value: Double): Long? = value.takeIf { it > 0 }?.toLong()

    override fun crossFadePrepare(previous: Boolean, seektoDouble: Double?, callback: Promise) = launchInScope {
        if (verifyServiceBoundOrReject(callback)) return@launchInScope
        musicService.crossFadePrepare(previous, seektoDouble ?: 0.0)
        callback.resolve(null)
    }

    override fun getTrailingSilenceMs(callback: Promise) = launchInScope {
        if (verifyServiceBoundOrReject(callback)) return@launchInScope
        callback.resolve(musicService.getTrailingSilenceMs().toDouble())
    }

    override fun switchExoPlayer(
        fadeDuration: Double,
        fadeInterval: Double,
        fadeToVolume: Double,
        waitUntil: Double?,
        callback: Promise) = launchInScope {
        if (verifyServiceBoundOrReject(callback)) return@launchInScope
        try {
            musicService.switchExoPlayer(
                fadeDuration = fadeDuration.toLong(),
                fadeInterval = fadeInterval.toLong(),
                fadeToVolume = fadeToVolume.toFloat(),
                waitUntil = waitUntil?.toLong() ?: 0
            )
            callback.resolve(null)
        } catch (e: Exception) {
            rejectWithException(callback, e)
        }
    }

    // Music Haptics is an iOS 18 accessibility feature; Android has no equivalent
    // system-supplied haptic track, so the status is simply "not supported here".
    override fun getMusicHapticsStatus(callback: Promise) = launchInScope {
        val status = Arguments.createMap().apply {
            putBoolean("supported", false)
            putBoolean("active", false)
        }
        callback.resolve(status)
    }

    override fun isMusicHapticTrackAvailable(isrc: String, callback: Promise) = launchInScope {
        callback.resolve(false)
    }

    override fun setNowPlayingRecordingCode(isrc: String, callback: Promise) = launchInScope {
        callback.resolve(null)
    }

    override fun getLastConnectedPackage(callback: Promise) = launchInScope {
        if (verifyServiceBoundOrReject(callback)) return@launchInScope
        callback.resolve(musicService.lastConnectedPackage)
    }

    fun isPlaying(): Boolean {
        return musicService.state == AudioPlayerState.PLAYING
    }

    // Bridgeless interop layer tries to pass the `Job` from `scope.launch` to the JS side
    // which causes an exception. We can work around this using a wrapper.
    private fun launchInScope(block: suspend () -> Unit) {
        scope.launch {
            block()
        }
    }
}
