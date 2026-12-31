import React from 'react';
import {
  Platform,
  UIManager,
  View,
  requireNativeComponent,
  type ViewProps,
} from 'react-native';

export interface SwitchTouchViewProps extends ViewProps {
  /** False while the button does nothing. Defaults to true. */
  watching?: boolean;
}

const NAME = 'RNTrackPlayerSwitchTouch';

// An Android app built before this view, and every other platform, get a plain View.
const NativeSwitchTouchView =
  Platform.OS === 'android' && UIManager.hasViewManagerConfig(NAME)
    ? requireNativeComponent<SwitchTouchViewProps>(NAME)
    : null;

/**
 * Goes around the app's own Next or Previous button. On Android the player knows of the skip as the
 * finger lands, before JS does, and a song that an earlier skip was about to start stays silent.
 * The press itself is still the button's, and so is saying that none came (dropSwitchTouch).
 */
export const SwitchTouchView: React.FC<SwitchTouchViewProps> = ({
  watching = true,
  ...props
}) =>
  NativeSwitchTouchView ? (
    <NativeSwitchTouchView {...props} watching={watching} />
  ) : (
    <View {...props} />
  );
