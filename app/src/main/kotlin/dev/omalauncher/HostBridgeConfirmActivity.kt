package dev.omalauncher

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.res.stringResource
import dev.omalauncher.system.AppLanguage
import dev.omalauncher.ui.ConfirmDialog
import dev.omalauncher.ui.KeyIndicated
import dev.omalauncher.ui.LauncherDirection
import dev.omalauncher.ui.Palette
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

class HostBridgeConfirmActivity : ComponentActivity() {
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(newBase)
        AppLanguage.applyTo(this)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (application !is App || pending == null) {
            finish()
            return
        }
        val summary = intent.getStringExtra(EXTRA_SUMMARY).orEmpty()
        if (summary.isBlank()) {
            answer(false)
            finish()
            return
        }
        setContent {
            KeyIndicated {
                LauncherDirection {
                    ConfirmDialog(
                        title = stringResource(R.string.host_bridge_confirm_title),
                        message = summary,
                        confirm = stringResource(R.string.host_bridge_confirm_allow),
                        confirmColor = Palette.accent,
                        onDismiss = {
                            answer(false)
                            finish()
                        },
                        onConfirm = {
                            answer(true)
                            finish()
                        },
                    )
                }
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (isFinishing) answer(false)
    }

    companion object {
        private const val EXTRA_SUMMARY = "summary"
        private const val TIMEOUT_MS = 60_000L
        private val mutex = Mutex()

        @Volatile private var pending: CompletableDeferred<Boolean>? = null

        suspend fun request(
            context: Context,
            summary: String,
        ): Boolean =
            mutex.withLock {
                val deferred = CompletableDeferred<Boolean>()
                pending = deferred
                try {
                    val intent =
                        Intent(context, HostBridgeConfirmActivity::class.java)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            .putExtra(EXTRA_SUMMARY, summary)
                    runCatching { context.startActivity(intent) }.onFailure { return false }
                    withTimeoutOrNull(TIMEOUT_MS) { deferred.await() } ?: false
                } finally {
                    pending = null
                }
            }

        private fun answer(allowed: Boolean) {
            pending?.complete(allowed)
            pending = null
        }
    }
}
