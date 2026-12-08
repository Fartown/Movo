package io.github.fartown.movo.agent.runtime

import io.github.fartown.movo.core.toSafeLogToken

internal sealed interface AgentEvent {
    /** 带发生时刻的事件（工具开始 / 结束）。 */
    interface Timed {
        var atMillis: Long
    }

    fun toLogLine(): String

    enum class AssistantBlockKind {
        TEXT,
        THINKING,
        TOOL_CALL,
    }

    data class ContextCompaction(
        val operationId: String,
        val phase: String,
        val tokensBefore: Int,
        val tokensAfter: Int? = null,
        val reasonCode: String = "",
    ) : AgentEvent {
        val displayMessage: String get() = when (phase) {
            PHASE_STARTED -> RUNNING_DETAIL
            PHASE_COMPLETED -> "上下文已压缩：约 ${compactionTokenCount(tokensBefore)} → " +
                "${compactionTokenCount(tokensAfter ?: 0)} tokens"
            else -> "上下文压缩失败，原始上下文已保留。"
        }
        override fun toLogLine(): String =
            "context_compaction phase=${phase.toSafeLogToken()}, before=$tokensBefore, after=$tokensAfter, code=${reasonCode.toSafeLogToken()}"

        companion object {
            const val PHASE_STARTED = "started"
            const val PHASE_COMPLETED = "completed"
            /** 进行中的展示文案同时是 UI 判定运行态的依据，改动必须与 UI 侧同步。 */
            const val RUNNING_DETAIL = "正在压缩上下文…"
        }
    }

    data class RunStarted(
        val initialImages: Int,
        val initialImageBytes: Int,
        val toolCount: Int,
        val terminalTools: Boolean
    ) : AgentEvent {
        override fun toLogLine(): String =
            "run_started images=$initialImages, image_bytes=$initialImageBytes, tools=$toolCount, terminal=$terminalTools"
    }

    data class RoundStarted(
        val round: Int,
        val messageCount: Int
    ) : AgentEvent {
        override fun toLogLine(): String =
            "round_started round=$round, messages=$messageCount"
    }

    data class ModelRetryScheduled(
        val round: Int,
        val attempt: Int,
        val maxAttempts: Int,
        val delayMs: Int,
        val reasonCode: String,
    ) : AgentEvent {
        val displayMessage: String
            get() = (if (reasonCode == "MODEL_EMPTY_RESPONSE") "模型服务未返回正文，" else "模型请求暂时中断，") +
                "${delayMs / 1000} 秒后重试（$attempt/$maxAttempts）；此前工具结果已保留。" +
                "\n原因：${modelFailureHint(reasonCode)}（${reasonCode.toSafeLogToken()}）。可在设置 → 运行日志查看详情。"

        override fun toLogLine(): String =
            "model_retry_scheduled round=$round, attempt=$attempt, delay_ms=$delayMs, code=${reasonCode.toSafeLogToken()}"
    }

    data class ProviderRequestStarted(
        val round: Int
    ) : AgentEvent {
        override fun toLogLine(): String =
            "provider_request_started round=$round"
    }

    data class ProviderResponseStarted(
        val round: Int,
        val httpCode: Int
    ) : AgentEvent {
        override fun toLogLine(): String =
            "provider_response_started round=$round, http_code=$httpCode"
    }

    data class AssistantBlockStart(
        val round: Int,
        val kind: AssistantBlockKind,
        val index: Int,
        val blockId: String? = null,
        val name: String? = null,
    ) : AgentEvent {
        override fun toLogLine(): String =
            "assistant_block_start round=$round, kind=$kind, index=$index, " +
                "name=${name.toSafeLogToken()}"
    }

    data class AssistantBlockDelta(
        val round: Int,
        val kind: AssistantBlockKind,
        val index: Int,
        val deltaChars: Int,
        val delta: String,
    ) : AgentEvent {
        override fun toLogLine(): String =
            "assistant_block_delta round=$round, kind=$kind, index=$index, chars=$deltaChars"
    }

