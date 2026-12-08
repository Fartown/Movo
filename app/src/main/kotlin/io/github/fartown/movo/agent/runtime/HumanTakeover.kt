package io.github.fartown.movo.agent.runtime

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 人接管（规范 8.1「人接管」，定稿 27）：Agent 在别的 App 里操作时你一碰屏幕，Movo 就停手。
 * 常驻通知据 [notice] 写「已停手，你来操作」（只拉了通知栏时正文不同）；为 null 时不是因为你碰屏幕而停的。
 */
internal object HumanTakeover {
    private val current = MutableStateFlow<PauseReason?>(null)
    val notice: StateFlow<PauseReason?> = current.asStateFlow()

    fun publish(reason: PauseReason?) {
        current.value = reason?.takeIf { it.byTouch }
    }
}

/**
 * 你碰屏幕之后怎么停、什么时候自动接着做（纯逻辑，时间由调用方传入，便于单测）：
 * - 别处被按下（Agent 自己按的已排除）且在 [armed] 时停手，先记 [PauseReason.TOUCH]；
 * - 停手后 [SHADE_WINDOW_MS] 内通知栏 / 控制中心铺了出来：只是拉下来看一眼（[PauseReason.SHADE]），
 *   系统界面开着时的按下都算在系统界面上；
 * - 收起后等 [SETTLE_MS]：前台还是停手时那个 App、那个窗口，期间也没再碰屏幕，就自动接着做；否则算你在操作；
 * - 没拉通知栏：[SHADE_WINDOW_MS] 到了确认你在操作（[PauseReason.TAKEOVER]，这时才插「你在操作」）。
 */
internal class TakeoverTracker {
    enum class Phase { IDLE, TOUCH, SHADE, SHADE_CLOSED, TAKEOVER }

    /** 停手时的前台：包名 + 无障碍窗口 id。 */
    data class Foreground(val packageName: String?, val windowId: Int)

    sealed interface Step {
        /** 停手（暂停），原因 [reason]。 */
        data class Stop(val reason: PauseReason) : Step

        /** 还停着，原因变了。 */
        data class Reason(val reason: PauseReason) : Step

        /** 系统界面收起了：[SETTLE_MS] 后调 [onSettleDue]。 */
        data object Settle : Step

        /** 只看了一眼通知栏、回到原来的页面：自动接着做（不先看屏幕）。 */
        data object AutoResume : Step
    }

    var phase: Phase = Phase.IDLE
        private set
    private var startedAt = 0L
    private var foreground: Foreground? = null

    /** 别处被按下（已排除 Agent 自己按的）。 */
    fun onHumanTouch(now: Long, armed: Boolean, shadeOpen: Boolean, foregroundNow: Foreground?): Step? = when (phase) {
        Phase.IDLE -> if (!armed) {
            null
        } else {
            startedAt = now
            foreground = foregroundNow
            // 系统界面本来就开着（Agent 照常在下面操作）：按在系统界面上。
            phase = if (shadeOpen) Phase.SHADE else Phase.TOUCH
            Step.Stop(if (shadeOpen) PauseReason.SHADE else PauseReason.TOUCH)
        }
        Phase.SHADE -> if (shadeOpen) null else takeover()
        Phase.SHADE_CLOSED -> takeover()
        Phase.TOUCH, Phase.TAKEOVER -> null
    }

    /** 通知栏、控制中心这类系统界面铺开 / 收起（[io.github.fartown.movo.agent.accessibility.SystemSurfacePolicy]）。 */
    fun onShade(open: Boolean, now: Long): Step? = when {
        phase == Phase.TOUCH && open && now - startedAt <= SHADE_WINDOW_MS -> {
            phase = Phase.SHADE
            Step.Reason(PauseReason.SHADE)
        }
        phase == Phase.SHADE && !open -> {
            phase = Phase.SHADE_CLOSED
            Step.Settle
        }
        phase == Phase.SHADE_CLOSED && open -> {
            phase = Phase.SHADE
            null
        }
        else -> null
    }

    /** 停手后 [SHADE_WINDOW_MS]：没拉通知栏，确认你在操作。 */
    fun onConfirmDue(): Step? = if (phase == Phase.TOUCH) takeover() else null

    /** 系统界面收起 [SETTLE_MS] 后：还在原来的页面就自动继续。 */
    fun onSettleDue(foregroundNow: Foreground?): Step? {
        if (phase != Phase.SHADE_CLOSED) return null
        return if (foregroundNow != null && foregroundNow == foreground) {
            reset()
            Step.AutoResume
        } else {
            takeover()
        }
    }

    /** 交回、结束、或换成别的原因暂停时。 */
    fun reset() {
        phase = Phase.IDLE
        foreground = null
    }

    private fun takeover(): Step {
        phase = Phase.TAKEOVER
        return Step.Reason(PauseReason.TAKEOVER)
    }

    companion object {
        /** 停手后这么久内拉下了系统界面，就算「只是拉通知栏」。 */
        const val SHADE_WINDOW_MS = 1_000L

        /** 系统界面收起后等窗口稳定再看前台。 */
        const val SETTLE_MS = 300L

        /** 停手后这么久还没拉通知栏才弹「已停手，你来操作」（拉通知栏时球已藏起，免得提示闪一下）。 */
        const val HINT_DELAY_MS = 250L

        /** 提示停留多久后缩回球里。 */
        const val HINT_HOLD_MS = 2_000L
    }
}
