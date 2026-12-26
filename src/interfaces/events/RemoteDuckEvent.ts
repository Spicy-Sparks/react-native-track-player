export interface RemoteDuckEvent {
  /** iOS audio-session event. An end without resume also has paused=true. */
  interruptionPhase?: 'began' | 'ended';
  /** Raw iOS interruption reason, when supplied. Zero is the default reason. */
  interruptionReason?: number;
  /**
   * On Android when true the player should pause playback, when false the
   * player may resume playback. On iOS when true the playback was paused and
   * when false the player may resume playback.
   **/
  paused: boolean;
  /**
   * Whether the interruption is permanent. On Android the player should stop
   * playback.
   **/
  permanent: boolean;
  /**
   * Whether this interruption is the audio route disappearing — CarPlay,
   * Bluetooth or headphones disconnecting — as opposed to another app or Siri
   * taking the audio.
   *
   * iOS only, and always alongside `permanent: true`: iOS posts no interruption
   * for a route change, so the player raises one itself (Apple's guidance is to
   * pause when the output goes away). Both arrive as permanent interruptions and
   * they call for opposite things afterwards — playback the route interrupted may
   * be resumed when the device comes back, playback another app took over may
   * not. Android reports the same thing as `pausedBecauseBecameNoisy` on
   * PlaybackPlayWhenReadyChanged.
   **/
  routeLost?: boolean;
  /**
   * Whether the player was set to play when this happened, read
   * before it paused for it. A track still buffering is not playing yet but is
   * meant to — the app cannot tell the two apart from its own state, and needs
   * this to decide whether to resume when the focus comes back (`paused: false`).
   * Available on Android and on iOS from 4.1.99; absent from older iOS builds.
   **/
  playWhenReady?: boolean;
  /**
   * Android only: not a change of focus but a refused request. The player was
   * asked to start and the system said no — it refuses media while a call is
   * up — so it did not start. Arrives with `paused: true`; `permanent` is false
   * when an earlier transient loss still owes the focus back (its `paused: false`
   * will come when the call ends), true when nothing will.
   **/
  denied?: boolean;
}
