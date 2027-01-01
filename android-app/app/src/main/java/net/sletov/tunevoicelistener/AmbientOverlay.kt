package net.sletov.tunevoicelistener

import android.animation.ObjectAnimator
import android.app.Activity
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import kotlin.math.min

/**
 * Ambient display layer (Settings → "Ambient display", [Prefs.getAmbient]):
 *
 *  - Idle blackout: after [IDLE_TIMEOUT_MS] (60 s) without any touch/key on
 *    the screen the whole UI is covered by a pure-black view and the status /
 *    navigation bars are hidden, so an AMOLED panel stays dark; the next
 *    touch or key event brings the UI back and restarts the idle countdown.
 *  - Dialogue circle: a white circle in the centre of the screen. The
 *    service routes circle events (show / word / hide) to the device that
 *    owns the active dialogue's audio source (see RecognitionService's
 *    routeCircleEvent): "show" appears the circle, "word" makes it pulse
 *    smoothly (recognized words are arriving for this dialogue), "hide"
 *    removes it when the dialogue ends.
 *
 * Both views live in the activity's decorView — the black view below, the
 * circle above — so the circle stays visible on the blacked-out screen. The
 * overlay is completely inert while the setting is off.
 */
class AmbientOverlay(private val activity: Activity) {

    private val handler = Handler(Looper.getMainLooper())

    // Pure #000000 (fully opaque, no transparency, no alpha): on an AMOLED
    // panel such pixels switch off completely, so the blacked-out area does
    // not glow. Anything lighter (grey, translucent layers) would light the
    // pixels up.
    private val blackView = View(activity).apply {
        setBackgroundColor(BLACK)
        isClickable = true // swallow taps while black; the activity still
        // sees them first via dispatchTouchEvent
        visibility = View.GONE
    }

    private val circleView = object : View(activity) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        override fun onDraw(canvas: Canvas) {
            val r = min(width, height) / 2f
            canvas.drawCircle(r, r, r, paint)
        }
    }

    private var enabled = false
    private var blackVisible = false
    private var pulseAnimator: ObjectAnimator? = null

    private val idleRunnable = Runnable { showBlack() }

    init {
        val decor = activity.window.decorView as ViewGroup
        decor.addView(
            blackView,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        val size = dp(110f)
        decor.addView(
            circleView,
            android.widget.FrameLayout.LayoutParams(
                size,
                size,
                Gravity.CENTER
            )
        )
        circleView.visibility = View.GONE
    }

    /** Call from [Activity.onResume]: (re)read the setting and arm the idle timer. */
    fun onResume() {
        setEnabled(Prefs.getAmbient(activity))
        onUserInput()
    }

    /** Call from [Activity.onPause]: drop the timer and the blackout so the
     * next resume starts from a normal UI. */
    fun onPause() {
        handler.removeCallbacks(idleRunnable)
        hideBlack()
        hideCircle()
    }

    /** Any touch/key on the screen: lift the blackout and restart the idle timer. */
    fun onUserInput() {
        if (!enabled) return
        if (blackVisible) hideBlack()
        handler.removeCallbacks(idleRunnable)
        handler.postDelayed(idleRunnable, IDLE_TIMEOUT_MS)
    }

    fun setEnabled(value: Boolean) {
        enabled = value
        if (!value) {
            handler.removeCallbacks(idleRunnable)
            hideBlack()
            hideCircle()
        } else {
            onUserInput()
        }
    }

    private fun showBlack() {
        blackVisible = true
        blackView.visibility = View.VISIBLE
        val w = activity.window
        w.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
        @Suppress("DEPRECATION")
        w.decorView.systemUiVisibility = w.decorView.systemUiVisibility or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
    }

    private fun hideBlack() {
        if (!blackVisible) return
        blackVisible = false
        blackView.visibility = View.GONE
        val w = activity.window
        w.clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
        @Suppress("DEPRECATION")
        w.decorView.systemUiVisibility = 0
    }

    /** Dialogue started on this device's audio source: circle appears. */
    fun showCircle() {
        if (!enabled) return
        circleView.visibility = View.VISIBLE
        fadeCircleIn()
    }

    /** Words of the active dialogue arrived: smooth blink. */
    fun pulseCircle() {
        if (!enabled || circleView.visibility != View.VISIBLE) return
        fadeCircleIn()
    }

    /** Dialogue ended: circle disappears. */
    fun hideCircle() {
        pulseAnimator?.cancel()
        pulseAnimator = null
        circleView.visibility = View.GONE
    }

    /** Bright flash settling to the steady alpha — the smooth blink. */
    private fun fadeCircleIn() {
        pulseAnimator?.cancel()
        circleView.alpha = 1f
        pulseAnimator = ObjectAnimator.ofFloat(circleView, View.ALPHA, BASE_ALPHA).apply {
            duration = 500L
            interpolator = android.view.animation.DecelerateInterpolator()
            start()
        }
    }

    private fun dp(value: Float): Int =
        (value * activity.resources.displayMetrics.density).toInt()

    private companion object {
        const val IDLE_TIMEOUT_MS = 60_000L
        const val BASE_ALPHA = 0.45f

        /** Pure #000000, fully opaque: on an AMOLED panel such pixels switch
         * off completely, so the blacked-out area does not glow. */
        const val BLACK = 0xFF000000.toInt()
    }
}