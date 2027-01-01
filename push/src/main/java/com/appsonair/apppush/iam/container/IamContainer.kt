package com.appsonair.apppush.iam.container

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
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
import android.view.ViewTreeObserver
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.appsonair.apppush.AppPushService
import com.appsonair.apppush.LogLevel
import com.appsonair.apppush.R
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
    /** A screen reader is on and was moved to the message: start it at the page's title. */
    fun onScreenReaderEntered()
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
    /** Card height while a resize animates; null = follow [contentHeightDp]. */
    private var animatedHeightPx: Int? = null
    private var heightAnimator: ValueAnimator? = null
    private var slideAnimator: ValueAnimator? = null
    /** The in-animation has ended: auto-dismiss may count from here. */
    private var entered = false
    private val enteredTask = Runnable {
        entered = true
        moveScreenReaderIn()
        updateAutoDismiss()
    }
    private val handler = Handler(Looper.getMainLooper())
    private var back: BackRegistration? = null
    private var stopWatchingKeyboard: (() -> Unit)? = null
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
        // The message's own theme decides its colours. The system's (or MIUI's) forced dark mode
        // repaints them as they are drawn, whatever the page asked for. Covers the views inside.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) r.isForceDarkAllowed = false

        ViewCompat.setOnApplyWindowInsetsListener(r) { v, windowInsets ->
            // The overlay covers the whole window, so it needs the window's own insets. Without
            // edge to edge (targetSdk below 35) the decor view consumes the navigation bar
            // before its children see it, and a bottom banner would sit under that bar.
            val next = insetsOf(ViewCompat.getRootWindowInsets(v) ?: windowInsets)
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
        ViewCompat.setAccessibilityPaneTitle(r, r.context.getString(R.string.appsonair_iam_message_opened))
        registerBack()
        val enterMs = animateIn(c)
        // The page holds focus (and the BACK key) from here. The root must then stop being
        // focusable in touch mode: otherwise the first tap on the backdrop only moves focus back
        // to it and never counts as a tap outside (plain-Activity hosts, e.g. Flutter).
        if (isBlocking && content.requestFocus()) r.isFocusableInTouchMode = false
        // Auto-dismiss starts when the in-animation ends.
        if (enterMs > 0) handler.postDelayed(enteredTask, enterMs) else enteredTask.run()
    }

    /** The page asked for a new height: re-clamp and animate there over [RESIZE_MS]. */
    fun resize(heightDp: Int) {
        if (!revealed || dismissing) return
        val c = card ?: return
        contentHeightDp = heightDp
        heightAnimator?.cancel()
        heightAnimator = null
        val from = c.layoutParams?.height ?: 0
        val target = targetHeightPx(c.context, maxCardSizePx(c.context).second)
        if (layout == IamLayout.FULL_SCREEN || from <= 0 || from == target) {
            animatedHeightPx = null
            layoutCard()
            return
        }
        heightAnimator = ValueAnimator.ofInt(from, target).apply {
            duration = RESIZE_MS
            addUpdateListener {
                animatedHeightPx = it.animatedValue as Int
                layoutCard()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (heightAnimator !== animation) return
                    heightAnimator = null
                    animatedHeightPx = null
                    layoutCard()
                }
            })
            start()
        }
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
            if (entered) moveScreenReaderIn()
            // Switching dark mode recreates the Activity at the same size: nothing else tells the page.
            listener.onEnvironmentChanged(environment())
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
        handler.removeCallbacks(enteredTask)
        heightAnimator?.cancel()
        heightAnimator = null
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
        // Take the window's current insets now: they reach a newly added view only on the next
        // layout pass, and the page's safe area must be right before it loads (full screen).
        readWindowInsets()
        // The new window may not have dispatched insets to us yet: ask for them.
        ViewCompat.requestApplyInsets(r)
        watchKeyboard(decor)
    }

    /** Takes the window's insets as they are now, whether or not they were dispatched to us. */
    private fun readWindowInsets() {
        val decor = activity?.window?.decorView ?: return
        val next = ViewCompat.getRootWindowInsets(decor)?.let(::insetsOf) ?: return
        if (next == insets) return
        insets = next
        if (card != null) layoutCard()
        if (revealed) listener.onEnvironmentChanged(environment())
    }

    /**
     * Before Android 11 the keyboard may never be dispatched as an inset: a window that pans
     * gets no new insets, and a sibling view can consume them first. The window is still laid
     * out again, so read them then, or a tall card stays under the keyboard.
     */
    private fun watchKeyboard(decor: View) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) return
        val onLayout = ViewTreeObserver.OnGlobalLayoutListener { if (!dismissing) readWindowInsets() }
        decor.viewTreeObserver.addOnGlobalLayoutListener(onLayout)
        stopWatchingKeyboard = { decor.viewTreeObserver.removeOnGlobalLayoutListener(onLayout) }
    }

    private fun removeFromCurrent() {
        stopWatchingKeyboard?.invoke()
        stopWatchingKeyboard = null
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

    /** The card height layoutCard() applies: the page's height clamped to the layout maximum. */
    private fun targetHeightPx(ctx: Context, maxH: Int): Int = when {
        layout == IamLayout.FULL_SCREEN -> ViewGroup.LayoutParams.MATCH_PARENT
        !revealed -> maxH
        else -> animatedHeightPx?.coerceIn(1, maxH) ?: (contentHeightDp * density(ctx)).roundToInt().coerceIn(1, maxH)
    }

    private fun layoutCard() {
        val c = card ?: return
        val ctx = c.context
        val d = density(ctx)
        val (maxW, maxH) = maxCardSizePx(ctx)
        val height = targetHeightPx(ctx, maxH)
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
                // Centre within the safe area, not the whole screen. A centred child moves by the
                // full difference between its margins, so half of each inset puts it in the middle.
                lp.setMargins(insets.left / 2, insets.top / 2, insets.right / 2, insets.bottom / 2)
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

    /**
     * The pane title only announces the message. The host is hidden from TalkBack under a
     * blocking one, so TalkBack also has to be brought here or it is left with nothing to read.
     * A banner leaves it where the user is. Does nothing when no screen reader is on.
     */
    private fun moveScreenReaderIn() {
        if (!isBlocking || dismissing) return
        if (content.performAccessibilityAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null)) {
            // The page as a whole has no text of its own: on it, TalkBack says nothing.
            // It follows the page's focus to the title, but only while the page's view has focus,
            // which the host may have taken since the message opened.
            content.requestFocus()
            listener.onScreenReaderEntered()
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
            // Our callback runs before the keyboard's own, so an open keyboard is ours to hide first.
            if (!hideKeyboard(act) && style.dismissible && !dismissing) {
                listener.onDismissRequested(IamDismissReason.BACK_BUTTON)
            }
        }
        back = BackRegistration.register(act, listOf(root!!, content), isBlocking, onBack)
    }

    /** True when a keyboard was open and is now closing: that uses up the back press. */
    private fun hideKeyboard(act: Activity): Boolean {
        val decor = act.window?.decorView ?: return false
        if (ViewCompat.getRootWindowInsets(decor)?.isVisible(WindowInsetsCompat.Type.ime()) != true) return false
        val keyboard = act.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return false
        return keyboard.hideSoftInputFromWindow(decor.windowToken, 0)
    }

    // ---- auto-dismiss ------------------------------------------------------------------------

    private fun updateAutoDismiss() {
        val remaining = autoRemainingMs ?: return
        if (!revealed || !entered || dismissing) return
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

    /** The modal's SLIDE is a scale from [MODAL_START_SCALE] with a fade (banners and full screen slide). */
    private val scalesInsteadOfSliding get() = layout == IamLayout.MODAL

    /** Starts the in-animation; returns its length in ms (0 = none). */
    private fun animateIn(c: CardLayout): Long {
        val backdrop = root?.background
        val kind = animationKind(c.context)
        val ms = if (kind == IamAnimation.NONE) 0L else duration(c.context, true)
        when (kind) {
            IamAnimation.NONE -> Unit
            IamAnimation.FADE -> {
                c.alpha = 0f
                c.animate().alpha(1f).setDuration(ms).setInterpolator(DecelerateInterpolator()).start()
            }
            IamAnimation.SLIDE -> if (scalesInsteadOfSliding) {
                c.alpha = 0f
                c.scaleX = MODAL_START_SCALE
                c.scaleY = MODAL_START_SCALE
                c.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(ms).setInterpolator(DecelerateInterpolator()).start()
            } else {
                c.post {
                    if (root != null && !dismissing) slideIn(c, slideDistance(c), ms)
                }
            }
        }
        // The backdrop fades in under the card, whatever the card does.
        if (backdrop != null && kind != IamAnimation.NONE) {
            root?.alpha = 0f
            root?.animate()?.alpha(1f)?.setDuration(ms)?.start()
        }
        return ms
    }

    /**
     * Moves only the drawing of the card, not the card, and draws the card into its own layer
     * meanwhile. A WebView that starts off screen plans its drawing memory for that and can stay
     * there: a rich page then shows with parts missing ("tile memory limits exceeded"). This way
     * it never sees itself off screen.
     */
    private fun slideIn(c: CardLayout, fromPx: Float, ms: Long) {
        val r = root ?: return
        r.cardShiftY = fromPx
        c.setLayerType(View.LAYER_TYPE_HARDWARE, null)
        slideAnimator = ValueAnimator.ofFloat(fromPx, 0f).apply {
            duration = ms
            interpolator = DecelerateInterpolator()
            addUpdateListener { r.cardShiftY = it.animatedValue as Float }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) { c.setLayerType(View.LAYER_TYPE_NONE, null) }
            })
            start()
        }
    }

    private fun animateOut(c: CardLayout, end: () -> Unit) {
        // Closed while still sliding in: leave from where it is.
        slideAnimator?.cancel()
        slideAnimator = null
        root?.let { c.translationY += it.cardShiftY; it.cardShiftY = 0f }
        val kind = animationKind(c.context)
        if (kind == IamAnimation.NONE) return end()
        val ms = duration(c.context, false)
        val anim = c.animate().setDuration(ms).setInterpolator(AccelerateInterpolator())
        when {
            kind == IamAnimation.FADE -> anim.alpha(0f)
            scalesInsteadOfSliding -> anim.alpha(0f).scaleX(MODAL_START_SCALE).scaleY(MODAL_START_SCALE)
            else -> anim.translationY(slideDistance(c))
        }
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
        /** How far from its place the card is drawn, see [slideIn]. */
        var cardShiftY = 0f
            set(value) {
                if (field == value) return
                field = value
                invalidate()
            }

        override fun drawChild(canvas: Canvas, child: View, drawingTime: Long): Boolean {
            if (cardShiftY == 0f) return super.drawChild(canvas, child, drawingTime)
            val saved = canvas.save()
            canvas.translate(0f, cardShiftY)
            return super.drawChild(canvas, child, drawingTime).also { canvas.restoreToCount(saved) }
        }

        override fun onConfigurationChanged(newConfig: Configuration?) {
            super.onConfigurationChanged(newConfig)
            post {
                layoutCard()
                if (revealed && !dismissing) listener.onEnvironmentChanged(environment())
            }
        }

        // The card is sized from this view's size, which is still the old one when the
        // configuration changes (rotation) or the overlay moves to a recreated Activity: size it
        // again once the new size is laid out.
        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            if (oldw == 0 && oldh == 0) return
            post {
                if (root !== this || dismissing) return@post
                layoutCard()
                if (revealed) listener.onEnvironmentChanged(environment())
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
                    // A page taller than the banner scrolls first: the drag dismisses only
                    // once the page is at its end in the swipe's direction.
                    val pageCanScroll = content.canScrollVertically(if (layout == IamLayout.BANNER_TOP) 1 else -1)
                    if (dy > touchSlop && !pageCanScroll) { dragging = true; parent?.requestDisallowInterceptTouchEvent(true) }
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

    /** System bars and cutout; the keyboard counts at the bottom where it is taller. */
    private fun insetsOf(windowInsets: WindowInsetsCompat): Insets {
        val bars = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
        val ime = windowInsets.getInsets(WindowInsetsCompat.Type.ime())
        return Insets(bars.left, bars.top, bars.right, max(bars.bottom, ime.bottom))
    }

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
        const val RESIZE_MS = 150L
        const val MODAL_START_SCALE = 0.92f
        const val BANNER_MARGIN_DP = 12
        const val BANNER_MAX_WIDTH_DP = 600
        const val BANNER_MAX_HEIGHT_FRACTION = 0.4f
        const val MODAL_MARGIN_DP = 24
        const val MODAL_MAX_WIDTH_DP = 480
        const val MODAL_MAX_HEIGHT_FRACTION = 0.85f
        const val SWIPE_FRACTION = 0.3f
        val DEFAULT_DIM = Color.argb(0x80, 0, 0, 0)

        /**
         * [env] with the safe area a FULL_SCREEN page must pad by, read from [activity]'s window
         * now: what `init` carries, so the page lays out right from the first paint. Other
         * layouts sit inside the safe area already and get zeros.
         */
        fun withSafeArea(env: IamRenderEnvironment, activity: Activity, layout: IamLayout): IamRenderEnvironment {
            if (layout != IamLayout.FULL_SCREEN) return env
            val wi = activity.window?.decorView?.let(ViewCompat::getRootWindowInsets) ?: return env
            val bars = wi.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val d = activity.resources.displayMetrics.density
            return env.copy(
                safeTopDp = (bars.top / d).roundToInt(), safeRightDp = (bars.right / d).roundToInt(),
                safeBottomDp = (bars.bottom / d).roundToInt(), safeLeftDp = (bars.left / d).roundToInt()
            )
        }
    }
}

