package io.github.jackwener.dsh.core.session

import android.content.Context
import android.net.Uri
import io.github.jackwener.dsh.R
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * The island's step lines, in plain Chinese: what the agent is doing, one line per step.
 * Never the raw reasoning text (usually English) and never the arguments JSON — a tool line is
 * its Chinese name plus the one key detail a person would want (打开应用：QQ, 点击：“发送”),
 * distilled from the arguments, not dumped.
 */
object LiveStepText {

    /** "正在执行：等待屏幕" / "已完成：打开应用（QQ）" for one tool block, by its state. */
    fun toolLine(context: Context, tool: Block.Tool): String {
        val what = labelWithDetail(context, tool.name, tool.args)
        val res = when (tool.state) {
            ToolState.Running -> R.string.live_step_running
            ToolState.Done -> R.string.live_step_done
            ToolState.Error -> R.string.live_step_failed
            ToolState.Rejected -> R.string.live_step_rejected
            ToolState.Stopped -> R.string.live_step_stopped
        }
        return context.getString(res, what)
    }

    /** "等待审批：打开应用（QQ）" — short on purpose, so the 允许一次 / 拒绝 buttons stay in view. */
    fun approvalLine(context: Context, approval: PendingApproval): String {
        val args = approval.arguments?.let {
            runCatching { kotlinx.serialization.json.Json.parseToJsonElement(it) as? JsonObject }.getOrNull()
        }
        return context.getString(R.string.live_approval_step, labelWithDetail(context, approval.toolName, args))
    }

    /** Chinese tool name, plus its key detail in brackets when there is one. */
    fun labelWithDetail(context: Context, name: String, args: JsonObject?): String {
        val label = toolLabel(context, name)
        val detail = detail(context, name, args) ?: return label
        return context.getString(R.string.live_step_detail, label, detail)
    }

