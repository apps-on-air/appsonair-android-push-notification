package com.appsonair.apppush.iam.container

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.accessibility.AccessibilityEvent
import android.widget.FrameLayout
import android.widget.TextView
import com.appsonair.apppush.R
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.appsonair.apppush.AppPushService
import com.appsonair.apppush.LogLevel
import com.appsonair.apppush.iam.action.IamDismissReason
import com.appsonair.apppush.iam.model.IamAnimation
import com.appsonair.apppush.iam.model.IamLayout
import com.appsonair.apppush.iam.model.IamStyle
import com.appsonair.apppush.iam.render.IamRenderEnvironment
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** What the container tells the presenter. Main thread. */
internal interface IamContainerListener {
    /** A gesture asked to close: swipe, backdrop tap, back button or auto-dismiss. */
    fun onDismissRequested(reason: IamDismissReason)
    /** Rotation, split screen, IME, insets or theme changed: tell the page. */
    fun onEnvironmentChanged(env: IamRenderEnvironment)
}

/**
 * The native frame around one message (§4.1, §8.8). An overlay added to the top Activity's
 * decor view, so the host layout is never touched:
 *
 * - [attach]: the WebView goes in invisible, without touch or accessibility, at the largest size
 *   the card may take, so the page lays out at its real width while it renders.
 * - [reveal]: `rendered` arrived. The card takes the page's height (clamped), animates in, and
 *   the auto-dismiss timer starts.
 * - [moveTo]: the user went to another Activity; the overlay follows without reloading.
 * - [dismiss]: animates out and removes everything.
 *
 * Layouts: banners sit inside the safe area at the top or bottom and leave the rest of the screen
 * usable; MODAL is centred over a dim backdrop; FULL_SCREEN covers the screen edge to edge and the
 * page gets the safe area. Main thread only.
 */