    data class AssistantBlockEnd(
        val round: Int,
        val kind: AssistantBlockKind,
        val index: Int,
        val blockId: String? = null,
        val name: String? = null,
        val contentChars: Int,
        val replacementContent: String? = null,
    ) : AgentEvent {
        override fun toLogLine(): String =
            "assistant_block_end round=$round, kind=$kind, index=$index, " +
                "name=${name.toSafeLogToken()}, chars=$contentChars"
    }

    data class AssistantReceived(
        val round: Int,
        val contentChars: Int,
        val reasoningContent: String,
        val toolNames: List<String>
    ) : AgentEvent {
        override fun toLogLine(): String =
            "assistant_received round=$round, content_chars=$contentChars, " +
                "reasoning_chars=${reasoningContent.length}, tool_count=${toolNames.size}, " +
                "tools=${toolNames.take(MAX_LOGGED_TOOL_NAMES).map { it.toSafeLogToken() }}"
    }

    data class UsageReceived(
        val round: Int,
        val usage: AgentTokenUsage
    ) : AgentEvent {
        override fun toLogLine(): String =
            "usage_received round=$round, ctx=${usage.contextTokens}, in=${usage.inputTokens}, out=${usage.outputTokens}, reasoning=${usage.reasoningTokens}, cache=${usage.cachedTokens}"
    }

    data class UserSupplementReceived(
        val index: Int,
        val text: String
    ) : AgentEvent {
        override fun toLogLine(): String =
            "user_supplement_received index=$index, chars=${text.length}"
    }

    /**
     * 后台监听的事件 / 结束通知已并入本轮（运行中注入，或作为事件轮的起点）。
     * [kind] = event | ended；[reason] 只在 ended 时有值（MonitorEndReason 名）。
     */
    data class MonitorEventReceived(
        val taskId: String,
        val name: String,
        val kind: String,
        val seq: Int,
        val atMillis: Long,
        val text: String,
        val reason: String = "",
        /** 这一批并入的第一条：模型历史里对应一条 user 条目（编辑 / 删除轮次时按它对齐）。 */
        val anchor: Boolean = false,
    ) : AgentEvent {
        override fun toLogLine(): String =
            "monitor_event_received kind=$kind, seq=$seq, chars=${text.length}"
    }

    data class ToolStarted(
        val round: Int,
        val toolCallId: String,
        val name: String,
        val argsPreview: String,
        val command: String? = null,
        /** 这一步只读（风险为 READ）；没执行就被拦下的也算只读。旧版本 Runtime 不发送、判断不了时为 null。 */
        val readOnly: Boolean? = null,
    ) : AgentEvent, AgentEvent.Timed {
        /** 事件发生时刻（毫秒）；0 表示旧版本 Runtime 未记录。不参与相等比较，用于执行卡与执行详情的每步用时。 */
        override var atMillis: Long = 0L

        override fun toLogLine(): String =
            "tool_started round=$round, name=${name.toSafeLogToken()}, " +
                "args_chars=${argsPreview.length}, command_chars=${command?.length ?: 0}"
    }

    data class ToolFinished(
        val round: Int,
        val toolCallId: String,
        val name: String,
        val resultSummary: String,
        val imageCount: Int,
        val imageBytes: Int,
        /** 可选：旧版本 Runtime 不发送，消费端缺省时回退到摘要文本判断。 */
        val success: Boolean? = null,
        /** 执行卡这一步的界面视图（工具可视化方案）；旧版本 Runtime 与非类型化工具为空。 */
        val view: io.github.fartown.movo.agent.tools.core.ToolUiView? = null,
        /** 统一错误码（tools.core.ToolErrorCode），成功时为空；旧版本 Runtime 不发送。 */
        val errorCode: String? = null,
    ) : AgentEvent, AgentEvent.Timed {
        /** 事件发生时刻（毫秒）；0 表示旧版本 Runtime 未记录。不参与相等比较，用于执行卡与执行详情的每步用时。 */
        override var atMillis: Long = 0L

        override fun toLogLine(): String =
            "tool_finished round=$round, name=${name.toSafeLogToken()}, " +
                "${resultSummary.toSafeResultLogFields()}, images=$imageCount, image_bytes=$imageBytes"
    }

