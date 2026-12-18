package io.github.jackwener.dsh.core.session

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import io.github.jackwener.dsh.R
import io.github.jackwener.dsh.core.data.SessionEntity
import io.github.jackwener.dsh.core.platform.NotificationText
import io.github.jackwener.dsh.core.platform.Notifications

/**
 * What SessionStore announces for a conversation (#43): who may notify ([SessionVisibility]), the title
 * (the conversation's), the text (readable, never a payload) and the slot (one per conversation).
 *
 * 免打扰 ([SessionEntity.muted]) silences finished turns only. A card that blocks the run until the user
 * answers (approval, question, permission, takeover, unlock) still notifies: otherwise the task would
 * just sit there until its wait times out, which muting a chatty conversation never asked for.
 */
object SessionNotices {
    /** Posts [last]'s outcome for [sessionId] (the app is in the background); false when it must stay silent. */
    fun turnFinished(context: Context, sessionId: String, row: SessionEntity?, liveTitle: String, last: Turn?): Boolean {
        // No row = a plugin's background session; a subagent speaks through its root conversation.
        if (row == null || !SessionVisibility.userFacing(sessionId, row) || row.muted) return false
        // A failed / stopped turn has no reply: the conversation shows why; there is no "done" to announce.
        val reply = last?.reply ?: return false
        val summary = NotificationText.summary(reply.text)
        val text = when {
            last.endReason?.continuable != true -> summary ?: context.getString(R.string.notif_done_generic)
            summary != null -> context.getString(R.string.notify_not_finished, summary)
            else -> context.getString(R.string.notif_not_finished_generic)
        }
        Notifications.postSession(context, Notifications.CHANNEL_TASKS, sessionId, title(context, row, liveTitle), text)
        return true
    }

    /**
     * A card in [owner] waits for the user: "[headline]：[detail]" in the conversation's slot [id] (also
     * when muted, see above). False for a session that is not the user's.
     */
    fun waiting(context: Context, owner: String, row: SessionEntity?, liveTitle: String, headline: String, detail: String?,
                id: Int = Notifications.ID_SESSION, actions: List<Pair<String, PendingIntent>> = emptyList()): Boolean {
        if (!SessionVisibility.userFacing(owner, row)) return false
        val text = detail?.trim()?.takeIf { it.isNotEmpty() }?.let { context.getString(R.string.notif_attention, headline, it) } ?: headline
        Notifications.postSession(context, Notifications.CHANNEL_ATTENTION, owner, title(context, row, liveTitle), text, id, actions)
        return true
    }

    /** 允许一次 / 拒绝 for the approval [approvalKey], answering the same card as in the app. */
    fun approvalActions(context: Context, approvalKey: String): List<Pair<String, PendingIntent>> =
        listOf(ApprovalOutcome.AllowOnce to R.string.allow_once, ApprovalOutcome.Reject to R.string.reject).map { (outcome, label) ->
            context.getString(label) to PendingIntent.getBroadcast(context, "live-approval:$approvalKey:$outcome".hashCode(),
                Intent(context, LiveApprovalReceiver::class.java)
                    .setData(Uri.fromParts("dsh-live-approval", "$approvalKey/$outcome", null))
                    .putExtra(LiveApprovalReceiver.EXTRA_KEY, approvalKey)
                    .putExtra(LiveApprovalReceiver.EXTRA_OUTCOME, outcome.name),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }

    /**
     * The running turn's Live Update (灵动岛): [step] is what it is doing now (or 等待确认 while a card
     * blocks it), the chip counts up from [startedAt]. Caller (SessionStore) decides the session may
     * show one and de-duplicates unchanged steps.
     */
    fun live(context: Context, sessionId: String, liveTitle: String, step: String, startedAt: Long, approvalKey: String?) {
        // An approval waits: answer it from the island, no need to open the app.
        // No 取消 on the island: too easy to mis-tap; stopping stays in the app.
        val actions = approvalKey?.let { approvalActions(context, it) } ?: emptyList()
        Notifications.postLive(context, sessionId, title(context, null, liveTitle), step, startedAt, actions)
    }

    /** The finished turn's island: stays a minute showing [text] (任务已完成), tap opens the conversation. */
    fun liveFinished(context: Context, sessionId: String, liveTitle: String, text: String, shortText: String, vibrate: Boolean) =
        Notifications.postLiveDone(context, sessionId, title(context, null, liveTitle), text, shortText, vibrate)

    fun liveDone(context: Context, sessionId: String) = Notifications.cancelLive(context, sessionId)

    /** The conversation's title as the list shows it; the app name before it has one. */
    fun title(context: Context, row: SessionEntity?, liveTitle: String): String =
        liveTitle.ifBlank { row?.title.orEmpty() }.ifBlank { context.getString(R.string.app_name) }
}
