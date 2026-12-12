package dev.omalauncher.linux

import dev.omalauncher.widgets.lang.Json
import dev.omalauncher.widgets.lang.Obj
import dev.omalauncher.widgets.lang.Str
import dev.omalauncher.widgets.lang.Value

enum class AgentPhase(
    val word: String,
) {
    Running("running"),
    Input("input"),
    Permission("permission"),
    Done("done"),
}

sealed interface AgentMessage {
    data class Report(
        val agent: String,
        val pids: List<Int>,
        val waits: Boolean,
        val payload: String,
    ) : AgentMessage

    companion object {
        val ID = Regex("[0-9A-Za-z_-]{1,64}")

        fun parse(text: String): AgentMessage? {
            val lines = text.split('\n', limit = 5)
            return when (lines[0].trim()) {
                "report" -> {
                    if (lines.size < 5) return null
                    val agent = lines[1].trim().takeIf { ID.matches(it) } ?: return null
                    val pids = lines[2].trim().split(' ').mapNotNull { it.toIntOrNull() }.filter { it > 0 }
                    Report(agent, pids, lines[3].trim() == "wait", lines[4])
                }
                else -> null
            }
        }
    }
}

data class AgentEvent(
    val kind: Kind,
    val session: String?,
    val summary: String?,
    val cwd: String?,
) {
    enum class Kind {
        Start,
        Prompt,
        Tool,
        ToolDone,
        Permission,
        PermissionPrompt,
        Input,
        Done,
        End,
    }

    companion object {
        const val SUMMARY_MAX = 240

        fun parse(payload: String): AgentEvent? {
            val json = runCatching { Json.parse(payload.trim()) }.getOrNull() as? Obj ?: return null
            val f = json.fields
            val cwd = f.text("cwd")
            if (f.text("type") == "agent-turn-complete") {
                return AgentEvent(Kind.Done, f.text("thread-id"), clip(f.text("last-assistant-message")), cwd)
            }
            val event = f.text("hook_event_name") ?: f.text("hookEventName") ?: return null
            val session = f.text("session_id") ?: f.text("conversationId")
            return when (event) {
                "SessionStart" -> AgentEvent(Kind.Start, session, null, cwd)
                "UserPromptSubmit", "PreInvocation" -> AgentEvent(Kind.Prompt, session, clip(f.text("prompt") ?: f.text("lastUserInput")), cwd)
                "PreToolUse" -> AgentEvent(Kind.Tool, session, toolSummary(f), cwd)
                "PostToolUse" -> AgentEvent(Kind.ToolDone, session, toolSummary(f), cwd)
                "PostInvocation" -> AgentEvent(Kind.ToolDone, session, null, cwd)
                "PermissionRequest" -> AgentEvent(Kind.Permission, session, toolSummary(f) ?: clip(f.text("message")), cwd)
                "Notification" -> {
                    val type = f.text("notification_type")
                    val kind =
                        when (type) {
                            "permission_prompt" -> Kind.PermissionPrompt
                            "idle_prompt", "elicitation_dialog" -> Kind.Input
                            else -> Kind.Input
                        }
                    AgentEvent(kind, session, clip(f.text("message") ?: f.text("title")), cwd)
                }
                "Stop" -> {
                    val stopNote =
                        f.text("last_assistant_message")
                            ?: f.text("stop_hook_reason")
                            ?: f.text("error")
                            ?: when (f.text("terminationReason")) {
                                "ERROR" -> "error"
                                "USER_CANCELED" -> "canceled"
                                else -> f.text("lastUserInput")
                            }
                    AgentEvent(Kind.Done, session, clip(stopNote), cwd)
                }
                "SessionEnd" -> AgentEvent(Kind.End, session, null, cwd)
                else -> null
            }
        }

        private fun toolSummary(f: Map<String, Value>): String? {
            val call = (f["toolCall"] as? Obj)?.fields
            val name = f.text("tool_name") ?: call?.text("name") ?: return null
            val input = (f["tool_input"] as? Obj) ?: (call?.get("args") as? Obj)
            val detail =
                input?.fields?.let {
                    it.text("command")
                        ?: it.text("CommandLine")
                        ?: it.text("file_path")
                        ?: it.text("path")
                        ?: it.text("Path")
                        ?: it.text("pattern")
                        ?: it.text("url")
                        ?: it.text("Url")
                        ?: it.text("query")
                        ?: it.text("Query")
                        ?: it.text("Description")
                        ?: it.text("toolSummary")
                }
            return clip(if (detail != null) "$name: $detail" else name)
        }

        private fun clip(text: String?): String? =
            text?.replace(Regex("\\s+"), " ")?.trim()?.takeIf { it.isNotEmpty() }?.let {
                if (it.length > SUMMARY_MAX) it.take(SUMMARY_MAX - 1) + "…" else it
            }

        private fun Map<String, Value>.text(key: String): String? = (this[key] as? Str)?.v?.takeIf { it.isNotBlank() }
    }
}