    data class HostedToolStarted(
        val round: Int,
        val toolCallId: String,
        val name: String,
    ) : AgentEvent, AgentEvent.Timed {
        /** 事件发生时刻（毫秒）；0 表示旧版本 Runtime 未记录。不参与相等比较，用于执行卡与执行详情的每步用时。 */
        override var atMillis: Long = 0L

        override fun toLogLine(): String =
            "hosted_tool_started round=$round, name=${name.toSafeLogToken()}"
    }

    data class HostedToolFinished(
        val round: Int,
        val toolCallId: String,
        val name: String,
        val success: Boolean,
    ) : AgentEvent, AgentEvent.Timed {
        /** 事件发生时刻（毫秒）；0 表示旧版本 Runtime 未记录。不参与相等比较，用于执行卡与执行详情的每步用时。 */
        override var atMillis: Long = 0L

        override fun toLogLine(): String =
            "hosted_tool_finished round=$round, name=${name.toSafeLogToken()}, success=$success"
    }

    data class ToolImagesAttached(
        val round: Int,
        val toolName: String,
        val imageCount: Int,
        val imageBytes: Int
    ) : AgentEvent {
        override fun toLogLine(): String =
            "tool_images_attached round=$round, name=${toolName.toSafeLogToken()}, " +
                "images=$imageCount, image_bytes=$imageBytes"
    }

    data class RunFinished(
        val round: Int,
        val contentChars: Int
    ) : AgentEvent {
        override fun toLogLine(): String =
            "run_finished round=$round, content_chars=$contentChars"
    }

    data class RunFailed(
        val reason: String
    ) : AgentEvent {
        override fun toLogLine(): String =
            "run_failed reason_chars=${reason.length}"
    }

    /**
     * 这次运行暂停了（规范 8.1「已暂停」）；在下一个检查点生效。[reason] 见 [PauseReason]：你碰了屏幕时先是 TOUCH，
     * 1 秒内拉下了通知栏改 SHADE，否则确认为 TAKEOVER（这时才在步骤里插「你在操作」，定稿 27）。同一次暂停里原因变了会再发一次。
     */
    data class RunPaused(val reason: PauseReason = PauseReason.MANUAL) : AgentEvent {
        override fun toLogLine(): String = "run_paused reason=${reason.wireValue}"
    }

    /**
     * 暂停后继续。[handBack] = 交回：先看屏幕再做（定稿 27-5）；[takeoverMs] = 你操作了多久，只在确认过「你在操作」时有。
     */
    data class RunResumed(val handBack: Boolean = false, val takeoverMs: Long? = null) : AgentEvent {
        override fun toLogLine(): String = "run_resumed hand_back=$handBack takeover_ms=${takeoverMs ?: -1}"
    }

    /**
     * 运行线程发起一次同步交互（提问或审批，实施方案 §6.1 交互通道）。界面据此渲染提问卡/确认卡，
     * 用户作答后经 wire 消息回传、按 [requestId] 投递给运行线程。标题/正文可能含个人数据，日志只记类型与计数。
     */
    data class InteractionRequested(
        val requestId: String,
        val kind: String,
        val title: String,
        val detail: String,
        val options: List<String> = emptyList(),
        val allowFreeText: Boolean = true,
        /** 审批卡上「为什么问你」。 */
        val note: String? = null,
        val reason: String? = null,
    ) : AgentEvent {
        override fun toLogLine(): String =
            "interaction_requested kind=${kind.toSafeLogToken()}, request=${requestId.toSafeLogToken()}, " +
                "options=${options.size}, free_text=$allowFreeText, reason=${reason.orEmpty().toSafeLogToken()}"
    }

