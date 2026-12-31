package com.lovegaoshi.kotlinaudio.player.components

import android.content.Context
import android.media.AudioManager
import androidx.core.content.ContextCompat
import androidx.media.AudioAttributesCompat
import androidx.media.AudioFocusRequestCompat
import androidx.media.AudioManagerCompat
import com.lovegaoshi.kotlinaudio.models.AudioPlayerState
import com.lovegaoshi.kotlinaudio.models.FocusChangeData
import com.lovegaoshi.kotlinaudio.models.PlayerOptions

/** The two system calls [FocusManager] makes, behind a seam so the policy runs on a plain JVM. */
interface AudioFocusGateway {
    /** Asks for AUDIOFOCUS_GAIN; returns an AudioManager.AUDIOFOCUS_REQUEST_* result. */
    fun request(willPauseWhenDucked: Boolean): Int

    /** Gives the focus last asked for back; returns an AudioManager.AUDIOFOCUS_REQUEST_* result. */
    fun abandon(): Int

    /**
     * Whether a call is up (ringing, in a phone call or a VoIP one; see [isCallMode]): the one time a
     * refused request means "do not play". Android 15 also refuses every request from an app that is neither on
     * screen nor running a foreground service, which is how a background Play starts (media3
     * promotes the service only once playback starts): that refusal must not stop it.
     */
    fun callActive(): Boolean
}