data class AgentRequest(
    val id: String,
    val summary: String?,
    val askedAt: Long,
)

data class AgentSession(
    val id: Int,
    val key: String,
    val agent: String,
    val phase: AgentPhase,
    val summary: String?,
    val cwd: String?,
    val since: Long,
    val updatedAt: Long,
    val request: AgentRequest? = null,
    val pids: List<Int> = emptyList(),
)

class AgentSessionModel {
    private val sessions = LinkedHashMap<String, AgentSession>()
    private var nextId = 1

    fun all(): List<AgentSession> = sessions.values.toList()

    fun byId(id: Int): AgentSession? = sessions.values.firstOrNull { it.id == id }

    fun apply(
        agent: String,
        event: AgentEvent,
        pids: List<Int>,
        requestId: String?,
        now: Long,
    ): Pair<AgentSession?, Boolean> {
        val key = "$agent:${event.session ?: pids.lastOrNull() ?: "default"}"
        val existing = sessions[key]
        if (event.kind == AgentEvent.Kind.End) {
            sessions.remove(key)
            return existing to false
        }
        val phase =
            when (event.kind) {
                AgentEvent.Kind.Start, AgentEvent.Kind.Prompt, AgentEvent.Kind.Tool, AgentEvent.Kind.ToolDone -> AgentPhase.Running
                AgentEvent.Kind.Permission, AgentEvent.Kind.PermissionPrompt -> AgentPhase.Permission
                AgentEvent.Kind.Input -> AgentPhase.Input
                AgentEvent.Kind.Done -> AgentPhase.Done
                AgentEvent.Kind.End -> AgentPhase.Done
            }
        val request =
            when {
                event.kind == AgentEvent.Kind.Permission && requestId != null -> AgentRequest(requestId, event.summary, now)
                event.kind in setOf(AgentEvent.Kind.Prompt, AgentEvent.Kind.Tool, AgentEvent.Kind.ToolDone, AgentEvent.Kind.Done) -> null
                else -> existing?.request
            }
        val alert =
            phase == AgentPhase.Permission ||
                (phase == AgentPhase.Done && existing?.phase != AgentPhase.Done) ||
                (phase == AgentPhase.Input && existing?.phase != AgentPhase.Input)
        val updated =
            AgentSession(
                id = existing?.id ?: nextId++,
                key = key,
                agent = agent,
                phase = phase,
                summary = event.summary ?: existing?.summary,
                cwd = event.cwd ?: existing?.cwd,
                since = if (existing == null || existing.phase != phase) now else existing.since,
                updatedAt = now,
                request = request,
                pids = if (pids.isNotEmpty()) pids else existing?.pids.orEmpty(),
            )
        sessions[key] = updated
        return updated to alert
    }

    fun resolve(
        requestId: String,
        now: Long,
    ): AgentSession? {
        val session = sessions.values.firstOrNull { it.request?.id == requestId } ?: return null
        val updated = session.copy(phase = AgentPhase.Running, request = null, updatedAt = now)
        sessions[session.key] = updated
        return updated
    }

    fun removeById(id: Int) {
        val key = sessions.values.firstOrNull { it.id == id }?.key ?: return
        sessions.remove(key)
    }

    fun clear() = sessions.clear()
}