    /** 一次交互结束（已作答 / 取消 / 超时），界面据此收起对应的提问卡/确认卡。 */
    data class InteractionResolved(
        val requestId: String,
    ) : AgentEvent {
        override fun toLogLine(): String =
            "interaction_resolved request=${requestId.toSafeLogToken()}"
    }
}

internal fun modelFailureHint(code: String): String = when {
    code == "MODEL_EMPTY_RESPONSE" -> "服务端已完成但未返回正文或工具"
    code == "MODEL_REFUSAL" -> "模型拒绝回答"
    code == "MODEL_OUTPUT_LIMIT" -> "模型输出达到长度上限"
    code == "MODEL_OUTPUT_INCOMPLETE" -> "模型输出未完成"
    code == "RESPONSE_OUTPUT_MISMATCH" -> "响应文本与终态解析不一致"
    code == "RESPONSE_UNSUPPORTED_OUTPUT" -> "响应输出结构不受支持"
    code == "MODEL_TIMEOUT" -> "等待模型数据超时"
    code == "MODEL_CONNECTION_FAILED" -> "网络连接中断"
    code == "STREAM_INCOMPLETE" -> "响应流缺少结束事件"
    code == "PROVIDER_STREAM_ERROR" -> "服务商返回流错误"
    code.contains("429") -> "服务商限流"
    code.startsWith("HTTP_") -> "服务商 HTTP 错误"
    else -> "模型请求失败"
}

private const val MAX_LOGGED_TOOL_NAMES = 8
private const val RESULT_CODE_MARKER = "code="

private fun compactionTokenCount(value: Int): String =
    java.text.NumberFormat.getIntegerInstance().format(value)

/** 摘要字段分隔符：旧格式用逗号，人文化摘要用间隔号。 */
private val RESULT_FIELD_SEPARATORS = listOf(", ", " · ")

private fun String.toSafeResultLogFields(): String = buildString {
    append("summary_chars=").append(this@toSafeResultLogFields.length)
    extractResultCode()?.let { resultCode ->
        append(", code=").append(resultCode.toSafeLogToken())
    }
}

private fun String.extractResultCode(): String? {
    val fieldStart = when {
        startsWith(RESULT_CODE_MARKER) -> 0
        else -> RESULT_FIELD_SEPARATORS
            .mapNotNull { separator ->
                indexOf(separator + RESULT_CODE_MARKER)
                    .takeIf { it >= 0 }
                    ?.plus(separator.length)
            }
            .minOrNull() ?: return null
    }
    val valueStart = fieldStart + RESULT_CODE_MARKER.length
    val valueEnd = RESULT_FIELD_SEPARATORS
        .mapNotNull { separator ->
            indexOf(separator, startIndex = valueStart).takeIf { it >= 0 }
        }
        .minOrNull() ?: length
    return substring(valueStart, valueEnd)
}

/**
 * 为什么暂停（规范 8.1「人接管」，定稿 27）：
 * [MANUAL] 点了「暂停」或说了「暂停」；[TYPING] 打开了补充输入框；
 * [TOUCH] Agent 在别的 App 里操作时你碰了屏幕，还没确定是不是只拉通知栏；[SHADE] 只拉下了通知栏 / 控制中心；
 * [TAKEOVER] 确认你在操作（步骤里插「你在操作」）。后三种在界面上都写「已停手」。
 */
enum class PauseReason(val wireValue: String) {
    MANUAL("manual"),
    TYPING("typing"),
    TOUCH("touch"),
    SHADE("shade"),
    TAKEOVER("takeover");

    /** 你碰屏幕引起的停手。 */
    val byTouch: Boolean get() = this == TOUCH || this == SHADE || this == TAKEOVER

    companion object {
        fun fromWireValue(value: String?): PauseReason = entries.firstOrNull { it.wireValue == value } ?: MANUAL
    }
}
