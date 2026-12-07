package com.appsonair.apppush.iam.container

import android.app.Activity
import android.graphics.drawable.ColorDrawable
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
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
    private val listener = object : IamContainerListener {
        override fun onDismissRequested(reason: IamDismissReason) { requests += reason }
        override fun onEnvironmentChanged(env: IamRenderEnvironment) {}
    }

    private fun activity(): Activity = Robolectric.buildActivity(Activity::class.java).setup().get()
    private fun decor(a: Activity) = a.window.decorView as ViewGroup
    private fun idle(ms: Long = 0) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    private fun container(layout: IamLayout, style: IamStyle = IamStyle(animation = IamAnimation.NONE, closeButton = false), content: View) =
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
    fun backButton_closesADismissibleMessage() {
        val a = activity()
        val content = View(a)
        val c = container(IamLayout.BANNER_BOTTOM, content = content)
        c.attach(a)
        c.reveal(80)
        content.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK))
        assertEquals(listOf(IamDismissReason.BACK_BUTTON), requests)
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
    fun closeButton_onlyWhenAsked_closesWithCloseButtonReason() {
        val a = activity()
        val plain = View(a)
        container(IamLayout.MODAL, content = plain).apply { attach(a); reveal(100) }
        assertEquals(1, cardOf(plain).childCount)

        val content = View(a)
        container(IamLayout.MODAL, IamStyle(closeButton = true, animation = IamAnimation.NONE), content).apply { attach(a); reveal(100) }
        val button = cardOf(content).getChildAt(1)
        assertEquals("Close", button.contentDescription)
        button.performClick()
        assertEquals(listOf(IamDismissReason.CLOSE_BUTTON), requests)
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
}