internal class IamContainer(
    private val layout: IamLayout,
    private val style: IamStyle,
    private val content: View,
    private val listener: IamContainerListener,
    private val clock: () -> Long = { SystemClock.uptimeMillis() }
) {
    private var activity: Activity? = null
    private var root: RootLayout? = null
    private var card: CardLayout? = null
    private var insets = Insets()
    private var revealed = false
    private var dismissing = false
    private var contentHeightDp = 0
    private val handler = Handler(Looper.getMainLooper())
    private var back: BackRegistration? = null
    private val hiddenFromA11y = mutableListOf<Pair<View, Int>>()

    // Auto-dismiss (§4.1): counts only while visible, in the foreground and not read by a screen reader.
    private var autoRemainingMs: Long? = style.autoDismissSeconds?.let { it * 1000L }
    private var autoStartedAt = 0L
    private var autoPausedForBackground = false
    private var autoPausedForA11y = false
    private val autoTask = Runnable {
        autoScheduled = false
        autoRemainingMs = 0
        listener.onDismissRequested(IamDismissReason.AUTO)
    }

    /** The user is dragging a banner: taps are ignored meanwhile. */
    val isDragging: Boolean get() = card?.dragging == true

    val isAttached: Boolean get() = root != null
    val attachedActivity: Activity? get() = activity

    private val isBanner get() = layout == IamLayout.BANNER_TOP || layout == IamLayout.BANNER_BOTTOM
    private val isBlocking get() = layout == IamLayout.MODAL || layout == IamLayout.FULL_SCREEN

    /** Adds the overlay with the content invisible. */
    fun attach(activity: Activity) {
        check(root == null) { "attach() once; use moveTo()" }
        val r = RootLayout(activity)
        val c = CardLayout(activity)
        (content.parent as? ViewGroup)?.removeView(content)
        c.addView(content, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        r.addView(c, FrameLayout.LayoutParams(0, 0))
        root = r
        card = c

        content.alpha = 0f
        content.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        r.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        r.isClickable = false // touches pass through until revealed

        ViewCompat.setOnApplyWindowInsetsListener(r) { _, windowInsets ->
            val bars = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val ime = windowInsets.getInsets(WindowInsetsCompat.Type.ime())
            val next = Insets(bars.left, bars.top, bars.right, max(bars.bottom, ime.bottom))
            if (next != insets) {
                insets = next
                layoutCard()
                if (revealed) listener.onEnvironmentChanged(environment())
            }
            windowInsets
        }
        addTo(activity)
        layoutCard()
    }

    /** The page is laid out at [heightDp]: size the card and show it. */
    fun reveal(heightDp: Int) {
        val r = root ?: return
        val c = card ?: return
        if (revealed || dismissing) return
        revealed = true
        contentHeightDp = heightDp
        layoutCard()

        content.alpha = 1f
        content.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        r.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        applyBackdrop()
        if (isBlocking) hideHostFromA11y()
        registerBack()
        if (style.closeButton) addCloseButton(c)
        animateIn(c)
        if (isBlocking) content.requestFocus()
        startAutoDismiss()
    }

    /** `close_button = true` (§8.8): a 32 dp touch target at the top end corner, mirrored in RTL. */
    private fun addCloseButton(c: CardLayout) {
        val ctx = c.context
        val size = (CLOSE_BUTTON_DP * density(ctx)).roundToInt()
        val button = TextView(ctx).apply {
            text = "✕"
            gravity = Gravity.CENTER
            textSize = 16f
            setTextColor(if (IamRenderEnvironment.from(ctx).theme == IamRenderEnvironment.THEME_DARK) Color.WHITE else Color.BLACK)
            contentDescription = ctx.getString(R.string.aoa_iam_close)
            isClickable = true
            isFocusable = true
            setOnClickListener {
                if (!dismissing) listener.onDismissRequested(IamDismissReason.CLOSE_BUTTON)
            }
        }
        val top = if (layout == IamLayout.FULL_SCREEN) insets.top else 0
        c.addView(button, FrameLayout.LayoutParams(size, size, Gravity.TOP or Gravity.END).apply { topMargin = top })
    }

    /** The page asked for a new height. */
    fun resize(heightDp: Int) {
        if (!revealed || dismissing) return
        contentHeightDp = heightDp
        layoutCard()
    }

    /** Moves the overlay to [next] (the user changed Activity), keeping the page as it is. */
    fun moveTo(next: Activity) {
        if (root == null || next === activity || dismissing) return
        removeFromCurrent()
        addTo(next)
        layoutCard()
        if (revealed) {
            applyBackdrop()
            if (isBlocking) hideHostFromA11y()
            registerBack()
        }
    }

    /** App to background / foreground. */
    fun setForeground(foreground: Boolean) {
        autoPausedForBackground = !foreground
        updateAutoDismiss()
    }

    /**
     * Animates out and removes the overlay; [onEnd] runs once it is gone. Called once; a second
     * call is ignored. [immediately] skips the animation (render failure, Activity destroyed).
     */
    fun dismiss(immediately: Boolean = false, onEnd: () -> Unit) {
        if (dismissing) return
        dismissing = true
        handler.removeCallbacks(autoTask)
        back?.unregister()
        back = null
        val c = card
        val finish = {
            removeFromCurrent()
            root?.removeAllViews()
            card?.removeAllViews()
            root = null
            card = null
            onEnd()
        }
        if (c == null || immediately || !revealed || !c.isAttachedToWindow) finish() else animateOut(c, finish)
    }

    /** What the page is told: the card's size as viewport, and the safe area when edge to edge. */
    fun environment(): IamRenderEnvironment {
        val ctx = activity ?: content.context
        val base = IamRenderEnvironment.from(ctx)
        val d = density(ctx)
        val (w, h) = maxCardSizePx(ctx)
        return if (layout == IamLayout.FULL_SCREEN) {
            base.copy(
                viewportWidthDp = (w / d).roundToInt(), viewportHeightDp = (h / d).roundToInt(),
                safeTopDp = (insets.top / d).roundToInt(), safeRightDp = (insets.right / d).roundToInt(),
                safeBottomDp = (insets.bottom / d).roundToInt(), safeLeftDp = (insets.left / d).roundToInt()
            )
        } else {
            base.copy(viewportWidthDp = (w / d).roundToInt(), viewportHeightDp = (h / d).roundToInt())
        }
    }

    // ---- placement -------------------------------------------------------------------------

    private fun addTo(next: Activity) {
        val r = root ?: return
        val decor = next.window?.decorView as? ViewGroup ?: return
        activity = next
        (r.parent as? ViewGroup)?.removeView(r)
        decor.addView(r, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        r.bringToFront()
        // The new window may not have dispatched insets to us yet: ask for them.
        ViewCompat.requestApplyInsets(r)
    }

    private fun removeFromCurrent() {
        back?.unregister()
        back = null
        restoreHostA11y()
        root?.let { (it.parent as? ViewGroup)?.removeView(it) }
        activity = null
    }

    /** Largest card the layout allows, in px: the base for sizing and for the page's viewport. */
    private fun maxCardSizePx(ctx: Context): Pair<Int, Int> {
        val d = density(ctx)
        val screenW = rootWidth(ctx)
        val screenH = rootHeight(ctx)
        val safeW = screenW - insets.left - insets.right
        val safeH = screenH - insets.top - insets.bottom
        return when (layout) {
            IamLayout.FULL_SCREEN -> screenW to screenH
            IamLayout.BANNER_TOP, IamLayout.BANNER_BOTTOM -> {
                val w = min(safeW - (2 * BANNER_MARGIN_DP * d).toInt(), (BANNER_MAX_WIDTH_DP * d).toInt())
                w to (safeH * BANNER_MAX_HEIGHT_FRACTION).toInt()
            }
            else -> {
                val w = min(safeW - (2 * MODAL_MARGIN_DP * d).toInt(), (MODAL_MAX_WIDTH_DP * d).toInt())
                w to (safeH * MODAL_MAX_HEIGHT_FRACTION).toInt()
            }
        }.let { (w, h) -> max(w, 1) to max(h, 1) }
    }

    private fun layoutCard() {
        val c = card ?: return
        val ctx = c.context
        val d = density(ctx)
        val (maxW, maxH) = maxCardSizePx(ctx)
        val height = when {
            layout == IamLayout.FULL_SCREEN -> ViewGroup.LayoutParams.MATCH_PARENT
            !revealed -> maxH
            else -> (contentHeightDp * d).roundToInt().coerceIn(1, maxH)
        }
        val lp = (c.layoutParams as? FrameLayout.LayoutParams) ?: FrameLayout.LayoutParams(0, 0)
        lp.width = if (layout == IamLayout.FULL_SCREEN) ViewGroup.LayoutParams.MATCH_PARENT else maxW
        lp.height = height
        lp.setMargins(0, 0, 0, 0)
        when (layout) {
            IamLayout.BANNER_TOP -> {
                lp.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                lp.topMargin = insets.top + (BANNER_MARGIN_DP * d).toInt()
            }
            IamLayout.BANNER_BOTTOM -> {
                lp.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                lp.bottomMargin = insets.bottom + (BANNER_MARGIN_DP * d).toInt()
            }
            IamLayout.FULL_SCREEN -> lp.gravity = Gravity.FILL
            else -> {
                lp.gravity = Gravity.CENTER
                // Centre within the safe area, not the whole screen.
                lp.setMargins(insets.left, insets.top, insets.right, insets.bottom)
            }
        }
        c.layoutParams = lp
    }

    private fun applyBackdrop() {
        val r = root ?: return
        val color = style.overlayColor ?: when (layout) {
            IamLayout.MODAL -> DEFAULT_DIM
            IamLayout.FULL_SCREEN -> Color.TRANSPARENT
            else -> null
        }
        if (color == null || isBanner) {
            // Banners leave the screen usable: the root never takes a touch.
            r.background = null
            r.setOnClickListener(null) // sets clickable again: clear it after
            r.isClickable = false
            return
        }
        r.setBackgroundColor(color)
        r.isClickable = true // blocks the host screen
        r.setOnClickListener {
            if (layout == IamLayout.MODAL && style.dismissible && style.dismissOnOutsideClick && !dismissing) {
                listener.onDismissRequested(IamDismissReason.BACKDROP)
            }
        }
    }

    // ---- accessibility -----------------------------------------------------------------------

    /** MODAL and FULL_SCREEN: TalkBack reads only the message while it shows. */
    private fun hideHostFromA11y() {
        val decor = activity?.window?.decorView as? ViewGroup ?: return
        restoreHostA11y()
        for (i in 0 until decor.childCount) {
            val child = decor.getChildAt(i)
            if (child === root) continue
            hiddenFromA11y += child to child.importantForAccessibility
            child.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }
    }

    private fun restoreHostA11y() {
        hiddenFromA11y.forEach { (view, previous) -> view.importantForAccessibility = previous }
        hiddenFromA11y.clear()
    }

    // ---- back button -------------------------------------------------------------------------

    private fun registerBack() {
        back?.unregister()
        back = null
        val act = activity ?: return
        // Banners that can't be dismissed let back go to the app; blocking layouts swallow it.
        if (!style.dismissible && isBanner) return
        val onBack = {
            if (style.dismissible && !dismissing) listener.onDismissRequested(IamDismissReason.BACK_BUTTON)
        }
        back = BackRegistration.register(act, listOf(root!!, content), onBack)
    }

    // ---- auto-dismiss ------------------------------------------------------------------------

    private fun startAutoDismiss() {
        if (autoRemainingMs == null) return
        updateAutoDismiss()
    }

    private fun updateAutoDismiss() {
        val remaining = autoRemainingMs ?: return
        if (!revealed || dismissing) return
        val shouldRun = !autoPausedForBackground && !autoPausedForA11y
        if (autoScheduled && !shouldRun) {
            handler.removeCallbacks(autoTask)
            autoScheduled = false
            autoRemainingMs = max(0L, remaining - (clock() - autoStartedAt))
        } else if (!autoScheduled && shouldRun) {
            autoScheduled = true
            autoStartedAt = clock()
            handler.postDelayed(autoTask, remaining)
        }
    }

    private var autoScheduled = false

    // ---- animation ---------------------------------------------------------------------------

    private fun animationKind(ctx: Context): IamAnimation {
        val reduceMotion = IamRenderEnvironment.from(ctx).reduceMotion
        return if (reduceMotion && style.animation != IamAnimation.NONE) IamAnimation.FADE else style.animation
    }

    private fun duration(ctx: Context, enter: Boolean): Long =
        if (IamRenderEnvironment.from(ctx).reduceMotion) REDUCED_MOTION_MS else if (enter) ENTER_MS else EXIT_MS

    private fun slideDistance(c: View): Float = when (layout) {
        IamLayout.BANNER_TOP -> -(c.height.takeIf { it > 0 } ?: c.layoutParams.height).toFloat() - insets.top
        else -> (c.height.takeIf { it > 0 } ?: c.layoutParams.height.coerceAtLeast(0)).toFloat() + insets.bottom
    }

    private fun animateIn(c: CardLayout) {
        val backdrop = root?.background
        val kind = animationKind(c.context)
        when (kind) {
            IamAnimation.NONE -> Unit
            IamAnimation.FADE -> {
                c.alpha = 0f
                c.animate().alpha(1f).setDuration(duration(c.context, true)).start()
            }
            IamAnimation.SLIDE -> {
                c.post {
                    c.translationY = slideDistance(c)
                    c.animate().translationY(0f).setDuration(duration(c.context, true)).start()
                }
            }
        }
        // The backdrop fades in under the card, whatever the card does.
        if (backdrop != null && kind != IamAnimation.NONE) {
            root?.alpha = 0f
            root?.animate()?.alpha(1f)?.setDuration(duration(c.context, true))?.start()
        }
    }

    private fun animateOut(c: CardLayout, end: () -> Unit) {
        val kind = animationKind(c.context)
        if (kind == IamAnimation.NONE) return end()
        val ms = duration(c.context, false)
        val anim = c.animate().setDuration(ms)
        if (kind == IamAnimation.FADE) anim.alpha(0f) else anim.translationY(slideDistance(c))
        root?.takeIf { it.background != null }?.animate()?.alpha(0f)?.setDuration(ms)?.start()
        var done = false
        anim.setListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) { if (!done) { done = true; end() } }
            override fun onAnimationCancel(animation: Animator) { if (!done) { done = true; end() } }
        }).start()
    }

    // ---- views -------------------------------------------------------------------------------

    /** The overlay: follows configuration changes for the page. */
    private inner class RootLayout(context: Context) : FrameLayout(context) {
        override fun onConfigurationChanged(newConfig: Configuration?) {
            super.onConfigurationChanged(newConfig)
            post {
                layoutCard()
                if (revealed && !dismissing) listener.onEnvironmentChanged(environment())
            }
        }

        override fun onDetachedFromWindow() {
            super.onDetachedFromWindow()
            // The Activity went away under us (finish, recreate): the presenter moves us on resume.
        }
    }

    /**
     * The card: swipe to dismiss for banners (up for the top banner, down for the bottom one), and
     * pauses auto-dismiss while a screen reader is on the message.
     */
    private inner class CardLayout(context: Context) : FrameLayout(context) {
        var dragging = false
            private set
        private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
        private val minFling = ViewConfiguration.get(context).scaledMinimumFlingVelocity
        private var downY = 0f
        private var velocity: VelocityTracker? = null

        private val canSwipe get() = isBanner && style.dismissible && revealed && !dismissing
        private val sign get() = if (layout == IamLayout.BANNER_TOP) -1f else 1f

        override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
            if (!canSwipe) return false
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> { downY = ev.rawY; dragging = false; track(ev, reset = true) }
                MotionEvent.ACTION_MOVE -> {
                    track(ev)
                    val dy = (ev.rawY - downY) * sign
                    if (dy > touchSlop) { dragging = true; parent?.requestDisallowInterceptTouchEvent(true) }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> endTracking()
            }
            return dragging
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(ev: MotionEvent): Boolean {
            if (!dragging) return super.onTouchEvent(ev)
            track(ev)
            when (ev.actionMasked) {
                MotionEvent.ACTION_MOVE -> {
                    val dy = ((ev.rawY - downY) * sign).coerceAtLeast(0f)
                    translationY = dy * sign
                    alpha = 1f - min(0.5f, dy / max(1, height) * 0.5f)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val dy = ((ev.rawY - downY) * sign).coerceAtLeast(0f)
                    velocity?.computeCurrentVelocity(1000)
                    val v = (velocity?.yVelocity ?: 0f) * sign
                    endTracking()
                    dragging = false
                    if (ev.actionMasked == MotionEvent.ACTION_UP && (dy > height * SWIPE_FRACTION || v > minFling * 4)) {
                        listener.onDismissRequested(IamDismissReason.SWIPE)
                    } else {
                        animate().translationY(0f).alpha(1f).setDuration(EXIT_MS).start()
                    }
                }
            }
            return true
        }

        private fun track(ev: MotionEvent, reset: Boolean = false) {
            if (reset) { velocity?.recycle(); velocity = VelocityTracker.obtain() }
            velocity?.addMovement(ev)
        }

        private fun endTracking() { velocity?.recycle(); velocity = null }

        override fun onRequestSendAccessibilityEvent(child: View, event: AccessibilityEvent): Boolean {
            when (event.eventType) {
                AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED -> { autoPausedForA11y = true; updateAutoDismiss() }
                AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUS_CLEARED -> { autoPausedForA11y = false; updateAutoDismiss() }
            }
            return super.onRequestSendAccessibilityEvent(child, event)
        }
    }

    private data class Insets(val left: Int = 0, val top: Int = 0, val right: Int = 0, val bottom: Int = 0)

    private fun density(ctx: Context) = ctx.resources.displayMetrics.density

    private fun rootWidth(ctx: Context): Int =
        root?.width?.takeIf { it > 0 } ?: (activity?.window?.decorView?.width?.takeIf { it > 0 })
            ?: (ctx.resources.configuration.screenWidthDp * density(ctx)).roundToInt()

    private fun rootHeight(ctx: Context): Int =
        root?.height?.takeIf { it > 0 } ?: (activity?.window?.decorView?.height?.takeIf { it > 0 })
            ?: (ctx.resources.configuration.screenHeightDp * density(ctx)).roundToInt() + insets.top + insets.bottom

    companion object {
        const val ENTER_MS = 250L
        const val EXIT_MS = 200L
        const val REDUCED_MOTION_MS = 150L
        const val BANNER_MARGIN_DP = 12
        const val BANNER_MAX_WIDTH_DP = 600
        const val BANNER_MAX_HEIGHT_FRACTION = 0.4f
        const val MODAL_MARGIN_DP = 24
        const val MODAL_MAX_WIDTH_DP = 480
        const val MODAL_MAX_HEIGHT_FRACTION = 0.85f
        const val CLOSE_BUTTON_DP = 32
        const val SWIPE_FRACTION = 0.3f
        val DEFAULT_DIM = Color.argb(0x99, 0, 0, 0)
    }
}