    /** The tool's Chinese name (the conversation's tool titles); unknown tools keep a readable name. */
    fun toolLabel(context: Context, name: String): String {
        val res = when (name) {
            "read", "file_read", "read_image" -> R.string.tool_read
            "file_stat" -> R.string.tool_file_stat
            "file_list" -> R.string.tool_file_list
            "grep" -> R.string.tool_grep
            "glob", "file_search" -> R.string.tool_glob
            "edit", "str_replace_editor" -> R.string.tool_edit
            "write", "file_write" -> R.string.tool_write
            "file_mkdir" -> R.string.tool_file_mkdir
            "file_move" -> R.string.tool_file_move
            "file_delete" -> R.string.tool_file_delete
            "archive_create" -> R.string.tool_archive_create
            "archive_extract" -> R.string.tool_archive_extract
            "bash", "pwsh", "shell" -> R.string.tool_bash
            "adb_shell" -> R.string.tool_adb_shell
            "web_search" -> R.string.tool_web_search
            "web_fetch" -> R.string.tool_web_fetch
            "todo_write" -> R.string.tool_todo
            "ask_user_question" -> R.string.tool_ask
            "screen_read" -> R.string.tool_screen_read
            "screen_capture" -> R.string.tool_screen_capture
            "screen_tap" -> R.string.tool_screen_tap
            "screen_swipe" -> R.string.tool_screen_swipe
            "screen_scroll" -> R.string.tool_screen_scroll
            "screen_set_wheel" -> R.string.tool_screen_set_wheel
            "screen_type" -> R.string.tool_screen_type
            "screen_key" -> R.string.tool_screen_key
            "screen_wait" -> R.string.tool_screen_wait
            "app_list" -> R.string.tool_app_list
            "app_info" -> R.string.tool_app_info
            "app_guide" -> R.string.tool_app_guide
            "app_note" -> R.string.tool_app_note
            "app_launch" -> R.string.tool_app_launch
            "app_open_link" -> R.string.tool_app_open_link
            "app_send_intent" -> R.string.tool_app_send_intent
            "share_to_app" -> R.string.tool_share
            "device_status" -> R.string.tool_device_status
            "location_get" -> R.string.tool_location
            "sound_mode" -> R.string.tool_sound_mode
            "volume_set" -> R.string.tool_volume
            "dnd_set" -> R.string.tool_dnd
            "brightness_set" -> R.string.tool_brightness
            "flashlight" -> R.string.tool_flashlight
            "alarm_set" -> R.string.tool_alarm
            "alarm_show" -> R.string.tool_alarm_show
            "wifi_toggle" -> R.string.tool_wifi
            "bluetooth_toggle" -> R.string.tool_bluetooth
            "mobile_data_toggle" -> R.string.tool_mobile_data
            "setting_put" -> R.string.tool_setting_put
            "setting_get" -> R.string.tool_setting_get
            "notification_list" -> R.string.tool_notif_list
            "notification_dismiss" -> R.string.tool_notif_dismiss
            "notification_open" -> R.string.tool_notif_open
            "notification_reply" -> R.string.tool_notif_reply
            "contacts_search" -> R.string.tool_contacts
            "sms_read" -> R.string.tool_sms_read
            "sms_send" -> R.string.tool_sms_send
            "call_log_read" -> R.string.tool_call_log
            "calendar_read" -> R.string.tool_calendar_read
            "calendar_add" -> R.string.tool_calendar_add
            "calendar_new_event" -> R.string.tool_calendar_new_event
            "browser_open" -> R.string.tool_browser_open
            "browser_read" -> R.string.tool_browser_read
            "browser_click" -> R.string.tool_browser_click
            "browser_type" -> R.string.tool_browser_type
            "browser_scroll" -> R.string.tool_browser_scroll
            "browser_back" -> R.string.tool_browser_back
            "browser_screenshot" -> R.string.tool_browser_screenshot
            "clipboard_get" -> R.string.tool_clip_get
            "clipboard_set" -> R.string.tool_clip_set
            "media_control" -> R.string.tool_media
            "rule_create" -> R.string.tool_rule_create
            "rule_list" -> R.string.tool_rule_list
            "rule_update" -> R.string.tool_rule_update
            "rule_delete" -> R.string.tool_rule_delete
            "schedule_create", "schedule_update", "schedule_delete", "schedule_list" -> R.string.tool_schedule
            "skill" -> R.string.tool_skill
            "load_tools" -> R.string.tool_load_tools
            "hand_to_user" -> R.string.tool_hand_to_user
            else -> if ("agent" in name || "subagent" in name || name == "send_message") R.string.tool_subagent else 0
        }
        return if (res != 0) context.getString(res) else name.replace('_', ' ')
    }

