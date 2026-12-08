package io.github.fartown.movo.agent.runtime

import io.github.fartown.movo.agent.device.AgentTouchInjection
import io.github.fartown.movo.agent.overlay.AgentOverlayPhase
import io.github.fartown.movo.agent.overlay.AgentOverlayState
import io.github.fartown.movo.agent.overlay.applyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 人接管（定稿 27）：你碰屏幕之后怎么停、什么时候自动接着做。 */
class TakeoverTrackerTest {
    private val app = TakeoverTracker.Foreground("com.sankuai.meituan", 42)

    @Test
    fun touchInAnotherAppStopsAndIsConfirmedAsTakeover() {
        val tracker = TakeoverTracker()
        assertEquals(TakeoverTracker.Step.Stop(PauseReason.TOUCH), tracker.onHumanTouch(0, armed = true, shadeOpen = false, foregroundNow = app))
        // 停着时再碰不重复停。
        assertNull(tracker.onHumanTouch(100, armed = true, shadeOpen = false, foregroundNow = app))
        assertEquals(TakeoverTracker.Step.Reason(PauseReason.TAKEOVER), tracker.onConfirmDue())
        assertNull(tracker.onConfirmDue())
    }

    @Test
    fun notArmedDoesNothing() {
        val tracker = TakeoverTracker()
        assertNull(tracker.onHumanTouch(0, armed = false, shadeOpen = false, foregroundNow = app))
        assertEquals(TakeoverTracker.Phase.IDLE, tracker.phase)
    }

    @Test
    fun pullingTheShadeAndClosingItOnTheSamePageResumesByItself() {
        val tracker = TakeoverTracker()
        tracker.onHumanTouch(0, armed = true, shadeOpen = false, foregroundNow = app)
        assertEquals(TakeoverTracker.Step.Reason(PauseReason.SHADE), tracker.onShade(open = true, now = 400))
        // 通知栏开着时的按下算在通知栏上。
        assertNull(tracker.onHumanTouch(900, armed = false, shadeOpen = true, foregroundNow = null))
        assertNull(tracker.onConfirmDue())
        assertEquals(TakeoverTracker.Step.Settle, tracker.onShade(open = false, now = 3_000))
        assertEquals(TakeoverTracker.Step.AutoResume, tracker.onSettleDue(app))
        assertEquals(TakeoverTracker.Phase.IDLE, tracker.phase)
    }

    @Test
    fun openingANotificationIntoAnotherAppWaitsForYou() {
        val tracker = TakeoverTracker()
        tracker.onHumanTouch(0, armed = true, shadeOpen = false, foregroundNow = app)
        tracker.onShade(open = true, now = 300)
        tracker.onShade(open = false, now = 2_000)
        val other = TakeoverTracker.Foreground("com.tencent.mm", 7)
        assertEquals(TakeoverTracker.Step.Reason(PauseReason.TAKEOVER), tracker.onSettleDue(other))
    }

    @Test
    fun touchingTheAppRightAfterClosingTheShadeWaitsForYou() {
        val tracker = TakeoverTracker()
        tracker.onHumanTouch(0, armed = true, shadeOpen = false, foregroundNow = app)
        tracker.onShade(open = true, now = 300)
        tracker.onShade(open = false, now = 2_000)
        assertEquals(
            TakeoverTracker.Step.Reason(PauseReason.TAKEOVER),
            tracker.onHumanTouch(2_100, armed = false, shadeOpen = false, foregroundNow = app),
        )
        assertNull(tracker.onSettleDue(app))
    }

    @Test
    fun shadeAfterTheWindowIsNotAGlance() {
        val tracker = TakeoverTracker()
        tracker.onHumanTouch(0, armed = true, shadeOpen = false, foregroundNow = app)
        assertNull(tracker.onShade(open = true, now = TakeoverTracker.SHADE_WINDOW_MS + 1))
        assertEquals(TakeoverTracker.Step.Reason(PauseReason.TAKEOVER), tracker.onConfirmDue())
    }

    @Test
    fun touchWhileTheShadeIsAlreadyOpenIsAGlance() {
        val tracker = TakeoverTracker()
        assertEquals(TakeoverTracker.Step.Stop(PauseReason.SHADE), tracker.onHumanTouch(0, armed = true, shadeOpen = true, foregroundNow = app))
    }

