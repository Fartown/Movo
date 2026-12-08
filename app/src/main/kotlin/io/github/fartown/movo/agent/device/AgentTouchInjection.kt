package io.github.fartown.movo.agent.device

import java.util.concurrent.atomic.AtomicInteger

/**
 * Agent 往屏幕上注入触摸（无障碍手势、Root `input`），或做可能被系统变成触摸的无障碍操作。
 * - 按下前先让 Movo 自己挡在那个点上的展开卡、悬浮球让开（[overlayYield]），免得这一下被它们收走、或按到卡片上的按钮；
 * - 执行期间标记为 Agent 注入（[active]），落在 Movo 浮层上的触摸据此认出不是用户的手指（规范 8.1）；
 * - 别处被按下时据此认出是不是 Agent 自己按的（[isAgentTouch]，人接管，定稿 27）。
 */
internal object AgentTouchInjection {
    /**
     * [GESTURE]：无障碍手势，系统发出的触摸带 [FLAG_IS_ACCESSIBILITY_EVENT]；
     * [ROOT]：Root `input`，不带标志；
     * [NODE_ACTION]：对节点的无障碍操作（点击、长按、滚动、聚焦、输入等）。原生系统不产生触摸，但小米 HyperOS 执行点击时
     * 会先模拟一次按下、不带标志（10-30 真机 d474e7cc，Android 16：`ui_tap` 后 70–130ms 被认成人手，见
     * docs/research/human-takeover/plan.md）。
     */
    enum class Kind { GESTURE, ROOT, NODE_ACTION }

    private val running = AtomicInteger()
    private val untagged = AtomicInteger()

    /** 不带标志的注入（[Kind.ROOT]、[Kind.NODE_ACTION]）最近几段的起止时刻（[clock]）。 */
    private val recentUntagged = ArrayDeque<LongArray>()

    /** 无障碍注入的触摸带这个标志（`MotionEvent.FLAG_IS_ACCESSIBILITY_EVENT`，隐藏常量）；人的手指、Root `input` 都没有。 */
    const val FLAG_IS_ACCESSIBILITY_EVENT = 0x800

    /**
     * 不带标志的注入，结束后这么久内按下的也算 Agent：系统模拟的按下可能在操作返回后才派发；Movo 主线程在做同步的无障碍
     * 操作时，事件也会晚到（所以按事件自己的时刻比，不按收到的时刻）。期间真正的人手会漏判，只有这一小段。
     */
    const val UNTAGGED_GRACE_MS = 250L
    private const val MAX_RECENT = 16

    /** 与 `MotionEvent.getEventTime()` 同一时钟（开机后经过的毫秒，不含深睡）。测试可替换。 */
    @Volatile
    var clock: () -> Long = { android.os.SystemClock.uptimeMillis() }

    /**
     * 悬浮层服务注册：Agent 要从 (x, y) 按下时，挡在那里的浮层先让开（展开卡收起、悬浮球暂不接触摸），等变化生效后返回；
     * 返回值是按完之后要做的恢复（例如悬浮球重新接触摸），没有就是 null。在注入线程上调用，会短暂阻塞。
     */
    @Volatile
    var overlayYield: ((x: Float, y: Float) -> (() -> Unit)?)? = null

    /** 正在注入触摸（手势、Root `input`）；节点操作不算——它不会按到 Movo 自己的浮层上。 */
    val active: Boolean
        get() = running.get() > 0

    /**
     * 注入一次从 ([x], [y]) 按下的触摸：先让挡在那里的浮层让开，再执行 [block]（执行期间标记为 Agent 注入），按完恢复。
     * [root] = 用 Root `input` 注入（不带无障碍标志，见 [isAgentTouch]）。
     */
    fun <T> touchAt(x: Float, y: Float, root: Boolean = false, block: () -> T): T {
        val restore = overlayYield?.let { yieldAt -> runCatching { yieldAt(x, y) }.getOrNull() }
        try {
            return during(if (root) Kind.ROOT else Kind.GESTURE, block)
        } finally {
            restore?.let { runCatching { it() } }
        }
    }

    fun <T> during(kind: Kind = Kind.GESTURE, block: () -> T): T {
        val tagged = kind == Kind.GESTURE
        val touching = kind != Kind.NODE_ACTION
        val start = clock()
        if (touching) running.incrementAndGet()
        if (!tagged) untagged.incrementAndGet()
        try {
            return block()
        } finally {
            if (!tagged) {
                synchronized(recentUntagged) {
                    recentUntagged.addLast(longArrayOf(start, clock()))
                    while (recentUntagged.size > MAX_RECENT) recentUntagged.removeFirst()
                }
                untagged.decrementAndGet()
            }
            if (touching) running.decrementAndGet()
        }
    }

    /**
     * 别处在 [eventTime]（`MotionEvent.getEventTime()`）被按下的这一下是不是 Agent 自己按的（定稿 27）：
     * 带 [FLAG_IS_ACCESSIBILITY_EVENT] 的是无障碍注入，不是人手；不带标志的，落在 Root `input` 或节点操作期间（含结束后
     * [UNTAGGED_GRACE_MS]）也算 Agent。无障碍手势期间不带标志的是人手打断了注入。
     */
    fun isAgentTouch(motionFlags: Int, eventTime: Long): Boolean {
        if (motionFlags and FLAG_IS_ACCESSIBILITY_EVENT != 0) return true
        if (untagged.get() > 0) return true
        return synchronized(recentUntagged) {
            recentUntagged.any { (start, end) -> eventTime >= start && eventTime <= end + UNTAGGED_GRACE_MS }
        }
    }
}
