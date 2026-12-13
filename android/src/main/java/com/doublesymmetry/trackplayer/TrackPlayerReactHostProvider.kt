package com.doublesymmetry.trackplayer

import com.facebook.react.ReactApplication
import com.facebook.react.ReactHost

/**
 * Optional for apps that build their ReactHost lazily. Reading this property must never
 * create a host, or wait for one being created. Return null until the host is available.
 * Headless tasks still use ReactApplication.reactHost to start React when needed.
 */
public interface TrackPlayerReactHostProvider {
    public val existingReactHost: ReactHost?
}

internal fun ReactApplication.reactHostForEvent(): ReactHost? =
    // A cold provider has no recipient. Falling back on null would construct the package list.
    if (this is TrackPlayerReactHostProvider) existingReactHost else reactHost
