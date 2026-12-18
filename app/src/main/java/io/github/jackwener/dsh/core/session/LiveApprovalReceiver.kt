package io.github.jackwener.dsh.core.session

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

/** The Live Update's 允许一次 / 拒绝 buttons while an approval waits: same answer as the in-app card. */
@AndroidEntryPoint
class LiveApprovalReceiver : BroadcastReceiver() {
    @Inject lateinit var store: dagger.Lazy<SessionStore>

    override fun onReceive(context: Context, intent: Intent) {
        val key = intent.getStringExtra(EXTRA_KEY) ?: return
        val outcome = runCatching { ApprovalOutcome.valueOf(intent.getStringExtra(EXTRA_OUTCOME) ?: "") }.getOrNull() ?: return
        store.get().answerApproval(key, outcome)
    }

    companion object {
        const val EXTRA_KEY = "requestKey"
        const val EXTRA_OUTCOME = "outcome"
    }
}
