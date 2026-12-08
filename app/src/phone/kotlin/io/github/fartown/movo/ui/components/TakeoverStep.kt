package io.github.fartown.movo.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.fartown.movo.R
import io.github.fartown.movo.ui.model.AgentChatMessageUi
import io.github.fartown.movo.ui.model.SystemNoticeCode
import io.github.fartown.movo.ui.model.SystemNoticeMessageUi
import io.github.fartown.movo.ui.theme.MovoColors
import io.github.fartown.movo.ui.theme.MovoIcon
import io.github.fartown.movo.ui.theme.MovoIcons
import io.github.fartown.movo.ui.theme.MovoTypography

/** 执行卡里「你在操作 / 你操作了 N 秒」那一行（定稿 27）。 */
internal fun AgentChatMessageUi.isTakeoverRow(): Boolean =
    this is SystemNoticeMessageUi && code == SystemNoticeCode.Takeover

/** 「你操作了 8 秒」「你操作了 1 分 5 秒」；旧记录、没记到时长时写「你操作过手机」。 */
@Composable
internal fun formatTakeoverDuration(takeoverMs: Long?): String {
    if (takeoverMs == null) return stringResource(R.string.movo_takeover_done)
    val seconds = ((takeoverMs + 500) / 1000).coerceAtLeast(1).toInt()
    return if (seconds < 60) {
        stringResource(R.string.movo_takeover_seconds, seconds)
    } else {
        stringResource(R.string.movo_takeover_minutes, seconds / 60, seconds % 60)
    }
}

/**
 * `Work/Step` 人接管（规范 8.1「人接管」）：hand 16 + 标题 `Label/Medium`，行内边距与其他步骤一致；
 * 操作中是当前行（主色），交回后按已完成显示（次要色）。不算步骤数、没有结果可点开。
 */
@Composable
internal fun TakeoverStep(message: SystemNoticeMessageUi, modifier: Modifier = Modifier) {
    val color = if (message.running) MovoColors.textPrimary else MovoColors.textSecondary
    Row(
        modifier = modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(16.dp), contentAlignment = Alignment.Center) {
            MovoIcon(MovoIcons.Hand, null, size = 16.dp, tint = color)
        }
        Spacer(Modifier.width(12.dp))
        Text(
            text = if (message.running) {
                stringResource(R.string.movo_takeover_in_progress)
            } else {
                formatTakeoverDuration(message.detail?.toLongOrNull())
            },
            style = MovoTypography.labelMedium,
            color = color,
        )
    }
}
