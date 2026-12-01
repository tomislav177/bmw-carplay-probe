package io.bimmergestalt.bmwcarplay.spotifyweb

import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout

/**
 * Invisible, non-interactive host container placed behind `MainActivity`'s opaque layout.
 * Gives the background Spotify Web `WebView` a real attached Android `Window` and full viewport
 * dimensions for Widevine EME DRM initialization while guaranteeing zero touch, focus, or
 * accessibility interference with `MainActivity`.
 */
class NonInteractiveBgContainer @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : FrameLayout(context, attrs, defStyleAttr) {

    init {
        isClickable = false
        isFocusable = false
        isFocusableInTouchMode = false
        descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
    }

    override fun dispatchTouchEvent(ev: MotionEvent?): Boolean = false

    override fun onInterceptTouchEvent(ev: MotionEvent?): Boolean = false
}