    private fun JsonObject.str(k: String) = (this[k] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

    /** One short human detail from the arguments, or null. Never raw JSON, never a payload. */
    private fun detail(context: Context, name: String, a: JsonObject?): String? {
        a ?: return null
        val raw: String? = when (name) {
            // The app's own name (QQ), not its package id.
            "app_launch", "app_info", "share_to_app" -> a.str("package")?.let { appLabel(context, it) ?: it }
            "app_guide", "app_note" -> a.str("app")?.let { appLabel(context, it) ?: it } ?: a.str("text")
            "load_tools" -> (a["names"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                ?.map { groupLabel(context, it) }?.distinct()?.joinToString("、")
            "screen_tap" -> a.str("text")?.let { "“$it”" }
            "screen_type", "browser_type", "clipboard_set" -> a.str("text")?.let { "“$it”" }
            "screen_key" -> a.str("key")?.let { keyLabel(context, it) }
            "screen_scroll", "browser_scroll" -> a.str("direction")?.let { directionLabel(context, it) }
            "screen_set_wheel" -> a.str("value")?.let { "“$it”" }
            "bash", "pwsh", "shell", "adb_shell" -> a.str("command")?.lineSequence()?.firstOrNull()
            "read", "write", "edit", "str_replace_editor", "read_image",
            "file_list", "file_stat", "file_read", "file_write", "file_mkdir", "file_delete",
            "archive_create", "archive_extract" -> (a.str("path") ?: a.str("file_path"))?.substringAfterLast('/')
            "file_move" -> a.str("path")?.substringAfterLast('/')
            "grep", "glob", "file_search", "app_list", "contacts_search", "web_search" -> a.str("query") ?: a.str("pattern")
            "web_fetch", "browser_open" -> a.str("url")?.let { host(it) ?: it }
            "app_open_link" -> a.str("uri")?.let { host(it) ?: it }
            "sms_send" -> a.str("to")
            "calendar_new_event", "calendar_add" -> a.str("title")
            "alarm_set" -> a.str("hour")?.let { h -> "%02d:%02d".format(h.toIntOrNull() ?: 0, a.str("minute")?.toIntOrNull() ?: 0) }
            "volume_set", "brightness_set" -> a.str("percent")?.let { "$it%" }
            "wifi_toggle", "bluetooth_toggle", "mobile_data_toggle", "flashlight", "dnd_set" ->
                a.str("on")?.let { context.getString(if (it == "true") R.string.on else R.string.off) } ?: a.str("mode")
            "media_control" -> a.str("action")?.let { mediaLabel(context, it) }
            "hand_to_user" -> a.str("reason")?.takeIf { hasCjk(it) }
            "notification_reply" -> a.str("text")?.let { "“$it”" }
            else -> listOf("query", "title", "app", "name").firstNotNullOfOrNull { a.str(it) }
        }
        return raw?.let(::clean)
    }

    private fun clean(s: String): String? {
        val t = s.replace(Regex("\\s+"), " ").trim().trim('{', '}', '[', ']')
        if (t.isEmpty() || t.startsWith("{\"") || t.startsWith("[{")) return null
        return if (t.length <= 40) t else t.take(39).trimEnd() + "…"
    }

    private fun appLabel(context: Context, pkg: String): String? = runCatching {
        val pm = context.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
    }.getOrNull()?.takeIf { it.isNotBlank() && it != pkg }

    private fun host(url: String): String? = runCatching { Uri.parse(url).host }.getOrNull()

    private fun hasCjk(s: String) = s.any { it in '一'..'鿿' }

    /** Deferred-tool groups (load_tools names) in Chinese. */
    private fun groupLabel(context: Context, group: String): String {
        val res = when (group) {
            "apps", "app" -> R.string.live_group_apps
            "screen" -> R.string.live_group_screen
            "system", "device" -> R.string.live_group_system
            "comms", "messages", "sms", "contacts", "calendar" -> R.string.live_group_comms
            "browser", "web" -> R.string.live_group_browser
            "files", "file" -> R.string.live_group_files
            "notifications", "notification" -> R.string.live_group_notifications
            "media" -> R.string.live_group_media
            "rules", "automation", "schedule" -> R.string.live_group_rules
            "clipboard" -> R.string.live_group_clipboard
            else -> 0
        }
        return if (res != 0) context.getString(res) else group.replace('_', ' ')
    }

    private fun keyLabel(context: Context, key: String): String {
        val res = when (key.lowercase()) {
            "back" -> R.string.live_key_back
            "home" -> R.string.live_key_home
            "recents", "recent", "overview" -> R.string.live_key_recents
            "enter" -> R.string.live_key_enter
            else -> 0
        }
        return if (res != 0) context.getString(res) else key
    }

    private fun directionLabel(context: Context, direction: String): String {
        val res = when (direction.lowercase()) {
            "up" -> R.string.live_dir_up
            "down" -> R.string.live_dir_down
            "left" -> R.string.live_dir_left
            "right" -> R.string.live_dir_right
            else -> 0
        }
        return if (res != 0) context.getString(res) else direction
    }

    private fun mediaLabel(context: Context, action: String): String {
        val res = when (action.lowercase()) {
            "play" -> R.string.live_media_play
            "pause" -> R.string.live_media_pause
            "next" -> R.string.live_media_next
            "previous", "prev" -> R.string.live_media_previous
            "stop" -> R.string.live_media_stop
            else -> 0
        }
        return if (res != 0) context.getString(res) else action
    }
}
