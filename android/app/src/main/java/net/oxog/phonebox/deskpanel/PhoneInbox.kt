package net.oxog.phonebox.deskpanel

import android.app.Notification
import android.content.Context
import android.os.Build
import android.os.Parcelable
import android.service.notification.StatusBarNotification
import org.json.JSONArray
import org.json.JSONObject

/**
 * The phone's own call and unread messages for the Notifications widget (fork). Read from the notifications Android shows
 * right now through the notification listener PhoneBox already has; shown on this phone only, nothing is sent or stored.
 * A message counts as unread while its notification is there (opening the chat or swiping it away removes it).
 */
object PhoneInbox {
    /** Messengers counted even when their notifications carry no "message" category. */
    private val MESSENGERS = setOf(
        "com.whatsapp", "com.whatsapp.w4b", "com.instagram.android", "co.hinge.app", "com.snapchat.android",
        "org.telegram.messenger", "org.thoughtcrime.securesms", "com.facebook.orca", "com.google.android.apps.messaging",
        "com.android.mms", "com.discord", "com.tinder", "com.bumble.app", "com.Slack", "com.microsoft.teams",
        "com.linkedin.android", "com.viber.voip", "jp.naver.line.android", "com.google.android.gm", "ch.threema.app",
    )

    fun json(context: Context): String {
        if (!PhoneNotificationListener.connected) return """{"access":false}"""
        val active = PhoneNotificationListener.active().filter { it.packageName != context.packageName }
        val out = JSONObject().put("access", true)
        active.firstOrNull { isCall(it) }?.let { out.put("call", call(it)) }
        val apps = JSONArray()
        active.filter { isMessage(it) }.groupBy { it.packageName }
            .map { (pkg, list) -> app(context, pkg, list) }
            .sortedByDescending { it.optLong("at") }
            .forEach { apps.put(it) }
        return out.put("apps", apps).toString()
    }

    /** Opens what the newest notification of [pkg] opens (the chat), or the app. */
    fun open(context: Context, pkg: String) {
        val newest = PhoneNotificationListener.active().filter { it.packageName == pkg }.maxByOrNull { it.postTime }
        try { newest?.notification?.contentIntent?.send(); if (newest?.notification?.contentIntent != null) return } catch (_: Exception) {}
        context.packageManager.getLaunchIntentForPackage(pkg)?.let { context.startActivity(it) }
    }

    private fun isCall(s: StatusBarNotification): Boolean {
        val n = s.notification ?: return false
        return n.category == Notification.CATEGORY_CALL && (n.flags and Notification.FLAG_ONGOING_EVENT != 0 || n.fullScreenIntent != null)
    }

    private fun isMessage(s: StatusBarNotification): Boolean {
        val n = s.notification ?: return false
        if (n.flags and Notification.FLAG_ONGOING_EVENT != 0) return false
        return s.packageName in MESSENGERS || n.category == Notification.CATEGORY_MESSAGE
    }

    @Suppress("DEPRECATION")
    private fun call(s: StatusBarNotification): JSONObject {
        val n = s.notification
        val x = n.extras
        val person = if (Build.VERSION.SDK_INT >= 28) runCatching { x.getParcelable<android.app.Person>("android.callPerson")?.name?.toString() }.getOrNull() else null
        val name = person ?: x.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: ""
        val incoming = x.getInt("android.callType", 0) == 1 || (n.fullScreenIntent != null && (n.actions?.size ?: 0) >= 2)
        return JSONObject().put("name", name).put("text", x.getCharSequence(Notification.EXTRA_TEXT)?.toString() ?: "")
            .put("incoming", incoming).put("since", if (x.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER)) n.`when` else 0L)
            .put("pkg", s.packageName)
    }

    @Suppress("DEPRECATION")
    private fun app(context: Context, pkg: String, list: List<StatusBarNotification>): JSONObject {
        val items = list.filter { it.notification.flags and Notification.FLAG_GROUP_SUMMARY == 0 }.ifEmpty { list }
        var count = 0
        val who = LinkedHashSet<String>()
        for (s in items) {
            val x = s.notification.extras
            val msgs = runCatching { x.getParcelableArray(Notification.EXTRA_MESSAGES) as Array<Parcelable>? }.getOrNull()
            count += maxOf(msgs?.size ?: 0, s.notification.number, 1)
            (x.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE) ?: x.getCharSequence(Notification.EXTRA_TITLE))
                ?.toString()?.takeIf { it.isNotBlank() }?.let { who.add(it) }
        }
        val newest = items.maxByOrNull { it.postTime }!!
        val nx = newest.notification.extras
        val text = (nx.getCharSequence(Notification.EXTRA_TEXT) ?: "").toString().take(90)
        val label = runCatching { context.packageManager.getApplicationLabel(context.packageManager.getApplicationInfo(pkg, 0)).toString() }.getOrDefault(pkg)
        return JSONObject().put("pkg", pkg).put("label", label).put("count", count)
            .put("who", JSONArray(who.take(3))).put("text", text).put("at", newest.postTime)
            .put("icon", AppIcons.base64(context, pkg) ?: "")
    }
}
