package com.appsonair.apppush.iam.container

import android.app.Activity
import android.content.Context
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.os.Looper
import android.view.Gravity
import android.view.InputEvent
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import androidx.core.view.ViewCompat
import com.appsonair.apppush.iam.action.IamDismissReason
import com.appsonair.apppush.iam.model.IamAnimation
import com.appsonair.apppush.iam.model.IamLayout
import com.appsonair.apppush.iam.model.IamStyle
import com.appsonair.apppush.iam.render.IamRenderEnvironment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration
import kotlin.math.roundToInt

/** A7: the native frame around a message (§4.1, §8.8). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class IamContainerTest {

    private val requests = mutableListOf<IamDismissReason>()
    private val themes = mutableListOf<String>()
    private var screenReaderEntered = 0
    private val listener = object : IamContainerListener {
        override fun onDismissRequested(reason: IamDismissReason) { requests += reason }
        override fun onEnvironmentChanged(env: IamRenderEnvironment) { themes += env.theme }
        override fun onScreenReaderEntered() { screenReaderEntered++ }
    }

    private fun activity(): Activity = Robolectric.buildActivity(Activity::class.java).setup().get()
    private fun decor(a: Activity) = a.window.decorView as ViewGroup
    private fun idle(ms: Long = 0) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    private fun container(layout: IamLayout, style: IamStyle = IamStyle(animation = IamAnimation.NONE), content: View) =
        IamContainer(layout, style, content, listener)

    private fun rootOf(content: View) = (content.parent as ViewGroup).parent as FrameLayout
    private fun cardOf(content: View) = content.parent as FrameLayout

    @Test
    fun attach_addsAnInvisibleOverlay_thatLetsTouchesThrough() {
        val a = activity()
        val content = View(a)
        container(IamLayout.MODAL, content = content).attach(a)
        val root = rootOf(content)
        assertSame(decor(a), root.parent)
        assertEquals(0f, content.alpha)
        assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS, content.importantForAccessibility)
        assertFalse(root.isClickable)
    }

    @Test
    fun modal_revealsAtThePageHeight_overADimBackdrop_andHidesTheHostFromTalkBack() {
        val a = activity()
        val content = View(a)
        val host = decor(a).getChildAt(0)
        val c = container(IamLayout.MODAL, content = content)
        c.attach(a)
        c.reveal(120)
        val d = a.resources.displayMetrics.density
        assertEquals((120 * d).roundToInt(), cardOf(content).layoutParams.height)
        assertEquals(Gravity.CENTER, (cardOf(content).layoutParams as FrameLayout.LayoutParams).gravity)
        assertEquals(1f, content.alpha)
        val root = rootOf(content)
        assertTrue(root.isClickable)
        assertEquals(IamContainer.DEFAULT_DIM, (root.background as ColorDrawable).color)
        assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS, host.importantForAccessibility)

        root.performClick()
        assertEquals(listOf(IamDismissReason.BACKDROP), requests)

        var ended = false
        c.dismiss { ended = true }
        assertTrue(ended)
        assertNull(root.parent)
        assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_AUTO, host.importantForAccessibility)
    }

    @Test
    fun modal_resizesTheCard_whenTheOverlayChangesSize() {
        // Found on a device: after rotation the card kept the old orientation's width, because it
        // was sized before the overlay had its new size.
        val a = activity()
        val content = View(a)
        val c = container(IamLayout.MODAL, content = content)
        c.attach(a)
        c.reveal(120)
        idle()
        val root = rootOf(content)
        val d = a.resources.displayMetrics.density
        val margins = (2 * IamContainer.MODAL_MARGIN_DP * d).toInt()
        val maxW = (IamContainer.MODAL_MAX_WIDTH_DP * d).toInt()
        // A parent whose width the test sets stands in for the rotating window.
        val window = FrameLayout(a)
        decor(a).removeView(root)
        window.addView(root, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        decor(a).addView(window, FrameLayout.LayoutParams(maxW * 2, 600))
        idle()
        assertEquals(maxW, cardOf(content).layoutParams.width) // wide: the card is at its widest

        window.layoutParams = FrameLayout.LayoutParams(maxW / 2, 1200) // narrower than the card was
        idle()
        assertEquals(maxW / 2, root.width)
        assertEquals(maxW / 2 - margins, cardOf(content).layoutParams.width)
    }

    @Test
    fun modal_onPlainActivity_firstBackdropTapCounts_pageKeepsTheBackKey() {
        // Found on a device: the root stayed focusable in touch mode after the page took focus,
        // so the first backdrop tap only moved focus and never closed the message.
        val a = activity()
        val content = View(a).apply { isFocusableInTouchMode = true }
        val c = container(IamLayout.MODAL, content = content)
        c.attach(a)
        c.reveal(120)
        val root = rootOf(content)
        assertTrue(content.isFocused)
        assertFalse(root.isFocusableInTouchMode)

        content.dispatchKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_BACK))
        assertEquals(listOf(IamDismissReason.BACK_BUTTON), requests)
    }

    @Test
    fun modalNotDismissible_ignoresBackdropAndBack() {
        val a = activity()
        val content = View(a)
        val c = container(IamLayout.MODAL, IamStyle(dismissible = false, animation = IamAnimation.NONE), content)
        c.attach(a)
        c.reveal(100)
        rootOf(content).performClick()
        content.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK))
        assertTrue(requests.isEmpty())
    }

    @Test
    fun banner_isClampedTo40Percent_atTheTop_andNeverBlocksTheScreen() {
        val a = activity()
        val content = View(a)
        val c = container(IamLayout.BANNER_TOP, content = content)
        c.attach(a)
        c.reveal(100_000)
        val lp = cardOf(content).layoutParams as FrameLayout.LayoutParams
        assertEquals(Gravity.TOP or Gravity.CENTER_HORIZONTAL, lp.gravity)
        val d = a.resources.displayMetrics.density
        val screen = a.resources.configuration.screenHeightDp * d
        assertTrue("height ${lp.height} vs screen $screen", lp.height <= screen * 0.41f)
        assertFalse(rootOf(content).isClickable)
        assertNull(rootOf(content).background)
    }

    @Test
    fun banner_tallPageScrollsFirst_thenTheSwipeDismisses() {
        val a = activity()
        var canScroll = true
        val content = object : View(a) { override fun canScrollVertically(direction: Int) = direction < 0 && canScroll }
        val c = container(IamLayout.BANNER_BOTTOM, content = content)
        c.attach(a)
        c.reveal(80)
        val card = cardOf(content)
        fun drag(): Boolean {
            val t = android.os.SystemClock.uptimeMillis()
            card.onInterceptTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, 50f, 10f, 0))
            return card.onInterceptTouchEvent(MotionEvent.obtain(t, t + 50, MotionEvent.ACTION_MOVE, 50f, 200f, 0))
        }
        assertFalse(drag()) // the page is scrolled down: the drag scrolls it back up
        canScroll = false
        assertTrue(drag()) // at the top: the same drag swipes the banner away
    }

    @Test
    fun backButton_closesADismissibleMessage() {
        val a = activity()
        val content = View(a)
        val c = container(IamLayout.BANNER_BOTTOM, content = content)
        c.attach(a)
        c.reveal(80)
        content.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK))
        assertEquals(listOf(IamDismissReason.BACK_BUTTON), requests)
    }

    /** With window focus, which the system needs before it delivers keys. */
    private fun focusedActivity(): Activity =
        Robolectric.buildActivity(Activity::class.java).setup().windowFocusChanged(true).get().also { idle() }

    /**
     * Back as the system sends it: through the window's ViewRootImpl, whose first steps decide
     * who is offered an unused key. The Activity closes when nothing uses it.
     */
    private fun pressBack(a: Activity) {
        val viewRoot = View::class.java.getMethod("getViewRootImpl").invoke(decor(a))!!
        val dispatch = viewRoot.javaClass.getMethod("dispatchInputEvent", InputEvent::class.java)
        for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
            dispatch.invoke(viewRoot, KeyEvent(action, KeyEvent.KEYCODE_BACK))
            idle()
        }
    }

    /** What a host does by scrolling with `fullScroll()` or opening a screen with a text field. */
    private fun hostTakesFocus(a: Activity) {
        val field = View(a).apply { isFocusableInTouchMode = true }
        a.addContentView(field, ViewGroup.LayoutParams(50, 50))
        idle()
        assertTrue("the host could not take focus", field.requestFocus())
        idle()
    }

    private fun backAfterTheHostTookFocus(layout: IamLayout, dismissible: Boolean = true): Activity {
        requests.clear()
        val a = focusedActivity()
        val content = View(a).apply { isFocusableInTouchMode = true }
        val c = container(layout, IamStyle(dismissible = dismissible, animation = IamAnimation.NONE), content)
        c.attach(a)
        c.reveal(80)
        hostTakesFocus(a)
        pressBack(a)
        return a
    }

    @Test
    @Config(sdk = [24, 29])
    fun back_closesABlockingMessage_evenWhenTheHostTookFocus() {
        for (layout in listOf(IamLayout.MODAL, IamLayout.FULL_SCREEN)) {
            val a = backAfterTheHostTookFocus(layout)
            assertFalse("$layout: the host got back", a.isFinishing)
            assertEquals(listOf(IamDismissReason.BACK_BUTTON), requests)
        }
    }

    @Test
    @Config(sdk = [24, 29])
    fun back_isSwallowedByAMessageThatCannotBeDismissed_evenWhenTheHostTookFocus() {
        val a = backAfterTheHostTookFocus(IamLayout.MODAL, dismissible = false)
        assertFalse("the host got back", a.isFinishing)
        assertTrue(requests.isEmpty())
    }

    @Test
    @Config(sdk = [29])
    fun back_closesABanner_evenWhenTheHostTookFocus() {
        val a = backAfterTheHostTookFocus(IamLayout.BANNER_TOP)
        assertFalse("the host got back", a.isFinishing)
        assertEquals(listOf(IamDismissReason.BACK_BUTTON), requests)
    }

    @Test
    @Config(sdk = [24, 29])
    fun back_goesToTheHostAgain_onceTheMessageIsGone() {
        val a = focusedActivity()
        val c = container(IamLayout.MODAL, content = View(a).apply { isFocusableInTouchMode = true })
        c.attach(a)
        c.reveal(80)
        c.dismiss {}
        idle(1_000)
        hostTakesFocus(a)
        pressBack(a)
        assertTrue(requests.isEmpty())
        assertTrue(a.isFinishing)
    }

    /** Records the screen reader actions the page's view is asked to perform. */
    private class PageView(context: Context) : View(context) {
        val actions = mutableListOf<Int>()
        var screenReaderOn = true
        override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean { actions += action; return screenReaderOn }
    }

    private fun reveal(layout: IamLayout): Pair<IamContainer, PageView> {
        val a = activity()
        val content = PageView(a)
        val c = container(layout, content = content)
        c.attach(a)
        assertNull("announced before it shows", ViewCompat.getAccessibilityPaneTitle(rootOf(content)))
        assertTrue(content.actions.isEmpty())
        c.reveal(80)
        idle()
        return c to content
    }

    @Test
    fun screenReader_hearsEveryMessage_andIsMovedIntoABlockingOne() {
        for (layout in IamLayout.values()) {
            screenReaderEntered = 0
            val (_, content) = reveal(layout)
            assertEquals("In-app message", ViewCompat.getAccessibilityPaneTitle(rootOf(content)))
            val blocking = layout == IamLayout.MODAL || layout == IamLayout.FULL_SCREEN
            val expected = if (blocking) listOf(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS) else emptyList()
            assertEquals("$layout", expected, content.actions)
            assertEquals("$layout: starts at the title", expected.size, screenReaderEntered)
        }
    }

    @Test
    fun noScreenReader_leavesThePageFocusAlone() {
        val a = activity()
        val content = PageView(a).apply { screenReaderOn = false }
        val c = container(IamLayout.MODAL, content = content)
        c.attach(a)
        c.reveal(80)
        idle()
        assertEquals(0, screenReaderEntered)
    }

    @Test
    fun screenReader_getsThePageFocusBack_whenTheHostTookIt() {
        val a = activity()
        val content = PageView(a).apply { isFocusableInTouchMode = true }
        val c = container(IamLayout.MODAL, IamStyle(animation = IamAnimation.FADE), content)
        c.attach(a)
        c.reveal(80)
        val field = View(a).apply { isFocusableInTouchMode = true }
        a.addContentView(field, ViewGroup.LayoutParams(50, 50))
        assertTrue(field.requestFocus())
        idle(1_000) // the in-animation ends
        assertEquals(1, screenReaderEntered)
        assertTrue(content.isFocused)
    }

    @Test
    fun screenReader_followsAModalToTheNextActivity() {
        val (c, content) = reveal(IamLayout.MODAL)
        content.actions.clear()
        c.moveTo(activity())
        assertEquals(listOf(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS), content.actions)
    }

    @Test
    fun autoDismiss_countsOnlyWhileInTheForeground() {
        val a = activity()
        val c = container(IamLayout.BANNER_TOP, IamStyle(autoDismissSeconds = 5, animation = IamAnimation.NONE), View(a))
        c.attach(a)
        c.reveal(80)
        idle(4_000)
        c.setForeground(false)
        idle(60_000)
        assertTrue(requests.isEmpty())
        c.setForeground(true)
        idle(900)
        assertTrue(requests.isEmpty())
        idle(200)
        assertEquals(listOf(IamDismissReason.AUTO), requests)
    }

    @Test
    fun noAutoDismiss_beforeReveal() {
        val a = activity()
        val c = container(IamLayout.MODAL, IamStyle(autoDismissSeconds = 1), View(a))
        c.attach(a)
        idle(10_000)
        assertTrue(requests.isEmpty())
    }

    @Test
    fun moveTo_followsTheUserToTheNextActivity_withTheSameContent() {
        val first = activity()
        val second = activity()
        val content = View(first)
        val c = container(IamLayout.MODAL, content = content)
        c.attach(first)
        c.reveal(100)
        val root = rootOf(content)
        c.moveTo(second)
        assertSame(decor(second), root.parent)
        assertSame(second, c.attachedActivity)
        assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_AUTO, decor(first).getChildAt(0).importantForAccessibility)
        assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS, decor(second).getChildAt(0).importantForAccessibility)
    }

    @Test
    fun darkModeThatRecreatesTheActivity_tellsTheOpenPage() {
        val light = activity()
        val content = View(light)
        val c = container(IamLayout.BANNER_BOTTOM, content = content)
        c.attach(light)
        c.reveal(100)
        themes.clear()

        RuntimeEnvironment.setQualifiers("+night")
        c.moveTo(activity())
        assertEquals("dark", themes.last())

        RuntimeEnvironment.setQualifiers("+notnight")
        c.moveTo(activity())
        assertEquals("light", themes.last())
    }

    @Test
    fun animatedDismiss_endsOnce_afterTheAnimation() {
        val a = activity()
        val content = View(a)
        val c = container(IamLayout.MODAL, IamStyle(animation = IamAnimation.FADE), content)
        c.attach(a)
        c.reveal(100)
        idle(1_000)
        var ended = 0
        c.dismiss { ended++ }
        c.dismiss { ended++ }
        idle(1_000)
        assertEquals(1, ended)
        assertFalse(c.isAttached)
    }

    @Test
    fun modal_isAtMost480dpWide_and85PercentHigh() {
        val a = activity()
        val content = View(a)
        val c = container(IamLayout.MODAL, content = content)
        c.attach(a)
        c.reveal(100_000)
        val d = a.resources.displayMetrics.density
        val lp = cardOf(content).layoutParams
        assertTrue(lp.width <= (480 * d).roundToInt())
        assertTrue(lp.height <= a.resources.configuration.screenHeightDp * d * 0.86f)
    }

    @Test
    fun noNativeCloseButton_thePageDrawsIt() {
        val a = activity()
        val content = View(a)
        container(IamLayout.MODAL, content = content).apply { attach(a); reveal(100) }
        assertEquals(1, cardOf(content).childCount)
    }

    @Test
    fun fullScreen_givesThePageTheWholeScreen() {
        val a = activity()
        val content = View(a)
        val c = container(IamLayout.FULL_SCREEN, content = content)
        c.attach(a)
        c.reveal(10)
        assertEquals(ViewGroup.LayoutParams.MATCH_PARENT, cardOf(content).layoutParams.height)
        assertEquals(ViewGroup.LayoutParams.MATCH_PARENT, cardOf(content).layoutParams.width)
    }

    @Test
    fun resize_animatesToTheNewClampedHeight_over150ms() {
        val a = activity()
        val content = View(a)
        val c = container(IamLayout.MODAL, content = content)
        c.attach(a)
        c.reveal(100)
        val d = a.resources.displayMetrics.density
        c.resize(200)
        // Not there at once …
        assertTrue(cardOf(content).layoutParams.height < (200 * d).roundToInt())
        idle(IamContainer.RESIZE_MS + 50)
        // … but there once the animation ran.
        assertEquals((200 * d).roundToInt(), cardOf(content).layoutParams.height)
    }

    @Test
    fun modalSlide_scalesFrom092WithAFade() {
        val a = activity()
        val content = View(a)
        val c = container(IamLayout.MODAL, IamStyle(animation = IamAnimation.SLIDE), content)
        c.attach(a)
        c.reveal(100)
        val card = cardOf(content)
        assertEquals(IamContainer.MODAL_START_SCALE, card.scaleX)
        assertEquals(0f, card.alpha)
        assertEquals(0f, card.translationY)
        idle(1_000)
        assertEquals(1f, card.scaleX)
        assertEquals(1f, card.alpha)
    }

    @Test
    fun bannerSlide_neverMovesTheWebViewOffScreen_andDrawsItInALayerMeanwhile() {
        val a = activity()
        val content = View(a)
        val c = container(IamLayout.BANNER_BOTTOM, IamStyle(animation = IamAnimation.SLIDE), content)
        c.attach(a)
        c.reveal(200)
        val card = cardOf(content)
        var layered = false
        // One step at a time through the whole slide.
        repeat(60) {
            shadowOf(Looper.getMainLooper()).runOneTask()
            layered = layered || card.layerType == View.LAYER_TYPE_HARDWARE
            assertEquals(0f, card.translationY)
        }
        assertTrue(layered)
        idle(1_000)
        assertEquals(0f, card.translationY)
        assertEquals(View.LAYER_TYPE_NONE, card.layerType)
    }

    @Test
    fun autoDismiss_startsWhenTheInAnimationEnds() {
        val a = activity()
        val c = container(IamLayout.BANNER_TOP, IamStyle(autoDismissSeconds = 1, animation = IamAnimation.FADE), View(a))
        c.attach(a)
        c.reveal(80)
        idle(1_000) // in-animation (250 ms) + 750 ms: not yet 1 s since it ended
        assertTrue(requests.isEmpty())
        idle(300)
        assertEquals(listOf(IamDismissReason.AUTO), requests)
    }
}