/** One way of catching the back button while a message shows; removed when it closes or moves. */
internal fun interface BackRegistration {
    fun unregister()

    companion object {
        private val hasComponentActivity: Boolean by lazy {
            runCatching { Class.forName("androidx.activity.ComponentActivity") }.isSuccess
        }

        /**
         * [views]: the overlay root first, then the content (the WebView holds focus once touched).
         * [blocking]: the message covers the screen, so the host has no use for focus under it.
         */
        fun register(activity: Activity, views: List<View>, blocking: Boolean, onBack: () -> Unit): BackRegistration {
            if (hasComponentActivity) AndroidxBack.register(activity, onBack)?.let { return it }
            return platform(activity, views, blocking, onBack)
        }

        /** Android 13+ predictive back for apps that opted in, plus the BACK key for the rest. */
        private fun platform(activity: Activity, views: List<View>, blocking: Boolean, onBack: () -> Unit): BackRegistration {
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
            val withoutFocus = catchKeysWithoutFocus(views, blocking, keys)
            return BackRegistration {
                views.forEach { it.setOnKeyListener(null) }
                withoutFocus?.unregister()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    (invoked as? OnBackInvokedCallback)?.let { cb ->
                        runCatching { activity.onBackInvokedDispatcher.unregisterOnBackInvokedCallback(cb) }
                    }
                }
            }
        }

        /**
         * Key listeners only hear the focused view, and the host can take focus at any time (a
         * `fullScroll()`, a new screen with a text field): BACK then closed the host's screen
         * under the message. Android 9+ offers unused keys to every view before the Activity.
         * Below that, a [blocking] message takes focus back; a banner leaves it with the host.
         */
        private fun catchKeysWithoutFocus(views: List<View>, blocking: Boolean, keys: View.OnKeyListener): BackRegistration? {
            val root = views.first()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val unhandled = View.OnUnhandledKeyEventListener { view, event -> keys.onKey(view, event.keyCode, event) }
                root.addOnUnhandledKeyEventListener(unhandled)
                return BackRegistration { root.removeOnUnhandledKeyEventListener(unhandled) }
            }
            if (!blocking) return null
            var left = MAX_FOCUS_RECLAIMS
            val reclaim = Runnable { if (!root.hasFocus() && left-- > 0) views.last().requestFocus() }
            val focus = ViewTreeObserver.OnGlobalFocusChangeListener { _, _ -> if (!root.hasFocus()) root.post(reclaim) }
            // The host's decor view: its observer outlives the overlay's own.
            val observed = root.rootView
            observed.viewTreeObserver.addOnGlobalFocusChangeListener(focus)
            return BackRegistration {
                root.removeCallbacks(reclaim)
                observed.viewTreeObserver.removeOnGlobalFocusChangeListener(focus)
            }
        }

        /** Ends a tug-of-war with a host that insists on focus. */
        private const val MAX_FOCUS_RECLAIMS = 20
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
