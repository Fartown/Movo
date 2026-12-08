package io.github.fartown.movo.agent.voice.session

import io.github.fartown.movo.flavor.FlavorModule
import android.content.Context
import androidx.annotation.MainThread
import androidx.compose.runtime.snapshotFlow
import io.github.fartown.movo.agent.runtime.AgentEvent
import io.github.fartown.movo.agent.runtime.AgentRuntimeWire
import io.github.fartown.movo.agent.voice.conversation.VoiceConversationController
import io.github.fartown.movo.agent.voice.conversation.VoiceConversationSession
import io.github.fartown.movo.agent.voice.conversation.VoiceReplyContent
import io.github.fartown.movo.agent.voice.conversation.VoiceTurnCoordinator
import io.github.fartown.movo.ui.model.PendingImageUi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import java.util.UUID

/** The existing AppState owns conversations and admission; this port does not store another history. */
internal interface VoiceConversationHost {
    val voiceSelectedConversationId: String?
    val voiceRuntimeBusy: Boolean
    fun voiceConversationId(): String
    /** 另起一个新对话给这次语音用；默认沿用 [voiceConversationId]。 */
    fun voiceFreshConversationId(): String = voiceConversationId()
    fun retainVoiceDraft(conversationId: String, text: String, images: List<PendingImageUi> = emptyList())
    fun pendingVoiceImages(conversationId: String): List<PendingImageUi>
    fun sendVoiceMessage(
        conversationId: String, runId: String, prompt: String, images: List<PendingImageUi>,
        voiceSessionId: String, onEvent: (AgentEvent) -> Unit,
        onResult: (AgentRuntimeWire.RunResult) -> Unit,
    )
    fun cancelVoiceRun(runId: String)
    fun stopCurrentRun()

    /** 这个对话正在跑的一轮在跑还是停着（口令「暂停」「继续」，规范 8.5）。 */
    fun voiceTaskState(conversationId: String): io.github.fartown.movo.agent.voice.conversation.VoiceTaskState =
        io.github.fartown.movo.agent.voice.conversation.VoiceTaskState.NONE
    fun pauseVoiceTask(conversationId: String) = Unit
    fun resumeVoiceTask(conversationId: String) = Unit

    /** 语音「结束任务」：这个对话的后台监听一起结束（5 秒内可撤销，规范 8.12「结束」）。返回是否结束了监听。 */
    fun endVoiceTaskMonitors(conversationId: String): Boolean = false

    /**
     * 执行中说的话作为补充交给当前任务（规范 8.5「执行任务中的语音交互」），结果在主线程回调；
     * 不支持或未被接收时回调 false，由语音会话按原来的方式记下、等任务结束再发。
     */
    fun steerVoiceTurn(conversationId: String, text: String, onResult: (accepted: Boolean) -> Unit) = onResult(false)
}

/** One process-wide owner in production; injectable boundaries exercise real lifecycle ordering in tests. */
internal object VoiceSessionManager : VoiceSessionOwner()