/** One way of catching the back button while a message shows; removed when it closes or moves. */
internal fun interface BackRegistration {
    fun unregister()

    companion object {
        private val hasComponentActivity: Boolean by lazy {
            runCatching { Class.forName("androidx.activity.ComponentActivity") }.isSuccess
        }

        /** [views]: the overlay root first, then the content (the WebView holds focus once touched). */
        fun register(activity: Activity, views: List<View>, onBack: () -> Unit): BackRegistration {
            if (hasComponentActivity) AndroidxBack.register(activity, onBack)?.let { return it }
            return platform(activity, views, onBack)
        }

        /** Android 13+ predictive back for apps that opted in, plus the BACK key for the rest. */
        private fun platform(activity: Activity, views: List<View>, onBack: () -> Unit): BackRegistration {
            var invoked: Any? = null
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val cb = OnBackInvokedCallback { onBack() }
                runCatching {
                    activity.onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_OVERLAY, cb)
                    invoked = cb
                }
            }
            val keys = View.OnKeyListener { _, keyCode, event ->
                if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) { onBack(); true }
                else keyCode == KeyEvent.KEYCODE_BACK
            }
            views.forEach { it.setOnKeyListener(keys) }
            views.first().isFocusableInTouchMode = true
            views.first().requestFocus()
            return BackRegistration {
                views.forEach { it.setOnKeyListener(null) }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    (invoked as? OnBackInvokedCallback)?.let { cb ->
                        runCatching { activity.onBackInvokedDispatcher.unregisterOnBackInvokedCallback(cb) }
                    }
                }
            }
        }
    }
}

/**
 * androidx.activity reaches us through Firebase (play-services → fragment), but a host app can
 * exclude it: only loaded after the runtime check.
 */
private object AndroidxBack {
    fun register(activity: Activity, onBack: () -> Unit): BackRegistration? {
        val owner = activity as? androidx.activity.ComponentActivity ?: return null
        val callback = object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = onBack()
        }
        return try {
            owner.onBackPressedDispatcher.addCallback(callback)
            BackRegistration { callback.remove() }
        } catch (t: Throwable) {
            AppPushService.log("IAM: could not hook the back button — ${t.message}", LogLevel.DEBUG)
            null
        }
    }
}
