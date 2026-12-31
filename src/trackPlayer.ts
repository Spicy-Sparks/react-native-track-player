import {
  AppRegistry,
  NativeEventEmitter,
  Platform,
  Animated,
} from 'react-native';

import { Event, RepeatMode, State, AndroidAutoContentStyle } from './constants';
import TrackPlayer from '../specs/NativeTrackPlayer';
import type {
  AddTrack,
  EventPayloadByEvent,
  NowPlayingMetadata,
  PlaybackState,
  PlayerOptions,
  Progress,
  ServiceHandler,
  Track,
  TrackMetadataBase,
  UpdateOptions,
  AndroidAutoBrowseTree,
  MediaItem,
  MusicHapticsStatus,
} from './interfaces';
import resolveAssetSource from './resolveAssetSource';

const isAndroid = Platform.OS === 'android';

const emitter = new NativeEventEmitter(TrackPlayer);

const animatedVolume = new Animated.Value(1);

animatedVolume.addListener((state) => TrackPlayer.setVolume(state.value));

// MARK: - Helpers

function resolveImportedAssetOrPath(pathOrAsset: string | number | undefined) {
  return pathOrAsset === undefined
    ? undefined
    : typeof pathOrAsset === 'string'
      ? pathOrAsset
      : resolveImportedAsset(pathOrAsset);
}

function resolveImportedAsset(id?: number) {
  return id
    ? ((resolveAssetSource(id) as { uri: string } | null) ?? undefined)
    : undefined;
}

// MARK: - General API

/**
 * Initializes the player with the specified options.
 *
 * Note that on Android this method must only be called while the app is in the
 * foreground, otherwise it will throw an error with code
 * `'android_cannot_setup_player_in_background'`. In this case you can wait for
 * the app to be in the foreground and try again.
 *
 * @param options The options to initialize the player with.
 * @see https://rntp.dev/docs/api/functions/lifecycle
 */
export async function setupPlayer(
  options: PlayerOptions = {},
  background = false,
): Promise<void> {
  return TrackPlayer.setupPlayer(options, background);
}

/**
 * Register the playback service. The service will run as long as the player runs.
 */
export function registerPlaybackService(factory: () => ServiceHandler) {
  if (isAndroid) {
    // Registers the headless task
    AppRegistry.registerHeadlessTask('TrackPlayer', factory);
  } else if (Platform.OS === 'web') {
    factory()();
  } else {
    // Initializes and runs the service in the next tick
    setImmediate(factory());
  }
}

export function addEventListener<T extends keyof EventPayloadByEvent>(
  event: T,
  listener: EventPayloadByEvent[T] extends never
    ? () => void
    : (event: EventPayloadByEvent[T]) => void,
) {
  return emitter.addListener(event, listener);
}

// MARK: - Queue API

/**
 * Adds one or more tracks to the queue.
 *
 * @param tracks The tracks to add to the queue.
 * @param insertBeforeIndex (Optional) The index to insert the tracks before.
 * By default the tracks will be added to the end of the queue.
 */
export async function add(
  tracks: AddTrack[],
  insertBeforeIndex?: number,
): Promise<number | void>;
/**
 * Adds a track to the queue.
 *
 * @param track The track to add to the queue.
 * @param insertBeforeIndex (Optional) The index to insert the track before.
 * By default the track will be added to the end of the queue.
 */
export async function add(
  track: AddTrack,
  insertBeforeIndex?: number,
): Promise<number | void>;
export async function add(
  tracks: AddTrack | AddTrack[],
  insertBeforeIndex = -1,
): Promise<number | void> {
  const resolvedTracks = (Array.isArray(tracks) ? tracks : [tracks]).map(
    (track) => ({
      ...track,
      url: resolveImportedAssetOrPath(track.url),
      artwork: resolveImportedAssetOrPath(track.artwork),
    }),
  );
  return resolvedTracks.length < 1
    ? undefined
    : TrackPlayer.add(resolvedTracks, insertBeforeIndex);
}

/**
 * Replaces the current track or loads the track as the first in the queue.
 *
 * @param track The track to load.
 */
export async function load(track: Track): Promise<number | void> {
  return TrackPlayer.load(track);
}

