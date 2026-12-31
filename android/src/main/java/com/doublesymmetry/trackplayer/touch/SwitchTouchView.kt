package com.doublesymmetry.trackplayer.touch

import android.content.Context
import android.view.MotionEvent
import com.facebook.react.views.view.ReactViewGroup
import com.lovegaoshi.kotlinaudio.player.components.SwitchIntents

/**
 * Goes around the app's Next or Previous button and tells the player the moment a finger lands on
 * it, without waiting for JS (SwitchIntents). It only watches: the press is still the button's.
 *
 * The finger landing and not lifting, because the lifting never gets here: gesture-handler, which
 * the button is made with, takes the touch over as soon as it recognises the tap.
 */
class SwitchTouchView(context: Context) : ReactViewGroup(context) {
    var watching = true

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (watching && event.actionMasked == MotionEvent.ACTION_DOWN) {
            SwitchIntents.shared.noteTouch(event.eventTime)
        }
        return super.dispatchTouchEvent(event)
    }
}