private class SystemAudioFocusGateway(
    private val context: Context,
    private val listener: AudioManager.OnAudioFocusChangeListener,
) : AudioFocusGateway {
    private var focus: AudioFocusRequestCompat? = null

    override fun request(willPauseWhenDucked: Boolean): Int {
        val manager = ContextCompat.getSystemService(context, AudioManager::class.java)
        val request = AudioFocusRequestCompat.Builder(AudioManagerCompat.AUDIOFOCUS_GAIN)
            .setOnAudioFocusChangeListener(listener)
            .setAudioAttributes(
                AudioAttributesCompat.Builder()
                    .setUsage(AudioAttributesCompat.USAGE_MEDIA)
                    .setContentType(AudioAttributesCompat.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setWillPauseWhenDucked(willPauseWhenDucked)
            .build()
        focus = request
        return if (manager != null) {
            AudioManagerCompat.requestAudioFocus(manager, request)
        } else {
            AudioManager.AUDIOFOCUS_REQUEST_FAILED
        }
    }

    override fun abandon(): Int {
        val manager = ContextCompat.getSystemService(context, AudioManager::class.java)
        val request = focus
        return if (manager != null && request != null) {
            AudioManagerCompat.abandonAudioFocusRequest(manager, request)
        } else {
            AudioManager.AUDIOFOCUS_REQUEST_FAILED
        }
    }

    override fun callActive(): Boolean {
        val manager = ContextCompat.getSystemService(context, AudioManager::class.java) ?: return false
        return isCallMode(manager.mode)
    }
}

/**
 * Whether AudioManager's [mode] means a call is up: ringing, a phone call, a VoIP call, or the
 * call-screening/redirect modes of newer releases.
 *
 * Not any mode other than NORMAL. The assistant sets its own mode while it listens and answers
 * (7, AudioManager.MODE_ASSISTANT_CONVERSATION, hidden from the SDK): Gemini in Android Auto holds
 * it from the tap on the microphone to the end of its reply. Read as a call, a Play asked for by
 * the assistant itself ("play X on Lyra", MediaSession playFromSearch) was refused while the focus
 * was lent out to it; the player reported PAUSED, Gemini gave up after 10 s with "Something went
 * wrong", and the song started only when Gemini let the focus go (124ckhdh402). A mode added in a
 * later release is not a call either until it is listed here.
 */
fun isCallMode(mode: Int): Boolean = when (mode) {
    AudioManager.MODE_RINGTONE,
    AudioManager.MODE_IN_CALL,
    AudioManager.MODE_IN_COMMUNICATION,
    MODE_CALL_SCREENING,
    MODE_CALL_REDIRECT,
    MODE_COMMUNICATION_REDIRECT -> true
    else -> false
}

// AudioManager's values (API 30 and 33), spelled out so the check compiles and runs the same on
// every SDK level.
private const val MODE_CALL_SCREENING = 4
private const val MODE_CALL_REDIRECT = 5
private const val MODE_COMMUNICATION_REDIRECT = 6

/**
 * What the player does about an audio-focus change: whether it pauses, and what JS hears.
 */
data class FocusReaction(val pause: Boolean, val report: FocusChangeData)

class FocusManager(
    private val gateway: AudioFocusGateway,
    options: PlayerOptions,
) {
    constructor(
        context: Context,
        listener: AudioManager.OnAudioFocusChangeListener,
        options: PlayerOptions,
    ) : this(SystemAudioFocusGateway(context, listener), options)

    /**
     * Whether the focus is ours right now: granted and not lent to anybody. False after any loss
     * that pauses (permanent or transient) and before the first grant. Out of the stack, a start
     * asks again ([requestAudioFocus]); lent out, it does not ([mayStart]).
     */
    var hasAudioFocus = false
        private set

    /**
     * A transient loss (a call, a voice note, an assistant) lent the focus out: the system keeps us
     * in its stack and will hand it back with AUDIOFOCUS_GAIN. A permanent loss drops us from the
     * stack instead, and nothing comes back.
     *
     * Kept apart from [hasAudioFocus] because the two mean different things to the player: being
     * in the stack is not leave to play. Before, a transient loss left "has the focus" true, and a
     * play during a call came out over the call (see [mayStart]).
     */
    var lentOut = false
        private set

    var alwaysPauseOnInterruption = options.alwaysPauseOnInterruption

    /**
     * The focus contract an app opts into once its JS side handles what comes with it
     * (RemoteDuck `denied` and `playWhenReady`; updateOptions `android.strictAudioFocus`):
     * - a start during a call does not happen (the system refuses the focus then), and JS hears
     *   `denied`; it used to play over the call;
     * - a transient loss pauses a track meant to play, also while it is still buffering.
     * - a volume change alone stays in the player. JS treats RemoteDuck as a pause or resume.
     * Off, the player keeps the old contract: an app whose JS reads `paused` off its own state
     * would see a buffering track paused under it and never resume it.
     */
    var strict = false

    /**
     * Whether the output is ducked for an AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK. A duck can only
     * last while the focus is ours: whatever ends it (GAIN, a permanent loss, giving the focus back
     * on stop, a request granted after a transient loss) restores the volume. A transient loss on
     * top of a duck leaves it on until one of those.
     */
    var ducked = false
        private set(value) {
            if (field == value) return
            field = value
            onDuckChanged?.invoke(value)
        }

    /** Called with the new value whenever [ducked] changes; the player scales its volume. */
    var onDuckChanged: ((Boolean) -> Unit)? = null

    /**
     * Asks for the focus unless it is already ours. Returns whether it is ours afterwards: false
     * means the system refused (during a call it refuses every media request), and the player
     * must not start. A refusal changes nothing else: if a transient loss had lent the focus out,
     * we are still in the stack and the GAIN that ends it still comes.
     */
    fun requestAudioFocus(): Boolean {
        // Lent out is never asked about: see mayStart.
        if (hasAudioFocus || lentOut) return true
        val granted = gateway.request(alwaysPauseOnInterruption) ==
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        if (granted) {
            hasAudioFocus = true
            lentOut = false
            // On top of the stack again: whoever made us duck is no longer above us.
            ducked = false
        }
        return granted
    }

    /**
     * Whether the player may start now, asking for the focus if it is not ours.
     *
     * Only a call stops a start, and only under the [strict] contract. Any other refusal (Android
     * 15's, of a Play from the background before the service is promoted) lets it start, and
     * PLAYING asks again.
     *
     * While a transient loss has the focus lent out nothing is asked: a request there would be
     * granted to any start, also the automatic ones (a track that finishes loading, a pending
     * crossfade, an error retry), and take the focus from the voice note or the assistant that has
     * it. Such a start goes ahead as it always did; during a call it is refused, and the GAIN at
     * the end of the call is what brings the music back.
     */
    fun mayStart(): Boolean {
        if (hasAudioFocus) return true
        val callUp = strict && gateway.callActive()
        if (lentOut) return !callUp
        if (requestAudioFocus()) return true
        return !callUp
    }

    fun abandonAudioFocusIfHeld() {
        // Lent out is still in the stack: leaving it there would bring a GAIN to a stopped player.
        if (!hasAudioFocus && !lentOut) return
        // Count the focus as given back whatever the result: kept true, a failed abandon made
        // every later request return early, and the player could then play without the focus.
        // Asking again with the same listener replaces any entry the system still holds.
        gateway.abandon()
        hasAudioFocus = false
        lentOut = false
        // Out of the focus stack, no GAIN will come to end a duck.
        ducked = false
    }

    /**
     * Keeps the focus in step with the player. Returns false when the player must not play: it
     * wants to (READY with playWhenReady, or PLAYING) and [mayStart] said no. The player then
     * pauses and reports [refusal].
     *
     * The focus used to be asked for only on the way into READY. A resume from pause never goes
     * through READY (ExoPlayer stays in STATE_READY while paused), so after a permanent loss —
     * another music app, a video, an ad — Play brought the sound back without the focus: the app
     * then played over everything else and never paused for anyone again, until the player was
     * recreated. Entering PLAYING without the focus now asks for it.
     *
     * Under the strict contract READY asks only when the player is about to play: a track
     * prepared paused (restored at launch, loaded behind a pause) used to take the focus from
     * whatever else was playing. The old contract still asks there, as 4.1.95 did.
     *
     * When ExoPlayer handles the focus itself ([exoPlayerHandlesFocus], autoHandleInterruptions
     * on), its own client asks on every play and refuses to start without it; a second request
     * from this app on top of it would take the focus from ExoPlayer's client, which pauses on
     * that loss. So in that mode this manager only keeps the listener registered (READY, as
     * before), never asks on PLAYING and never refuses.
     */
    fun onPlayerStateChanged(
        state: AudioPlayerState,
        exoPlayerHandlesFocus: Boolean,
        playWhenReady: Boolean,
    ): Boolean {
        when (state) {
            AudioPlayerState.IDLE,
            AudioPlayerState.STOPPED -> abandonAudioFocusIfHeld()
            // A stream that fails while a call has the focus lent out keeps our place in the stack
            // under the strict contract: JS retries the track, and the GAIN at the end of the call
            // is what brings it back. Given back, nothing would come back (a request then is
            // refused during a call, or refused outright from the background on Android 15), and
            // the music would stay off after the call.
            AudioPlayerState.ERROR -> if (!(strict && lentOut)) abandonAudioFocusIfHeld()
            AudioPlayerState.READY -> when {
                exoPlayerHandlesFocus -> if (!lentOut) requestAudioFocus()
                playWhenReady -> return mayStart()
                // Prepared paused. The old contract asks here as 4.1.95 did, and apps rely on
                // it: a warm handover from a WebView prepares this player paused and reads the
                // page stopping after READY as this player having taken the focus. Under the
                // strict contract a track prepared paused (restored at launch, a handover being
                // prepared) does not take the focus from anybody; `audioFocus` in
                // getPlaybackState says whether it holds it.
                !strict -> requestAudioFocus()
            }
            AudioPlayerState.PLAYING -> if (!exoPlayerHandlesFocus) return mayStart()
            else -> {}
        }
        return true
    }

    /**
     * What JS hears when a start is refused: paused, and whether the refusal is final. It is not
     * when a transient loss had lent the focus out — the GAIN that ends it still comes, and the
     * music that loss interrupted may still resume then. Otherwise we are out of the stack and
     * nothing will come back.
     */
    fun refusal(): FocusChangeData = FocusChangeData(
        isPaused = true,
        isFocusLostPermanently = !lentOut,
        playWhenReady = true,
        denied = true,
    )

    /**
     * The policy for a change of focus delivered by the system. [playWhenReady] is the player's
     * intent at that moment: a track still BUFFERING is not playing yet but is meant to, and a
     * pause decided on [isPlaying] let it start over the call the moment its data arrived. The old
     * contract (not [strict]) still decides on [isPlaying].
     */
    fun onAudioFocusChange(focusChange: Int, playWhenReady: Boolean, isPlaying: Boolean): FocusReaction? =
        when (focusChange) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                // Dropped from the stack. No GAIN follows, so this also ends a duck.
                hasAudioFocus = false
                lentOut = false
                ducked = false
                FocusReaction(pause = true, report = FocusChangeData(true, true, playWhenReady))
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> lendOut(playWhenReady, isPlaying)
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK ->
                when {
                    alwaysPauseOnInterruption -> lendOut(playWhenReady, isPlaying)
                    strict && !hasAudioFocus -> null
                    else -> {
                        // This setter attenuates the output immediately. A paused RemoteDuck
                        // would ask the JS transport to stop music that can keep playing.
                        ducked = true
                        if (strict) null
                        else FocusReaction(pause = false, report = FocusChangeData(true, false, playWhenReady))
                    }
                }
            AudioManager.AUDIOFOCUS_GAIN -> {
                // A call on top of a duck lends the focus out. Its return must still
                // reach JS, which knows whether the listener wants to resume.
                val volumeOnly = strict && ducked && hasAudioFocus && !lentOut
                hasAudioFocus = true
                lentOut = false
                // Ends any duck, also one a transient loss interrupted (a navigation prompt, then
                // a call): that loss used to forget the duck and leave the volume at 0.2.
                ducked = false
                // The player does not start by itself: whether to resume is JS's call (the user
                // may have paused meanwhile, the headphones may be gone).
                if (volumeOnly) null
                else FocusReaction(pause = false, report = FocusChangeData(false, false, playWhenReady))
            }
            else -> null
        }

    /** Where this player stands with the focus: "held", "lent" (a transient loss), or "none". */
    val state: String
        get() = when {
            hasAudioFocus -> "held"
            lentOut -> "lent"
            else -> "none"
        }

    private fun lendOut(playWhenReady: Boolean, isPlaying: Boolean): FocusReaction {
        hasAudioFocus = false
        lentOut = true
        val pause = if (strict) playWhenReady else isPlaying
        return FocusReaction(pause = pause, report = FocusChangeData(true, false, playWhenReady))
    }
}
