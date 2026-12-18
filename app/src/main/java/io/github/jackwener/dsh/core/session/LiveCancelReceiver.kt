package io.github.jackwener.dsh.core.session

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import javax.inject.Inject

/** The Live Update's 取消 button: same stop as the composer's 停止生成 (the SDK has no per-session cancel). */
@AndroidEntryPoint
class LiveCancelReceiver : BroadcastReceiver() {
    @Inject lateinit var store: dagger.Lazy<SessionStore>

    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        CoroutineScope(Dispatchers.Default).launch {
            try { runCatching { store.get().stop() } } finally { pending.finish() }
        }
    }
}
