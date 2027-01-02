package net.sletov.tunevoicelistener

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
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
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.view.animation.Interpolator
import kotlin.math.min

/**
 * Ambient display layer (Settings → "Ambient display", [Prefs.getAmbient]):
 *
 *  - Idle blackout: after [IDLE_TIMEOUT_MS] (60 s) without any touch/key on
 *    the screen the whole UI is covered by a pure-black view and the status /
 *    navigation bars are hidden, so an AMOLED panel stays dark; the next
 *    touch or key event brings the UI back and restarts the idle countdown.
 *  - Dialogue ring: a fully bright white ring (outline, hollow centre) in the
 *    centre of the screen. The service routes ring events (show / word / hide)
 *    to the device that owns the active dialogue's audio source (see
 *    RecognitionService's routeCircleEvent): "show" grows the ring out of the
 *    centre of the screen, "word" makes it pop — a quick scale pulse
 *    (recognized words are arriving for this dialogue; the ring itself stays
 *    at full brightness), "hide" shrinks it back into the centre until it
 *    disappears when the dialogue ends.
 *  - Screen brightness: while the blackout is up the window brightness drops
 *    to the minimum ([Prefs.getAmbientDim]); while the ring is shown it
 *    rises to the percentage from Settings ([Prefs.getAmbientCircleBrightness]).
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
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            // Fully opaque white: the ring is drawn at maximum brightness.
            // The word-arrival pulse is a scale pop, because the alpha of a
            // fully bright ring has no headroom left to flash.
            color = Color.WHITE
            // ring: only the outline is drawn, the centre stays transparent
            // (the blacked-out screen shows through it)
            style = Paint.Style.STROKE
            strokeWidth = dp(10f).toFloat()
        }
        override fun onDraw(canvas: Canvas) {
            // Centre of the view; the stroke centre-line radius is half the
            // smaller side minus half the stroke, so the outer edge of the
            // ring touches the view bounds exactly and stays centred.
            val c = min(width, height) / 2f
            canvas.drawCircle(c, c, c - paint.strokeWidth / 2f, paint)
        }
    }

    private var enabled = false
    private var blackVisible = false
    private var circleVisible = false
    private var scaleAnimator: ValueAnimator? = null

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
     * next resume starts from a normal UI. The screen brightness override
     * goes away with it (back to the system value). */
    fun onPause() {
        handler.removeCallbacks(idleRunnable)
        hideBlack()
        // Lifecycle paths drop the ring immediately — no exit animation.
        hideCircle(animated = false)
        updateBrightness()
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
            hideCircle(animated = false)
        } else {
            onUserInput()
        }
        updateBrightness()
    }

    /**
     * Screen brightness of the app window (the window covers the whole screen
     * in both states, so this is the brightness the user sees):
     *  - dialogue ring shown → the percentage from Settings
     *    ([Prefs.getAmbientCircleBrightness]);
     *  - otherwise idle blackout up and dimming enabled → minimum (0.0);
     *  - otherwise → -1, the system brightness.
     * The override is dropped in [onPause] / when the setting is switched off.
     */
    private fun updateBrightness() {
        val lp = activity.window.attributes
        val target = when {
            !enabled -> -1f
            circleVisible ->
                Prefs.getAmbientCircleBrightness(activity) / 100f
            blackVisible && Prefs.getAmbientDim(activity) -> 0f
            else -> -1f
        }
        if (lp.screenBrightness != target) {
            lp.screenBrightness = target
            activity.window.attributes = lp
            android.util.Log.i(TAG, "ambient screen brightness -> $target")
            DiagLog.vlog("ambient screen brightness -> $target")
        }
    }

    private fun showBlack() {
        blackVisible = true
        blackView.visibility = View.VISIBLE
        updateBrightness()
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
        updateBrightness()
        val w = activity.window
        w.clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
        @Suppress("DEPRECATION")
        w.decorView.systemUiVisibility = 0
    }

    /** Dialogue started on this device's audio source: the ring grows out of
     * the centre of the screen and the brightness rises to the configured
     * value. */
    fun showCircle() {
        if (!enabled) return
        circleVisible = true
        circleView.visibility = View.VISIBLE
        animateScale(0f, 1f, SHOW_DURATION_MS, DecelerateInterpolator()) {}
        updateBrightness()
    }

    /** Words of the active dialogue arrived: quick scale pop (the ring itself
     * is fully bright, so the blink is motion, not alpha). Skipped while the
     * ring is leaving the screen ([circleVisible] is already false). */
    fun pulseCircle() {
        if (!enabled || !circleVisible || circleView.visibility != View.VISIBLE) return
        animateScale(POP_SCALE, 1f, POP_DURATION_MS, DecelerateInterpolator()) {}
    }

    /** Dialogue ended: the ring shrinks back into the centre of the screen
     * and disappears there; brightness goes back right away (the dialogue is
     * over). Lifecycle paths ([onPause], setting switched off) pass
     * [animated] = false and drop the ring immediately. */
    fun hideCircle(animated: Boolean = true) {
        scaleAnimator?.cancel()
        scaleAnimator = null
        val wasVisible = circleView.visibility == View.VISIBLE
        circleVisible = false
        updateBrightness()
        if (!wasVisible) {
            circleView.scaleX = 1f
            circleView.scaleY = 1f
            return
        }
        if (!animated) {
            circleView.scaleX = 1f
            circleView.scaleY = 1f
            circleView.visibility = View.GONE
            return
        }
        animateScale(circleView.scaleX, 0f, HIDE_DURATION_MS, AccelerateInterpolator()) {
            circleView.scaleX = 1f
            circleView.scaleY = 1f
            circleView.visibility = View.GONE
        }
    }

    /** Animates the ring scale [from] → [to] around the view centre (the
     * screen centre), replacing any running scale animation. [onEnd] runs
     * only when the animation completes on its own — a replaced (cancelled)
     * animation never fires it. */
    private fun animateScale(
        from: Float,
        to: Float,
        durationMs: Long,
        interpolator: Interpolator,
        onEnd: () -> Unit
    ) {
        scaleAnimator?.cancel()
        circleView.scaleX = from
        circleView.scaleY = from
        val animator = ValueAnimator.ofFloat(from, to).apply {
            duration = durationMs
            setInterpolator(interpolator)
            addUpdateListener {
                val s = it.animatedValue as Float
                circleView.scaleX = s
                circleView.scaleY = s
            }
        }
        var canceled = false
        animator.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationCancel(animation: Animator) {
                canceled = true
            }

            override fun onAnimationEnd(animation: Animator) {
                if (!canceled) onEnd()
            }
        })
        scaleAnimator = animator
        animator.start()
    }

    private fun dp(value: Float): Int =
        (value * activity.resources.displayMetrics.density).toInt()

    private companion object {
        const val TAG = "TuneVoiceAmbient"
        const val IDLE_TIMEOUT_MS = 60_000L

        /** Ring grows out of the screen centre when a dialogue starts. */
        const val SHOW_DURATION_MS = 300L

        /** Ring shrinks back into the screen centre when a dialogue ends. */
        const val HIDE_DURATION_MS = 300L

        /** Enlarged size of the word-arrival scale pop (the ring itself is
         * drawn fully bright — its alpha has no flash headroom). */
        const val POP_SCALE = 1.1f

        /** Duration of the word-arrival scale pop. */
        const val POP_DURATION_MS = 400L

        /** Pure #000000, fully opaque: on an AMOLED panel such pixels switch
         * off completely, so the blacked-out area does not glow. */
        const val BLACK = 0xFF000000.toInt()
    }
}