/**
 * Move a track within the queue.
 *
 * @param fromIndex The index of the track to be moved.
 * @param toIndex The index to move the track to. If the index is larger than
 * the size of the queue, then the track is moved to the end of the queue.
 */
export async function move(fromIndex: number, toIndex: number): Promise<void> {
  return TrackPlayer.move(fromIndex, toIndex);
}

/**
 * Removes multiple tracks from the queue by their indexes.
 *
 * If the current track is removed, the next track will activated. If the
 * current track was the last track in the queue, the first track will be
 * activated.
 *
 * @param indexes The indexes of the tracks to be removed.
 */
export async function remove(indexes: number[]): Promise<void>;
/**
 * Removes a track from the queue by its index.
 *
 * If the current track is removed, the next track will activated. If the
 * current track was the last track in the queue, the first track will be
 * activated.
 *
 * @param index The index of the track to be removed.
 */
export async function remove(index: number): Promise<void>;
export async function remove(indexOrIndexes: number | number[]): Promise<void> {
  return TrackPlayer.remove(
    Array.isArray(indexOrIndexes) ? indexOrIndexes : [indexOrIndexes],
  );
}

/**
 * Clears any upcoming tracks from the queue.
 */
export async function removeUpcomingTracks(): Promise<void> {
  return TrackPlayer.removeUpcomingTracks();
}

/**
 * Skips to a track in the queue.
 *
 * @param index The index of the track to skip to.
 * @param initialPosition (Optional) The initial position to seek to in seconds.
 */
export async function skip(index: number, initialPosition = -1): Promise<void> {
  return TrackPlayer.skip(index, initialPosition);
}

/**
 * Skips to the next track in the queue.
 *
 * @param initialPosition (Optional) The initial position to seek to in seconds.
 */
export async function skipToNext(initialPosition = -1): Promise<void> {
  return TrackPlayer.skipToNext(initialPosition);
}

/**
 * Skips to the previous track in the queue.
 *
 * @param initialPosition (Optional) The initial position to seek to in seconds.
 */
export async function skipToPrevious(initialPosition = -1): Promise<void> {
  return TrackPlayer.skipToPrevious(initialPosition);
}

// MARK: - Control Center / Notifications API

/**
 * Updates the configuration for the components.
 *
 * @param options The options to update.
 * @see https://rntp.dev/docs/api/functions/player#updateoptionsoptions
 */
export async function updateOptions({
  alwaysPauseOnInterruption,
  ...options
}: UpdateOptions = {}): Promise<void> {
  return TrackPlayer.updateOptions({
    ...options,
    android: {
      // Handle deprecated alwaysPauseOnInterruption option:
      alwaysPauseOnInterruption:
        options.android?.alwaysPauseOnInterruption ?? alwaysPauseOnInterruption,
      ...options.android,
    },
    icon: resolveImportedAsset(options.icon),
    playIcon: resolveImportedAsset(options.playIcon),
    pauseIcon: resolveImportedAsset(options.pauseIcon),
    stopIcon: resolveImportedAsset(options.stopIcon),
    previousIcon: resolveImportedAsset(options.previousIcon),
    nextIcon: resolveImportedAsset(options.nextIcon),
    // rewindIcon: resolveImportedAsset(options.rewindIcon),
    // forwardIcon: resolveImportedAsset(options.forwardIcon),
  });
}

/**
 * Updates the metadata of a track in the queue. If the current track is updated,
 * the notification and the Now Playing Center will be updated accordingly.
 *
 * @param trackIndex The index of the track whose metadata will be updated.
 * @param metadata The metadata to update.
 */
export async function updateMetadataForTrack(
  trackIndex: number,
  metadata: TrackMetadataBase,
): Promise<void> {
  return TrackPlayer.updateMetadataForTrack(trackIndex, {
    ...metadata,
    artwork: resolveImportedAssetOrPath(metadata.artwork),
  });
}

/**
 * Updates the metadata content of the notification (Android) and the Now Playing Center (iOS)
 * without affecting the data stored for the current track.
 */
export function updateNowPlayingMetadata(
  metadata: NowPlayingMetadata,
): Promise<void> {
  return TrackPlayer.updateNowPlayingMetadata({
    ...metadata,
    artwork: resolveImportedAssetOrPath(metadata.artwork),
  });
}

// MARK: - Player API

