package io.github.fartown.movo.agent.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager

/**
 * 认出别处被按下（规范 8.1「人接管」，定稿 27）：屏幕左上角挂一个 1×1、透明的无障碍浮窗，带 `FLAG_WATCH_OUTSIDE_TOUCH`，
 * 别的 App、通知栏上每次按下系统都会发来一条 `ACTION_OUTSIDE`（坐标恒为 0，只知道有人按了，不知道按在哪）。
 *
 * `ACTION_OUTSIDE` 只发给被按窗口**之上**的窗口：这个窗口要先于悬浮球、展开卡等 Movo 自己的浮窗加上，按在它们上面时才不会来。
 * 真机验证与判定规则见 docs/research/human-takeover/plan.md。[onPress] 在主线程上调，参数是这次按下的 `MotionEvent.flags` 和按下的时刻 `MotionEvent.eventTime`（主线程忙时事件会晚到，按它判断）。
 */
internal class HumanTouchWatcher(private val onPress: (flags: Int, eventTime: Long) -> Unit) {
    private var view: View? = null
    private var windowManager: WindowManager? = null

    val attached: Boolean get() = view != null

    /** [type] 跟其他浮窗一样：有无障碍时是 `TYPE_ACCESSIBILITY_OVERLAY`（在通知栏之上，拉通知栏也能收到）。 */
    @SuppressLint("ClickableViewAccessibility")
    fun attach(context: Context, wm: WindowManager, type: Int): Boolean {
        if (view != null) return true
        val watcher = View(context).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            setOnTouchListener { _, event ->
                // 正好按在这 1 个像素上时是 ACTION_DOWN，也算有人按了。
                if (event.actionMasked == MotionEvent.ACTION_OUTSIDE || event.actionMasked == MotionEvent.ACTION_DOWN) {
                    onPress(event.flags, event.eventTime)
                }
                false
            }
        }
        val lp = WindowManager.LayoutParams(
            1,
            1,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
            title = "MovoTouchWatcher"
        }
        runCatching { wm.addView(watcher, lp) }.onFailure { return false }
        view = watcher
        windowManager = wm
        return true
    }

    fun detach() {
        val current = view ?: return
        runCatching { windowManager?.removeView(current) }
        view = null
        windowManager = null
    }
}
