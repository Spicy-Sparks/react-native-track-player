package com.doublesymmetry.trackplayer.touch

import com.facebook.react.uimanager.ThemedReactContext
import com.facebook.react.uimanager.ViewGroupManager
import com.facebook.react.uimanager.annotations.ReactProp

class SwitchTouchViewManager : ViewGroupManager<SwitchTouchView>() {
    override fun getName() = "RNTrackPlayerSwitchTouch"

    override fun createViewInstance(reactContext: ThemedReactContext) = SwitchTouchView(reactContext)

    /** Off while the button does nothing: a touch there replaces no song. */
    @ReactProp(name = "watching", defaultBoolean = true)
    fun setWatching(view: SwitchTouchView, watching: Boolean) {
        view.watching = watching
    }
}