/**
 * Updates the playable status of a track in the queue.
 * When playable is false (notPlayable is true), the track won't load or play when current.
 * When playable is true (notPlayable is false), normal playback behavior resumes.
 *
 * @param trackIndex The index of the track to update.
 * @param playable Whether the track should be playable.
 */
export async function setTrackPlayable(
  trackIndex: number,
  playable: boolean,
): Promise<void> {
  return TrackPlayer.setTrackPlayable(trackIndex, playable);
}

/**
 * Resets the player stopping the current track and clearing the queue.
 */
export async function reset(): Promise<void> {
  return TrackPlayer.reset();
}

/**
 * Plays or resumes the current track.
 */
export async function play(): Promise<void> {
  return TrackPlayer.play();
}

/**
 * Pauses the current track.
 */
export async function pause(): Promise<void> {
  return TrackPlayer.pause();
}

/**
 * Stops the current track.
 */
export async function stop(): Promise<void> {
  return TrackPlayer.stop();
}

/**
 * Sets whether the player will play automatically when it is ready to do so.
 * This is the equivalent of calling `TrackPlayer.play()` when `playWhenReady = true`
 * or `TrackPlayer.pause()` when `playWhenReady = false`.
 */
export async function setPlayWhenReady(
  playWhenReady: boolean,
): Promise<boolean> {
  return TrackPlayer.setPlayWhenReady(playWhenReady);
}

/**
 * Gets whether the player will play automatically when it is ready to do so.
 */
export async function getPlayWhenReady(): Promise<boolean> {
  return TrackPlayer.getPlayWhenReady();
}

/**
 * Seeks to a specified time position in the current track.
 *
 * @param position The position to seek to in seconds.
 */
export async function seekTo(position: number): Promise<void> {
  return TrackPlayer.seekTo(position);
}

/**
 * Seeks by a relative time offset in the current track.
 *
 * @param offset The time offset to seek by in seconds.
 */
export async function seekBy(offset: number): Promise<void> {
  return TrackPlayer.seekBy(offset);
}

/**
 * Sets the volume of the player.
 *
 * @param volume The volume as a number between 0 and 1.
 */
export async function setVolume(level: number): Promise<void> {
  return TrackPlayer.setVolume(level);
}

/**
 * Sets the volume of the player with a simple linear scaling.
 * In Android this is achieved via a native thread call.
 * In other platforms this is achieved via RN's Animated.Value.
 *
 * @param volume The volume as a number between 0 and 1.
 * @param duration The duration of the animation in milliseconds. defualt is 0 ms, which just functions as TP.setVolume.
 * @param init The initial value of the volume. This may be useful eg to be 0 for a fade in event.
 * @param interval The interval of the animation in milliseconds. default is 20 ms.
 * @param msg (Android) The message to be emitted after volume is fully changed, via Event.PlaybackAnimatedVolumeChanged.
 * @param callback (other platforms) The callback to be called after volume is fully changed.
 */
export const setAnimatedVolume = async ({
  volume,
  duration = 0,
  init = -1,
  interval = 20,
  msg = '',
  callback = () => undefined,
}: {
  volume: number;
  duration?: number;
  init?: number;
  interval?: number;
  msg?: string;
  callback?: () => void | Promise<void>;
}) => {
  if (duration === 0) {
    TrackPlayer.setVolume(volume);
    return callback();
  }
  if (init !== -1) {
    TrackPlayer.setVolume(init);
  }
  if (isAndroid) {
    return TrackPlayer.setAnimatedVolume(volume, duration, interval, msg);
  } else {
    /*
    TODO: Animated.value change relies on React rendering so Android
    headlessJS will not work with it. however does iOS and windows work in the background?
    if not this code block is needed 
    if (AppState.currentState !== 'active') {
      // need to figure out a way to run Animated.timing in background. probably needs our own module
      duration = 0;
    }
    */
    volume = Math.min(volume, 1);
    if (duration === 0) {
      animatedVolume.setValue(volume);
      callback();
      return;
    }
    animatedVolume.stopAnimation();
    Animated.timing(animatedVolume, {
      toValue: volume,
      useNativeDriver: true,
      duration,
    }).start(() => callback());
  }
};

/**
 * performs fading out to pause playback.
 * @param duration duration of the fade progress in ms
 * @param interval interval of the fade progress in ms
 */