internal open class VoiceSessionOwner(
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    /** 结束提示的过期调度；测试替换它来控制时间。 */
    private val expireNotice: (() -> Unit) -> Unit = { expire -> scope.launch { delay(NOTICE_MILLIS); expire() } },
    private val createController: (Context, VoiceConversationController.Host) -> VoiceConversationSession =
        { context, host -> VoiceConversationController(context, host) },
) {
    interface ServiceHost {
        fun onVoiceState(state: VoiceSessionUiState)
        fun onVoiceClosed()
    }

    private companion object {
        const val NOTICE_MILLIS = 8_000L
    }

    /** 上次语音结束的时刻（elapsedRealtime）；0 = 本进程还没结束过。 */
    private var lastEndedAt = 0L
    private val mutableState = MutableStateFlow(VoiceSessionUiState())
    val state: StateFlow<VoiceSessionUiState> = mutableState.asStateFlow()
    private var host: ServiceHost? = null
    private var app: VoiceConversationHost? = null
    private var controller: VoiceConversationSession? = null
    private var conversationId: String? = null
    private var activeRunId: String? = null
    private var queuedTurn: VoiceTurnCoordinator.Turn? = null
    private var queuedSessionId = ""
    private var drainJob: Job? = null
    private var epoch = 0L
    private var accepting = false
    /** 本次会话的关闭已经处理过（未发文字已退回草稿、是否提示已决定），迟到的 inactive 事件不再重复处理。 */
    private var closeHandled = false
    /** 用户自己切回文字（点键盘、点输入框、手动发送）时，界面已经给出结果，不再额外提示结束原因。 */
    private var quietEnd = false
    private var showCloseNotice = false
    private var noticeToken = 0L
    val active: Boolean get() = state.value.active
    // Closing audio still owns the microphone, even after the visible mode has changed.
    val busy: Boolean get() = controller != null

    @MainThread
    fun attach(serviceHost: ServiceHost, context: Context) =
        attach(serviceHost, FlavorModule.voiceHost(context.applicationContext))

    internal fun attach(serviceHost: ServiceHost, conversations: VoiceConversationHost) {
        host = serviceHost
        app = conversations
    }

    @MainThread
    fun detach(serviceHost: ServiceHost) {
        if (host !== serviceHost) return
        end()
        host = null
    }

    @MainThread
    fun beginSession(context: Context): Boolean {
        val conversations = app ?: return false
        if (busy) return active
        // 电视：隔一段时间再叫就开新对话，历史不越积越长（每轮请求更快，也不把旧的电视声音带进来）。
        val fresh = io.github.fartown.movo.flavor.FlavorModule.voiceNewConversationAfterMs?.let { gap ->
            lastEndedAt == 0L || android.os.SystemClock.elapsedRealtime() - lastEndedAt > gap
        } == true
        val id = runCatching { if (fresh) conversations.voiceFreshConversationId() else conversations.voiceConversationId() }.getOrElse {
            val reason = it.message ?: "暂时无法开始语音"
            publish("ended", false, reason, "", notice = reason)
            return false
        }
        conversationId = id
        accepting = true
        closeHandled = false
        quietEnd = false
        showCloseNotice = false
        val generation = ++epoch
        controller = createController(context.applicationContext, controllerHost(generation))
        controller?.start()
        if (accepting) drainJob = scope.launch {
            snapshotFlow { conversations.voiceRuntimeBusy to conversations.voiceSelectedConversationId }
                .distinctUntilChanged().collect { (running, selected) ->
                    if (selected != conversationId) onConversationChanging(selected)
                    else if (!running) drainQueuedTurn(generation)
                }
        }
        return true
    }

    /**
     * Deterministic voice lifecycle used only by same-process instrumentation in a debuggable APK.
     * It exercises the production SessionManager and switch-to-text boundary without requiring a
     * cloud speech connection; production builds reject the entry before mutating state.
     */
    @MainThread
    internal fun beginInstrumentationFixture(
        context: Context,
        conversations: VoiceConversationHost = FlavorModule.voiceHost(context.applicationContext),
    ): Boolean {
        check(context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            "Voice instrumentation fixture requires a debuggable APK"
        }
        if (busy) return false
        app = conversations
        val id = runCatching { conversations.voiceConversationId() }.getOrElse { return false }
        conversationId = id
        accepting = true
        closeHandled = false
        quietEnd = false
        showCloseNotice = false
        val generation = ++epoch
        val fixture = InstrumentationVoiceSession(controllerHost(generation))
        // Publish only after ownership is installed: controllerHost.valid() deliberately rejects
        // callbacks from stale/unowned controllers.
        controller = fixture
        fixture.start()
        return true
    }

    /** Called before AppState changes the selected conversation or removes its history. */
    fun onConversationChanging(nextId: String?) {
        if (conversationId != null && conversationId != nextId) end("已切换对话，语音已结束")
    }

    @MainThread
    fun end(message: String = "语音对话已结束") {
        freezeInput()
        val current = controller
        if (current == null) {
            publish("ended", false, message, "")
            host?.onVoiceClosed()
        } else if (current.active) current.end(message)
    }

    fun switchToText() {
        if (!active) return
        quietEnd = true
        end("已切到文字输入")
    }
    fun stopSpeaking() { if (active) controller?.stopSpeaking() }
    fun cancelTask() {
        val conversations = app ?: return
        val waiting = queuedTurn
        queuedTurn = null
        if (waiting != null) controller?.result(waiting.id, "", failure = "已取消待发送消息")
        activeRunId?.let(conversations::cancelVoiceRun)
            ?: if (conversationId == conversations.voiceSelectedConversationId) conversations.stopCurrentRun() else Unit
        // 结束任务 = 这一轮和这个对话里的监听一起结束。
        conversationId?.let(conversations::endVoiceTaskMonitors)
    }

    /** 这次语音所在的对话还有后台监听在跑：没有在跑的一轮时「结束任务」也有东西可结束。 */
    fun hasBackgroundTask(): Boolean {
        val id = conversationId ?: return false
        return io.github.fartown.movo.agent.monitor.MonitorRegistry.active.value.any { it.conversationId == id }
    }
    fun ownsConversation(id: String?): Boolean = active && id != null && id == conversationId

    private fun valid(generation: Long) = generation == epoch && accepting && controller?.active == true

    /** Revoke dispatch synchronously, before the SDK's asynchronous close or any late result. */
    private fun freezeInput() {
        accepting = false
        drainJob?.cancel(); drainJob = null
        val queued = queuedTurn
        queuedTurn = null
        activeRunId = null
        if (queued != null) conversationId?.let { app?.retainVoiceDraft(it, queued.text) }
    }

    /**
     * 语音没能开始时的原因（缺麦克风权限、上一段还在结束、启动失败）：写进输入框上方的语音提示（规范 8.11 不用 Toast），
     * 与结束原因同一条，停留几秒后过期。语音进行中不显示。
     */
    @MainThread
    fun showNotice(message: String) {
        if (active || message.isBlank()) return
        val token = ++noticeToken
        mutableState.value = state.value.copy(notice = message)
        expireNotice {
            if (noticeToken == token && state.value.notice != null) {
                mutableState.value = state.value.copy(notice = null)
            }
        }
    }

    /** [notice] 非空表示这次发布要（重新）展示结束原因；为空时沿用当前提示，直到过期或下一次开始。 */
    private fun publish(event: String, active: Boolean, status: String, transcript: String, notice: String? = null) {
        if (event == "ended") lastEndedAt = android.os.SystemClock.elapsedRealtime()
        val previous = state.value
        val pending = active && VoiceSessionUiState.autoSendPendingAfter(event, previous.autoSendPending)
        mutableState.value = previous.copy(
            autoSendPending = pending,
            autoSendGeneration = if (event == "endpoint" && active) previous.autoSendGeneration + 1 else previous.autoSendGeneration,
            channel = VoiceSessionUiState.channelFor(event, active, previous.channel),
            statusText = status, transcript = transcript,
            conversationId = if (active) conversationId else null,
            notice = when {
                active -> null
                notice != null -> notice
                else -> previous.notice
            },
        )
        if (active) noticeToken++
        else if (notice != null) {
            val token = ++noticeToken
            expireNotice {
                if (noticeToken == token && state.value.notice != null) {
                    mutableState.value = state.value.copy(notice = null)
                }
            }
        }
        host?.onVoiceState(state.value)
    }

    private fun drainQueuedTurn(generation: Long) {
        if (!valid(generation) || app?.voiceRuntimeBusy != false) return
        val next = queuedTurn ?: return
        queuedTurn = null
        dispatch(next, queuedSessionId, generation)
    }

    /** 任务在跑时说的话：交给正在跑的任务作为补充；不接收时退回控制器排队，会话已结束则留作草稿。 */
    private fun supplement(turn: VoiceTurnCoordinator.Turn, generation: Long) {
        if (!valid(generation)) return
        val conversations = app ?: return
        val id = conversationId ?: return
        conversations.steerVoiceTurn(id, turn.text) { accepted ->
            if (!valid(generation)) {
                if (!accepted) conversations.retainVoiceDraft(id, turn.text)
                return@steerVoiceTurn
            }
            if (accepted) {
                mutableState.value = state.value.copy(supplements = state.value.supplements + 1)
                publish("listening", true, "已补充到当前任务", "")
            } else controller?.supplementRejected(turn)
        }
    }

    private fun dispatch(turn: VoiceTurnCoordinator.Turn, session: String, generation: Long) {
        if (!valid(generation)) return
        val conversations = app ?: return
        val id = conversationId ?: return
        if (id != conversations.voiceSelectedConversationId) { end("已切换对话，语音已结束"); return }
        if (conversations.voiceRuntimeBusy) {
            conversations.steerVoiceTurn(id, turn.text) { accepted ->
                if (!valid(generation)) return@steerVoiceTurn
                if (accepted) {
                    // 已作为补充交给当前任务：这一句不单独回答，语音立即回到聆听。
                    controller?.result(turn.id, "", confirmed = true)
                    mutableState.value = state.value.copy(supplements = state.value.supplements + 1)
                    publish("listening", true, "已补充到当前任务", "")
                } else {
                    queuedTurn = turn; queuedSessionId = session
                    publish("dispatch", true, "已记下这句话，等当前任务完成后发送", "")
                }
            }
            return
        }
        val run = UUID.randomUUID().toString()
        activeRunId = run
        val images = conversations.pendingVoiceImages(id)
        var rejectionHandled = false
        conversations.sendVoiceMessage(
            id, run, turn.text, images, session,
            onEvent = { event -> scope.launch {
                if (valid(generation) && activeRunId == run) controller?.runtimeEvent(turn.id, event)
            } },
            onResult = { result -> scope.launch {
                if (result.resultKind == "rejected") {
                    // Admission failed: restore the exact request, even if audio closed meanwhile.
                    // Never automatically retry a request that may already have been archived.
                    if (!rejectionHandled) {
                        rejectionHandled = true
                        conversations.retainVoiceDraft(id, turn.text, images)
                    }
                    if (valid(generation) && activeRunId == run) {
                        // Closing also retains any later utterance. Do not let that utterance
                        // automatically consume the rejected request's restored attachments.
                        end("这句话未发送，内容和附件已保留，请检查后重试")
                    }
                    return@launch
                }
                if (!valid(generation) || activeRunId != run) return@launch
                activeRunId = null
                when (result.resultKind) {
                    "unconfirmed" -> controller?.result(turn.id, "", confirmed = false)
                    else -> controller?.result(turn.id, VoiceReplyContent.body(result),
                        failure = if (result.ok) null else result.error ?: "任务未完成")
                }
            } },
        )
    }

    private fun controllerHost(generation: Long) = object : VoiceConversationController.Host {
        override fun onState(event: String, active: Boolean, status: String, transcript: String) {
            if (generation != epoch) return
            if (!active) {
                freezeInput()
                if (!closeHandled) {
                    closeHandled = true
                    showCloseNotice = !quietEnd
                    if (transcript.isNotBlank()) conversationId?.let { app?.retainVoiceDraft(it, transcript) }
                }
            }
            // 关闭过程中控制器可能连续发布几次，最终状态文案才是结束原因，所以每次都用最新文案。
            val notice = if (!active && showCloseNotice) status.ifBlank { null } else null
            publish(event, active && accepting, status, transcript, notice)
        }
        override fun submit(turn: VoiceTurnCoordinator.Turn, sessionId: String) = dispatch(turn, sessionId, generation)
        override fun supplement(turn: VoiceTurnCoordinator.Turn, sessionId: String) = supplement(turn, generation)
        override fun cancelTask() { if (valid(generation)) this@VoiceSessionOwner.cancelTask() }
        override fun pauseTask() { if (valid(generation)) conversationId?.let { app?.pauseVoiceTask(it) } }
        override fun resumeTask() { if (valid(generation)) conversationId?.let { app?.resumeVoiceTask(it) } }
        override fun taskState(): io.github.fartown.movo.agent.voice.conversation.VoiceTaskState =
            conversationId?.takeIf { generation == epoch }?.let { app?.voiceTaskState(it) }
                ?: io.github.fartown.movo.agent.voice.conversation.VoiceTaskState.NONE
        override fun hasBackgroundTask(): Boolean = generation == epoch && this@VoiceSessionOwner.hasBackgroundTask()
        override fun onClosed() {
            if (generation != epoch) return
            freezeInput()
            showCloseNotice = false
            controller = null
            conversationId = null
            host?.onVoiceClosed()
        }
    }

    private class InstrumentationVoiceSession(
        private val host: VoiceConversationController.Host,
    ) : VoiceConversationSession {
        override var active: Boolean = false
            private set
        override var busy: Boolean = false
            private set

        override fun start() {
            if (busy) return
            active = true
            busy = true
            host.onState("listening", true, "我在听，说完会自动发送", "")
        }

        override fun end(message: String) {
            if (!busy) return
            active = false
            busy = false
            host.onState("ended", false, message, "")
            host.onClosed()
        }

        override fun stopSpeaking() = Unit
        override fun supplementRejected(turn: VoiceTurnCoordinator.Turn) = Unit
        override fun result(turn: Long, answer: String, confirmed: Boolean, failure: String?) = Unit
        override fun runtimeEvent(turn: Long, event: AgentEvent) = Unit
    }
}
