package me.rerere.rikkahub.ui.pages

import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.rerere.rikkahub.service.heartbeatCallCard
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CallBannerInteractionTest {
    @Test
    fun blankTapAndUpwardSwipeDoNotConsumeTheCallActions() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            var declined = 0
            var answered = 0
            val banner = heartbeatCallCard(
                instrumentation.targetContext,
                "Assistant",
                expanded = false,
                reason = "Example call",
                onDecline = { declined++ },
                onAnswer = { answered++ },
            )
            banner.measure(
                View.MeasureSpec.makeMeasureSpec(900, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            )
            banner.layout(0, 0, banner.measuredWidth, banner.measuredHeight)
            val downAt = SystemClock.uptimeMillis()
            fun touch(action: Int, y: Float) {
                val event = MotionEvent.obtain(downAt, SystemClock.uptimeMillis(), action, 1f, y, 0)
                try {
                    banner.dispatchTouchEvent(event)
                } finally {
                    event.recycle()
                }
            }
            touch(MotionEvent.ACTION_DOWN, 1f)
            touch(MotionEvent.ACTION_UP, 1f)
            touch(MotionEvent.ACTION_DOWN, 40f)
            touch(MotionEvent.ACTION_MOVE, 5f)
            touch(MotionEvent.ACTION_UP, -30f)

            assertEquals(0, declined)
            assertEquals(0, answered)
            val actions = banner.getChildAt(1) as ViewGroup
            (actions.getChildAt(0) as Button).performClick()
            (actions.getChildAt(1) as Button).performClick()
            assertEquals(1, declined)
            assertEquals(1, answered)
        }
    }
}