export const fadeOutPause = async (duration = 500, interval = 20) => {
  if (isAndroid) {
    TrackPlayer.fadeOutPause(duration, interval);
  } else {
    setAnimatedVolume({
      duration,
      interval,
      volume: 0,
      callback: () => pause(),
    });
  }
};

/**
 * performs fading into playing the next track.
 * @param duration duration of the fade progress in ms
 * @param interval interval of the fade progress in ms
 * @param toVolume volume to fade into
 */
export const fadeOutNext = async (
  duration = 500,
  interval = 20,
  toVolume = 1,
) => {
  if (isAndroid) {
    TrackPlayer.fadeOutNext(duration, interval, toVolume);
  } else {
    setAnimatedVolume({
      duration,
      interval,
      volume: 0,
      callback: async () => {
        await skipToNext();
        setAnimatedVolume({
          duration,
          interval,
          volume: toVolume,
        });
      },
    });
  }
};

/**
 * performs fading into playing the previous track.
 * @param duration duration of the fade progress in ms
 * @param interval interval of the fade progress in ms
 * @param toVolume volume to fade into
 */
export const fadeOutPrevious = async (
  duration = 500,
  interval = 20,
  toVolume = 1,
) => {
  if (isAndroid) {
    TrackPlayer.fadeOutPrevious(duration, interval, toVolume);
  } else {
    setAnimatedVolume({
      duration,
      interval,
      volume: 0,
      callback: async () => {
        await skipToPrevious();
        setAnimatedVolume({
          duration,
          interval,
          volume: toVolume,
        });
      },
    });
  }
};

/**
 * performs fading into skipping to a track.
 * @param index the index of the track to skip to
 * @param duration duration of the fade progress in ms
 * @param interval interval of the fade progress in ms
 * @param toVolume volume to fade into
 */
export const fadeOutJump = async (
  index: number,
  duration = 500,
  interval = 20,
  toVolume = 1,
) => {
  if (isAndroid) {
    TrackPlayer.fadeOutJump(index, duration, interval, toVolume);
  } else {
    setAnimatedVolume({
      duration,
      interval,
      volume: 0,
      callback: async () => {
        await skip(index);
        setAnimatedVolume({
          duration,
          interval,
          volume: toVolume,
        });
      },
    });
  }
};
/**
 * Sets the playback rate.
 *
 * @param rate The playback rate to change to, where 0.5 would be half speed,
 * 1 would be regular speed, 2 would be double speed etc.
 */
export async function setRate(rate: number): Promise<void> {
  return TrackPlayer.setRate(rate);
}
/**
 * Sets the playback pitch. android only
 *
 * @param pitch The pitch.
 */
export async function setPitch(pitch: number): Promise<void> {
  return isAndroid ? TrackPlayer.setPitch(pitch) : void 0;
}

/**
 * Sets the queue.
 *
 * @param tracks The tracks to set as the queue.
 * @see https://rntp.dev/docs/api/constants/repeat-mode
 */
export async function setQueue(tracks: Track[]): Promise<void> {
  return TrackPlayer.setQueue(tracks);
}

/**
 * Sets the queue repeat mode.
 *
 * @param repeatMode The repeat mode to set.
 * @see https://rntp.dev/docs/api/constants/repeat-mode
 */
export async function setRepeatMode(mode: RepeatMode): Promise<RepeatMode> {
  return TrackPlayer.setRepeatMode(mode);
}

// MARK: - Getters

/**
 * Gets the volume of the player as a number between 0 and 1.
 */
export async function getVolume(): Promise<number> {
  return TrackPlayer.getVolume();
}

/**
 * Gets the playback rate where 0.5 would be half speed, 1 would be
 * regular speed and 2 would be double speed etc.
 */
export async function getRate(): Promise<number> {
  return TrackPlayer.getRate();
}

/**
 * Gets the pitch of the track.
 */
export async function getPitch(): Promise<number> {
  return isAndroid ? TrackPlayer.getPitch() : 1;
}
/**
 * Gets a track object from the queue.
 *
 * @param index The index of the track.
 * @returns The track object or undefined if there isn't a track object at that
 * index.
 */
export async function getTrack(index: number): Promise<Track | undefined> {
  // @ts-expect-error codegen issues
  return TrackPlayer.getTrack(index);
}

