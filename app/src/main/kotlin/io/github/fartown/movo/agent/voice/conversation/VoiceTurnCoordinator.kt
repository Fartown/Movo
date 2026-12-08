package io.github.fartown.movo.agent.voice.conversation

/** Single-writer conversation policy. ASR segments, Agent execution and playback are independent. */
internal class VoiceTurnCoordinator(
    /** 由设备本地处理的口令（例如电视的「看全文」）；命中时不交给 Agent。 */
    private val localCommands: Set<String> = emptySet(),
    /** 这个对话还有后台监听在跑：没有在跑的一轮时「结束任务」也要结束它们（规范 8.12「结束」）。 */
    private val hasBackgroundTask: () -> Boolean = { false },
    /** 这个对话的任务在跑还是停着（口令「暂停」「继续」按它判断，规范 8.5）。 */
    private val taskState: () -> VoiceTaskState = { VoiceTaskState.NONE },
) {
    data class Turn(val id: Long, val text: String)
    sealed interface Action {
        data class Submit(val turn: Turn) : Action
        /** 任务在跑：这句话立即交给它作为补充；运行时不接收时宿主回调 [supplementRejected]，再排队。 */
        data class Supplement(val turn: Turn) : Action
        data class Speak(val turn: Turn) : Action
        data object PauseSpeech : Action
        data object DiscardSpeech : Action
        data object ResumeSpeech : Action
        data object CancelTask : Action
        /** 口令「暂停」：任务在跑时暂停（规范 8.5）。 */
        data object PauseTask : Action
        /** 口令「继续」：任务暂停或停手时交回（定稿 27，等于点「继续」）。 */
        data object ResumeTask : Action
        data object EndSession : Action
        data class Notice(val text: String) : Action
        data class Local(val command: String) : Action
    }

    var active = false; private set
    var hearing = false; private set
    var latestTurnId = 0L; private set
    var transcript = ""; private set
    var candidate: Turn? = null; private set
    var running: Turn? = null; private set
    var pending: Turn? = null; private set
    var speaking: Turn? = null; private set
    private var prefix = ""
    private var heldDraft = ""
    private var endedTurn = -1L
    private var speechDiscarded = false
    private var responseOwner: Long? = null
    private var deferredAnswer: Turn? = null

    val trulyIdle: Boolean get() = active && !hearing && candidate == null &&
        running == null && pending == null && speaking == null && deferredAnswer == null

    fun start() {
        check(running == null) { "A running task must be reconciled before a new voice session" }
        active = true
        latestTurnId = 0
        hearing = false
        transcript = ""
        candidate = null
        pending = null
        speaking = null
        prefix = ""
        heldDraft = ""
        endedTurn = -1
        speechDiscarded = false
        responseOwner = null
        deferredAnswer = null
    }

    fun speechStarted(id: Long): List<Action> {
        if (!active || id <= latestTurnId) return emptyList()
        // A new segment during the end-of-turn grace period is still the same user turn.
        prefix = candidate?.text.orEmpty()
        candidate = null
        latestTurnId = id
        transcript = prefix
        hearing = true
        speechDiscarded = false
        return if (speaking != null) listOf(Action.PauseSpeech) else emptyList()
    }

    fun partial(id: Long, text: String): List<Action> {
        if (!active || id != latestTurnId || (!hearing && candidate == null) || text.isBlank()) return emptyList()
        transcript = listOf(prefix, text.trim()).filter(String::isNotBlank).joinToString("，")
        candidate?.let { candidate = it.copy(text = transcript) }
        if (speaking != null && !speechDiscarded) {
            speaking = null
            speechDiscarded = true
            return listOf(Action.DiscardSpeech)
        }
        return emptyList()
    }

    fun speechEnded(id: Long): List<Action> {
        if (!active || id != latestTurnId || endedTurn == id) return emptyList()
        endedTurn = id
        hearing = false
        if (transcript.isBlank()) {
            return if (speaking != null && !speechDiscarded) listOf(Action.ResumeSpeech) else resumeDeferred()
        }
        candidate = Turn(id, transcript.trim())
        return emptyList()
    }

    /** Timer carries the segment identity; stale callbacks cannot submit a new utterance. */
    fun commit(id: Long): List<Action> {
        val turn = candidate?.takeIf { active && !hearing && it.id == id } ?: return emptyList()
        candidate = null
        transcript = ""
        prefix = ""
        val command = turn.text.trim().lowercase().trimEnd('。', '！', '!', '？', '?', '.', '，', ',')
        return when (command) {
            "结束对话", "退出语音", "退出语音对话", "结束语音对话", "停止对话", "再见" -> end()
            "别念了", "别读了", "停止播报", "不用念了" -> {
                speaking = null
                responseOwner = null
                deferredAnswer = null
                listOf(Action.DiscardSpeech, Action.Notice("已停止播报，你可以继续说"))
            }
            "取消任务", "取消这个任务", "停止任务", "停止当前任务", "不要做了", "结束任务", "结束这个任务" -> {
                speaking = null
                responseOwner = null
                deferredAnswer = null
                pending = null
                listOf(Action.DiscardSpeech) + if (running != null || hasBackgroundTask()) listOf(Action.CancelTask)
                else listOf(Action.Notice("当前没有正在执行的任务"))
            }
            // 只在任务停着时才是口令；其他时候「继续」照常当一句话（比如补充给正在跑的任务）。
            "继续", "继续吧", "接着做", "你继续", "继续做" -> if (taskState() == VoiceTaskState.PAUSED) {
                listOf(Action.ResumeTask, Action.Notice("好的，接着做"))
            } else {
                submit(turn)
            }
            // 只在任务在跑时才是口令；没有任务时说「暂停」可能是要停音乐，照常交给 Agent。
            "暂停", "暂停一下", "暂停任务", "先暂停" -> if (taskState() == VoiceTaskState.RUNNING) {
                listOf(Action.PauseTask, Action.Notice("已暂停，说「继续」接着做"))
            } else {
                submit(turn)
            }
            "等一下", "稍等", "等等", "停", "停一下" -> {
                responseOwner = null
                deferredAnswer = null
                listOf(Action.Notice(if (running != null) "我在听，任务仍在执行；要取消请说取消任务" else "我在听，你可以继续说"))
            }
            "做到哪了", "任务进度", "进度怎么样" -> if (running != null)
                listOf(Action.Notice("任务仍在执行，完成后会告诉你")) else if (deferredAnswer != null) resumeDeferred() else submit(turn)
            "嗯", "好", "好的", "嗯嗯" -> resumeDeferred()
            in localCommands -> listOf(Action.Local(command))
            else -> submit(turn)
        }
    }

    private fun submit(turn: Turn): List<Action> {
        speaking = null
        deferredAnswer = null
        // 任务在跑：先交给它（和打字补充一样，模型下一轮就能看到，比如“算了，不用了”）。
        // 10-07 电视实测：以前一律排队，任务卡住时用户说什么都要等它自己结束。
        if (running != null) return listOf(Action.Supplement(turn))
        running = turn
        responseOwner = turn.id
        return listOf(Action.Submit(turn))
    }

    /** 运行时没接收补充（正在收尾等）：退回排队，当前任务结束后再发。 */
    fun supplementRejected(turn: Turn): List<Action> {
        if (!active) return emptyList()
        if (running == null) return submit(turn)
        responseOwner = null
        if (pending != null) {
            // Keep the accepted pending request; leave the extra utterance visible, never overwrite it.
            heldDraft = listOf(heldDraft, turn.text).filter(String::isNotBlank).joinToString("\n")
            transcript = turn.text
            return listOf(Action.Notice("已经记下一句待处理的话，请等当前任务结束后再补充"))
        }
        pending = turn
        return listOf(Action.Notice("听到了，当前任务完成后接着处理"))
    }

    fun runtimeFinished(id: Long, answer: String): List<Action> {
        val done = running?.takeIf { it.id == id } ?: return emptyList()
        running = null
        if (!active) return emptyList()
        val next = pending
        pending = null
        if (next != null) {
            return submit(next)
        }
        if (responseOwner != id || answer.isBlank()) return emptyList()
        deferredAnswer = done.copy(text = answer)
        return resumeDeferred()
    }

    private fun resumeDeferred(): List<Action> {
        val answer = deferredAnswer ?: return emptyList()
        if (!active || hearing || candidate != null || responseOwner != answer.id) return emptyList()
        deferredAnswer = null
        // Acknowledgements may create a new vendor ASR round without starting a new Agent task.
        speaking = answer.copy(id = latestTurnId)
        return listOf(Action.Speak(speaking!!))
    }

    /** 界面上的"停止播报"：只停这次朗读，会话与任务都继续。与语音命令"别念了"同一条路径。 */
    fun stopSpeaking(): List<Action> {
        if (!active || (speaking == null && deferredAnswer == null)) return emptyList()
        speaking = null
        responseOwner = null
        deferredAnswer = null
        return listOf(Action.DiscardSpeech)
    }

    fun playbackFinished(id: Long) {
        if (speaking?.id == id) speaking = null
    }

    fun end(): List<Action> {
        val unfinished = candidate?.text ?: if (hearing || heldDraft.isBlank()) transcript else ""
        active = false
        hearing = false
        responseOwner = null
        deferredAnswer = null
        transcript = listOf(pending?.text.orEmpty(), unfinished, heldDraft)
            .filter(String::isNotBlank).joinToString("\n")
        heldDraft = ""
        candidate = null
        pending = null
        speaking = null
        return listOf(Action.DiscardSpeech, Action.EndSession)
    }
}

/** 语音所在对话的任务：没有 / 在跑 / 暂停（含你碰屏幕后的停手）。 */
internal enum class VoiceTaskState { NONE, RUNNING, PAUSED }
