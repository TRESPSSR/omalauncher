package dev.omalauncher

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.FileObserver
import android.system.Os
import android.util.Log
import dev.omalauncher.linux.AgentEvent
import dev.omalauncher.linux.AgentHooks
import dev.omalauncher.linux.AgentMessage
import dev.omalauncher.linux.AgentSessionModel
import dev.omalauncher.linux.Proot
import dev.omalauncher.theme.Style
import dev.omalauncher.theme.StyleStore
import dev.omalauncher.upgrade.Managed
import dev.omalauncher.upgrade.Policy
import dev.omalauncher.upgrade.writeAtomically
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class AgentStatus(
    private val context: Context,
    private val proot: Proot,
    private val style: StyleStore,
    private val scope: CoroutineScope,
    private val onFocusAgent: (String) -> Boolean,
) {
    private val inbox = File(proot.runtimeDir, INBOX)
    private val replies = File(proot.runtimeDir, REPLIES)
    private val notifications = AgentNotifications(context)
    private val model = AgentSessionModel()
    private var observer: FileObserver? = null
    private var linux = false

    val enabled get() = style.style[Style.AGENT_STATUS]

    fun managed(): List<Managed> =
        listOf(
            Managed.asset(context, "agent-status.sh", File(proot.rootfs, AgentHooks.HELPER.removePrefix("/")), Policy.Owned, executable = true),
        )

    fun linuxChanged(on: Boolean) {
        linux = on
        reconcile()
    }

    fun styleChanged() = reconcile()

    private fun reconcile() {
        val want = linux && enabled
        if (want) {
            scope.launch(Dispatchers.IO) {
                syncHooks(install = true)
                startWatching()
            }
        } else {
            stopWatching()
            synchronized(model) { model.clear() }
            notifications.cancelAll()
            if (linux) {
                scope.launch(Dispatchers.IO) { syncHooks(install = false) }
            }
        }
    }

    private fun syncHooks(install: Boolean) {
        val targets =
            listOf(
                Triple(File(proot.home, ".claude/settings.json"), "claude", if (install) AgentHooks.CLAUDE_EVENTS else emptyList()),
                Triple(File(proot.home, ".codex/hooks.json"), "codex", if (install) AgentHooks.CODEX_EVENTS else emptyList()),
            )
        for ((file, agent, events) in targets) {
            if (!install && !file.isFile) continue
            runCatching {
                val before = if (file.isFile) file.readText() else null
                val merged = AgentHooks.merge(before, agent, events) ?: return@runCatching
                file.parentFile?.mkdirs()
                writeAtomically(file, merged.toByteArray())
            }.onFailure { Log.w(TAG, "cannot update hooks in $file", it) }
        }
        val agyRoot = File(proot.home, ".gemini")
        val agyHooks = File(agyRoot, "config/hooks.json")
        if ((install && agyRoot.isDirectory) || (!install && agyHooks.isFile)) {
            runCatching {
                val before = if (agyHooks.isFile) agyHooks.readText() else null
                val merged = AgentHooks.mergeAntigravity(before, install) ?: return@runCatching
                agyHooks.parentFile?.mkdirs()
                writeAtomically(agyHooks, merged.toByteArray())
            }.onFailure { Log.w(TAG, "cannot update hooks in $agyHooks", it) }
        }
    }

    private fun startWatching() {
        inbox.mkdirs()
        runCatching { Os.chmod(inbox.path, "1777".toInt(8)) }
        replies.mkdirs()
        runCatching { Os.chmod(replies.path, "755".toInt(8)) }
        runCatching { replies.listFiles()?.forEach { it.delete() } }
        drain()
        if (observer != null) return
        val obs =
            object : FileObserver(inbox, CLOSE_WRITE or MOVED_TO) {
                override fun onEvent(
                    event: Int,
                    path: String?,
                ) {
                    if (path?.endsWith(".req") == true) {
                        scope.launch(Dispatchers.IO) { handleFile(File(inbox, path)) }
                    }
                }
            }
        obs.startWatching()
        observer = obs
    }

    private fun stopWatching() {
        observer?.stopWatching()
        observer = null
        runCatching { inbox.listFiles()?.forEach { it.delete() }; inbox.delete() }
        runCatching { replies.listFiles()?.forEach { it.delete() }; replies.delete() }
    }

    private fun drain() {
        inbox.listFiles { f -> f.name.endsWith(".req") }?.sortedBy { it.name }?.forEach(::handleFile)
    }

    private fun handleFile(file: File) {
        if (!file.isFile || file.length() > MAX_REQUEST) {
            file.delete()
            return
        }
        val text = runCatching { file.readText() }.getOrNull()
        val id = file.name.removeSuffix(".req")
        file.delete()
        if (text == null) return
        when (val msg = AgentMessage.parse(text)) {
            is AgentMessage.Report -> handleReport(id, msg)
            null -> {}
        }
    }

    private fun handleReport(
        requestId: String,
        report: AgentMessage.Report,
    ) {
        val event = AgentEvent.parse(report.payload) ?: return
        val (session, alert) =
            synchronized(model) {
                model.apply(report.agent, event, report.pids, if (report.waits) requestId else null, System.currentTimeMillis())
            }
        if (session == null) return
        if (event.kind == AgentEvent.Kind.End) {
            notifications.cancel(session.id)
        } else {
            notifications.post(session, alert = alert)
        }
    }

    fun answer(
        requestId: String,
        allow: Boolean,
        sessionId: Int,
    ) {
        scope.launch(Dispatchers.IO) {
            reply(requestId, if (allow) ALLOW else DENY)
            val updated = synchronized(model) { model.resolve(requestId, System.currentTimeMillis()) }
            if (updated != null) {
                notifications.post(updated, alert = false)
            } else if (sessionId > 0) {
                notifications.cancel(sessionId)
            }
        }
    }

    fun dismissed(sessionId: Int) {
        val pending = synchronized(model) { model.byId(sessionId)?.request?.id }
        synchronized(model) { model.removeById(sessionId) }
        if (pending != null) {
            scope.launch(Dispatchers.IO) { reply(pending, ASK) }
        }
    }

    fun open(sessionId: Int): Boolean {
        val session = synchronized(model) { model.byId(sessionId) } ?: return false
        return onFocusAgent(session.agent)
    }

    private fun reply(
        id: String,
        answer: String,
    ): Boolean {
        if (!AgentMessage.ID.matches(id)) return false
        val cutoff = System.currentTimeMillis() - REPLY_TTL_MS
        runCatching {
            replies.listFiles()?.forEach { f ->
                if (f.lastModified() < cutoff) f.delete()
            }
            replies.mkdirs()
            Os.chmod(replies.path, "755".toInt(8))
            val target = File(replies, "$id.ans")
            writeAtomically(target, "$answer\n".toByteArray())
            Os.chmod(target.path, "444".toInt(8))
        }.isSuccess.let { return it }
    }

    companion object {
        private const val TAG = "agent-status"
        const val INBOX = "agent-status"
        const val REPLIES = "agent-status-replies"
        private const val ALLOW = "allow"
        private const val DENY = "deny"
        private const val ASK = "ask"
        private const val MAX_REQUEST = 2L shl 20
        private const val REPLY_TTL_MS = 10 * 60_000L
    }
}

class AgentStatusReceiver : BroadcastReceiver() {
    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        val app = context.applicationContext as? App ?: return
        val status = app.runtime.agentStatus
        val id = intent.getIntExtra(AgentNotifications.EXTRA_SESSION, -1)
        when (intent.action) {
            AgentNotifications.ACTION_ALLOW, AgentNotifications.ACTION_DENY -> {
                val request = intent.getStringExtra(AgentNotifications.EXTRA_REQUEST) ?: return
                status.answer(request, intent.action == AgentNotifications.ACTION_ALLOW, id)
            }
            AgentNotifications.ACTION_DISMISS -> status.dismissed(id)
        }
    }
}

class AgentSessionActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = application as? App
        val id = intent.getIntExtra(AgentNotifications.EXTRA_SESSION, -1)
        if (app == null || !app.runtime.agentStatus.open(id)) {
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        finish()
    }
}