/**
 * Gets the whole queue.
 */
export async function getQueue(): Promise<Track[]> {
  // @ts-expect-error codegen issues
  return TrackPlayer.getQueue();
}

/**
 * Gets the index of the active track in the queue or undefined if there is no
 * current track.
 */
export async function getActiveTrackIndex(): Promise<number | undefined> {
  return (await TrackPlayer.getActiveTrackIndex()) ?? undefined;
}

/**
 * Gets the active track or undefined if there is no current track.
 */
export async function getActiveTrack(): Promise<Track | undefined> {
  // @ts-expect-error codegen issues
  return (await TrackPlayer.getActiveTrack()) ?? undefined;
}

/**
 * Gets information on the progress of the currently active track, including its
 * current playback position in seconds, buffered position in seconds and
 * duration in seconds.
 */
export async function getProgress(): Promise<Progress> {
  // @ts-expect-error codegen issues
  return TrackPlayer.getProgress();
}

/**
 * Gets the playback state of the player.
 *
 * @see https://rntp.dev/docs/api/constants/state
 */
export async function getPlaybackState(): Promise<PlaybackState> {
  // @ts-expect-error codegen issues
  return TrackPlayer.getPlaybackState();
}

/**
 * Gets the queue repeat mode.
 *
 * @see https://rntp.dev/docs/api/constants/repeat-mode
 */
export async function getRepeatMode(): Promise<RepeatMode> {
  return TrackPlayer.getRepeatMode();
}

/**
 * Retries the current item when the playback state is `State.Error`.
 */
export async function retry() {
  return TrackPlayer.retry();
}

/**
 * Sets the content hierarchy of Android Auto (Android only). The hierarchy structure is a dict with
 * the mediaId as keys, and a list of MediaItem as values. To use, you must at least specify the root directory, where
 * the key is "/". If the root directory contains BROWSABLE MediaItems, they will be shown as tabs. Do note Google requires
 * AA to have a max of 4 tabs. You may then set the mediaId keys of the browsable MediaItems to be a list of other MediaItems.
 *
 * @param browseTree the content hierarchy dict.
 * @returns a serialized copy of the browseTree set by native. For debug purposes.
 */
export async function setBrowseTree(
  browseTree: AndroidAutoBrowseTree,
): Promise<string> {
  if (!isAndroid) return new Promise(() => '');
  return TrackPlayer.setBrowseTree(browseTree);
}

/**
 * this method enables android auto playback progress tracking; see
 * https://developer.android.com/training/cars/media#browse-progress-bar
 * android only.
 * @param mediaID the mediaID.
 * @returns
 */
export async function setPlaybackState(mediaID: string): Promise<void> {
  if (!isAndroid) return;
  TrackPlayer.setPlaybackState(mediaID);
}

/**
 * Sets the content style of Android Auto (Android only).
 * there are list style and grid style. see https://developer.android.com/training/cars/media#apply_content_style .
 * the styles are applicable to browsable nodes and playable nodes. setting the args to true will yield the list style.
 * false = the grid style.
 */
export function setBrowseTreeStyle(
  browsableStyle: AndroidAutoContentStyle,
  playableStyle: AndroidAutoContentStyle,
): null {
  if (!isAndroid) return null;
  TrackPlayer.setBrowseTreeStyle(browsableStyle, playableStyle);
  return null;
}

/**
 * Sets the search results of Android Auto (Android only). The hierarchy structure is a dict with
 * the mediaId as keys, and a list of MediaItem as values.
 *
 * @param searchResults the search results.
 * @returns a serialized copy of the searchResults set by native. For debug purposes.
 */
export async function setSearchResults(
  searchResults: MediaItem[],
): Promise<void> {
  if (!isAndroid) return new Promise(() => '');
  return TrackPlayer.setSearchResults(searchResults);
}

/**
 * Shows a platform error in Android Auto in place of the browse tree (Android
 * only), e.g. for a signed-out or non-premium user, with an optional action
 * that opens the app on the phone. Pass `null` as code to clear it.
 */
export async function setBrowseError(
  code: 'authenticationExpired' | 'premiumAccountRequired' | null,
  message?: string,
  actionLabel?: string,
): Promise<void> {
  if (!isAndroid) return;
  return TrackPlayer.setBrowseError(code, message ?? null, actionLabel ?? null);
}