    @Test
    fun agentTouchesAreRecognisedByFlagAndInjectionWindows() {
        var now = 10_000L
        val previous = AgentTouchInjection.clock
        AgentTouchInjection.clock = { now }
        try {
            val a11y = AgentTouchInjection.FLAG_IS_ACCESSIBILITY_EVENT
            // 带无障碍标志的不是人手；不带标志、不在任何注入期间的是人手。
            assertTrue(AgentTouchInjection.isAgentTouch(a11y, now))
            assertFalse(AgentTouchInjection.isAgentTouch(0, now))
            AgentTouchInjection.during {
                assertTrue(AgentTouchInjection.active)
                // 手势期间不带标志的是人手打断了注入。
                assertFalse(AgentTouchInjection.isAgentTouch(0, now))
            }
            // 节点操作（HyperOS 点击会模拟一次不带标志的按下）：期间与结束后一小段都算 Agent，按事件自己的时刻判断。
            now = 20_000L
            AgentTouchInjection.during(AgentTouchInjection.Kind.NODE_ACTION) {
                assertFalse(AgentTouchInjection.active)
                assertTrue(AgentTouchInjection.isAgentTouch(0, now))
                now = 20_300L
            }
            now = 21_000L
            assertTrue(AgentTouchInjection.isAgentTouch(0, 20_080L))
            assertTrue(AgentTouchInjection.isAgentTouch(0, 20_300L + AgentTouchInjection.UNTAGGED_GRACE_MS))
            assertFalse(AgentTouchInjection.isAgentTouch(0, 20_300L + AgentTouchInjection.UNTAGGED_GRACE_MS + 1))
            assertFalse(AgentTouchInjection.isAgentTouch(0, 19_999L))
            // Root input 同样不带标志。
            now = 30_000L
            AgentTouchInjection.during(AgentTouchInjection.Kind.ROOT) {
                assertTrue(AgentTouchInjection.active)
                assertTrue(AgentTouchInjection.isAgentTouch(0, now))
            }
        } finally {
            AgentTouchInjection.clock = previous
        }
    }

    @Test
    fun overlayShowsStoppedForYouAndAYouAreOperatingRow() {
        val running = AgentOverlayState()
            .applyEvent(AgentEvent.ToolStarted(round = 1, toolCallId = "t1", name = "tap", argsPreview = "点击「冰」"))
            .applyEvent(AgentEvent.ToolFinished(round = 1, toolCallId = "t1", name = "tap", resultSummary = "", imageCount = 0, imageBytes = 0, success = true))
        val touched = running.applyEvent(AgentEvent.RunPaused(PauseReason.TOUCH))
        assertEquals(AgentOverlayPhase.PAUSED, touched.phase)
        assertEquals(PauseReason.TOUCH, touched.pauseReason)
        assertEquals(1, touched.steps.size)

        val takeover = touched.applyEvent(AgentEvent.RunPaused(PauseReason.TAKEOVER))
        assertEquals(2, takeover.steps.size)
        assertTrue(takeover.steps.last().takeover)
        assertNull(takeover.steps.last().takeoverMs)
        assertEquals(1, takeover.toolStepCount)
        // 再确认一次不重复插。
        assertEquals(2, takeover.applyEvent(AgentEvent.RunPaused(PauseReason.TAKEOVER)).steps.size)

        val resumed = takeover.applyEvent(AgentEvent.RunResumed(handBack = true, takeoverMs = 8_000))
        assertEquals(AgentOverlayPhase.RUNNING, resumed.phase)
        assertNull(resumed.pauseReason)
        assertEquals(8_000L, resumed.steps.last().takeoverMs)
    }

    @Test
    fun notificationSaysStoppedForYouWhileATaskWaits() {
        val content = ExecutionNotificationContent.of(taskCount = 1, monitorCount = 0, takenOver = true)
        assertEquals(ExecutionNotificationContent.Mode.TAKEN_OVER, content.mode)
        assertEquals(ExecutionNotificationContent.Action.END_TASK, content.action)
        // 卡片等你作答优先。
        assertEquals(
            ExecutionNotificationContent.Mode.WAITING,
            ExecutionNotificationContent.of(taskCount = 1, monitorCount = 0, waiting = true, takenOver = true).mode,
        )
        HumanTakeover.publish(PauseReason.MANUAL)
        assertNull(HumanTakeover.notice.value)
        HumanTakeover.publish(PauseReason.SHADE)
        assertEquals(PauseReason.SHADE, HumanTakeover.notice.value)
        HumanTakeover.publish(null)
    }
}