/**
 * acquires the wake lock of MusicService (android only.)
 */
export async function acquireWakeLock() {
  if (!isAndroid) return;
  TrackPlayer.acquireWakeLock();
}

/**
 * acquires the wake lock of MusicService (android only.)
 */
export async function abandonWakeLock() {
  if (!isAndroid) return;
  TrackPlayer.abandonWakeLock();
}

/**
 * prepare to crossfade (android only.) the crossfade alternate
 * player will be automatically primed to the current player's index,
 * then by previous = true or not, skip to previous or next. player
 * will be prepared. its advised to call this well before actually performing
 * crossfade so the resource can be prepared.
 */
/** Stage one exact source silently, without adding it to the native queue. */
export async function prepareUpcomingTrack(
  track: Track,
  expectedOutgoingMediaId: string,
  expectedOutgoingUrl: string,
): Promise<number> {
  if ((Platform.OS !== 'ios' && Platform.OS !== 'android') || typeof TrackPlayer.prepareUpcomingTrack !== 'function') return 0;
  return TrackPlayer.prepareUpcomingTrack(
    { ...track, url: resolveImportedAssetOrPath(track.url), artwork: resolveImportedAssetOrPath(track.artwork) },
    expectedOutgoingMediaId,
    expectedOutgoingUrl,
  );
}

export async function cancelUpcomingTrack(id: number): Promise<void> {
  if ((Platform.OS !== 'ios' && Platform.OS !== 'android') || typeof TrackPlayer.cancelUpcomingTrack !== 'function') return;
  return TrackPlayer.cancelUpcomingTrack(id);
}

/** Adopt only a ready, buffered exact source. Success remains paused. */
export async function promotePreparedTrack(
  id: number,
  expectedIncomingMediaId: string,
  expectedIncomingUrl: string,
): Promise<boolean> {
  if ((Platform.OS !== 'ios' && Platform.OS !== 'android') || typeof TrackPlayer.promotePreparedTrack !== 'function') return false;
  return TrackPlayer.promotePreparedTrack(id, expectedIncomingMediaId, expectedIncomingUrl);
}

/**
 * promotePreparedTrack that also starts the track, in the same native call (Android only).
 *
 * `switchAt` is when the listener skipped, on SystemClock.uptimeMillis(): what `remote-next` and
 * `remote-previous` carry, or the time of the touch under a `SwitchTouchView`. If the listener has
 * skipped again since, the track stays silent until the next one replaces it.
 *
 * - `declined`: nothing changed, load the track as usual.
 * - `promoted`: it is the current track, paused: start it with `play()`.
 * - `started`: no `play()` is due.
 */
export async function startPreparedTrack(
  id: number,
  expectedIncomingMediaId: string,
  expectedIncomingUrl: string,
  switchAt?: number,
): Promise<'declined' | 'promoted' | 'started'> {
  if (!canStartPreparedTrack()) {
    return (await promotePreparedTrack(id, expectedIncomingMediaId, expectedIncomingUrl)) ? 'promoted' : 'declined';
  }
  const answer = await TrackPlayer.startPreparedTrack(id, expectedIncomingMediaId, expectedIncomingUrl, switchAt ?? 0);
  return answer === 2 ? 'started' : answer === 1 ? 'promoted' : 'declined';
}

/** False on iOS, and on an Android app built before startPreparedTrack. */
export function canStartPreparedTrack(): boolean {
  return Platform.OS === 'android' && typeof TrackPlayer.startPreparedTrack === 'function';
}

/**
 * The finger that landed on a SwitchTouchView did not press its button: it slid off, or began a
 * drag. The player stops waiting for a skip. Nothing to do on iOS and on older Android apps.
 */
export async function dropSwitchTouch(): Promise<void> {
  if (Platform.OS === 'android' && typeof TrackPlayer.dropSwitchTouch === 'function') {
    await TrackPlayer.dropSwitchTouch();
  }
}

export async function crossFadePrepare(previous = false, seekTo = 0) {
  TrackPlayer.crossFadePrepare(previous, seekTo);
}

/**
 * perform crossfade (android only).
 *
 * fadeDuration and fadeInterval are both in ms.
 *
 * fadeToVolume is a float from 0-1.
 *
 * waitUntil is in ms.
 */
export async function crossFade(
  fadeDuration = 2000,
  fadeInterval = 20,
  fadeToVolume = 1,
  waitUntil = 0,
) {
  TrackPlayer.switchExoPlayer(
    fadeDuration,
    fadeInterval,
    fadeToVolume,
    waitUntil,
  );
}

/**
 * How long the playing track's audio has been continuously silent, in ms.
 * Returns -1 when unknown (nothing measured yet, or no audio tap on this
 * item). Used to start a crossfade where the music ends instead of a fixed
 * time before the end of the file.
 */
export async function getTrailingSilenceMs(): Promise<number> {
  const ms = await TrackPlayer.getTrailingSilenceMs();
  return typeof ms === 'number' ? ms : -1;
}

/**
 * get the last connected package. non android will return undefined.
 *
 * android without a connected package (either system.UI, android auto, or media controller) yet
 * will return ''; else will be one of the three.
 *
 * I intend to use this to determine if app crashed from android auto.
 */
export async function getLastConnectedPackage(): Promise<string | undefined> {
  if (!isAndroid) return;
  return TrackPlayer.getLastConnectedPackage();
}

/**
 * android only. set loudnessEnhance via audiofx's loudnessEnhancer. gain is in mB (1dB=100mB)
 */
export async function setLoudnessEnhance(gain = 0) {
  if (!isAndroid) return;
  TrackPlayer.setLoudnessEnhance(gain);
}

/**
 * android only. set equalizer preset.
 */
export async function setEqualizerPreset(preset = 0) {
  if (!isAndroid) return;
  TrackPlayer.setEqualizerPreset(preset);
}

/**
 * android only. get the current equalizer preset index (int).
 */
export async function getCurrentEqualizerPreset(): Promise<number> {
  if (!isAndroid) return -1;
  return TrackPlayer.getCurrentEqualizerPreset();
}

/**
 * android only. get the current eq preset names.
 */
export async function getEqualizerPresets(): Promise<string[]> {
  if (!isAndroid) return [];
  return TrackPlayer.getEqualizerPresets();
}

// MARK: - Cross-Platform Equalizer API (Band Control)

/**
 * Enable or disable the parametric equalizer.
 * - iOS: 10-band biquad peaking filters
 * - Android: System equalizer (band count varies by device, typically 5)
 */
export async function setEqualizerEnabled(enabled: boolean): Promise<void> {
  return TrackPlayer.setEqualizerEnabled(enabled);
}

/**
 * Check if the equalizer is enabled.
 */
export async function getEqualizerEnabled(): Promise<boolean> {
  return TrackPlayer.getEqualizerEnabled();
}

/**
 * Set the gain for a specific equalizer band.
 * @param band Band index (0 to bandCount-1)
 * @param gain Gain in dB (range varies by platform, typically -12 to +12)
 */
export async function setEqualizerBand(
  band: number,
  gain: number,
): Promise<void> {
  return TrackPlayer.setEqualizerBand(band, gain);
}

/**
 * Set all equalizer band gains at once.
 * @param gains Array of gain values in dB
 * Note: iOS has 10 bands, Android typically has 5 (device dependent)
 */
export async function setEqualizerBands(gains: number[]): Promise<void> {
  return TrackPlayer.setEqualizerBands(gains);
}

/**
 * Get all current equalizer band gains.
 * @returns Array of gain values in dB
 */
export async function getEqualizerBands(): Promise<number[]> {
  return TrackPlayer.getEqualizerBands();
}

/**
 * Get the center frequencies for each equalizer band.
 * @returns Array of frequency values in Hz
 * - iOS: [32, 64, 125, 250, 500, 1000, 2000, 4000, 8000, 16000]
 * - Android: varies by device (typically 5 bands)
 */
export async function getEqualizerFrequencies(): Promise<number[]> {
  return TrackPlayer.getEqualizerFrequencies();
}

/**
 * Apply a preset to the equalizer.
 * @param presetIndex Index of the preset (use getEqualizerPresetNames to get available presets)
 */
export async function applyEqualizerPreset(presetIndex: number): Promise<void> {
  return TrackPlayer.applyEqualizerPreset(presetIndex);
}

/**
 * Get available equalizer preset names.
 * @returns Array of preset names ["Flat", "Rock", "Pop", "Jazz", ...]
 */
export async function getEqualizerPresetNames(): Promise<string[]> {
  return TrackPlayer.getEqualizerPresetNames();
}

/**
 * Reset all equalizer bands to 0 (flat response).
 */
export async function resetEqualizer(): Promise<void> {
  return TrackPlayer.resetEqualizer();
}

// MARK: - Audio Effects

/**
 * Enable or disable the bass boost effect.
 * iOS: Low-shelf filter at 100Hz with +8dB gain
 */
export async function setBassBoostEnabled(enabled: boolean): Promise<void> {
  return TrackPlayer.setBassBoostEnabled(enabled);
}

/**
 * Enable or disable the loudness enhancer.
 * iOS: Low-shelf boost at 200Hz + High-shelf boost at 3kHz
 */
export async function setLoudnessEnabled(enabled: boolean): Promise<void> {
  return TrackPlayer.setLoudnessEnabled(enabled);
}

/**
 * Enable or disable the virtualizer (stereo widening) effect.
 * iOS: Mid-side processing to widen the stereo image
 */
export async function setVirtualizerEnabled(enabled: boolean): Promise<void> {
  return TrackPlayer.setVirtualizerEnabled(enabled);
}

/**
 * Set the bass boost intensity level.
 * @param level 0.0 (minimum) to 1.0 (maximum)
 */
export async function setBassBoostLevel(level: number): Promise<void> {
  return TrackPlayer.setBassBoostLevel(level);
}

/**
 * Set the loudness enhancer intensity level.
 * @param level 0.0 (minimum) to 1.0 (maximum)
 */
export async function setLoudnessLevel(level: number): Promise<void> {
  return TrackPlayer.setLoudnessLevel(level);
}

/**
 * Set the virtualizer (stereo widening) intensity level.
 * @param level 0.0 (minimum) to 1.0 (maximum)
 */
export async function setVirtualizerLevel(level: number): Promise<void> {
  return TrackPlayer.setVirtualizerLevel(level);
}

// MARK: - Music Haptics

/**
 * Read the state of iOS 18's Music Haptics accessibility feature. Everywhere
 * else this resolves to `{ supported: false, active: false }`.
 *
 * When it is active, give every track you play an `isrc`: that is what lets the
 * system find and play the haptic track that belongs to the recording.
 * Subscribe to `Event.MusicHapticsActiveChanged` to follow the setting.
 */
export async function getMusicHapticsStatus(): Promise<MusicHapticsStatus> {
  const status = (await TrackPlayer.getMusicHapticsStatus()) as
    | Partial<MusicHapticsStatus>
    | undefined;
  return {
    supported: status?.supported ?? false,
    active: status?.active ?? false,
  };
}

/**
 * Publish (or clear) the recording code of the track playing right now, without
 * touching any other Now Playing field.
 *
 * Use it when the code is only known after playback has already started — for a
 * catalog where the ISRC needs a lookup of its own — so Music Haptics can pick
 * the song up mid-play. Pass `undefined` to clear it.
 *
 * @param isrc International Standard Recording Code of the recording.
 */
export async function setNowPlayingRecordingCode(
  isrc?: string
): Promise<void> {
  // The empty string is how "no code" crosses the bridge: the argument is typed
  // non-optional there, and an absent one would arrive as something the native
  // side cannot tell apart from a mistake.
  return TrackPlayer.setNowPlayingRecordingCode(isrc ?? '');
}

/**
 * Whether the system has a haptic track for the given recording. Only some of
 * the catalog has one, so this answers whether a given song will actually
 * buzz — useful for showing the Music Haptics indicator on a now-playing
 * screen. Always false off iOS 18+.
 *
 * @param isrc International Standard Recording Code of the recording.
 */
export async function isMusicHapticTrackAvailable(
  isrc: string
): Promise<boolean> {
  if (!isrc) return false;
  return TrackPlayer.isMusicHapticTrackAvailable(isrc);
}

/**
 * Set the stereo balance.
 * @param balance -1.0 (full left) to 1.0 (full right), 0.0 = center
 */
export async function setBalance(balance: number): Promise<void> {
  return TrackPlayer.setBalance(balance);
}
