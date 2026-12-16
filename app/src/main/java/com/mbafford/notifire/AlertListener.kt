package com.mbafford.notifire

import android.app.Notification
import android.content.Context
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log

class AlertListener : NotificationListenerService() {

    companion object {
        @Volatile private var instance: AlertListener? = null

        /** The source notification as it is now, or null if it's gone (or the listener isn't connected). */
        fun current(key: String): StatusBarNotification? =
            runCatching { instance?.getActiveNotifications(arrayOf(key))?.firstOrNull() }.getOrNull()
    }

    override fun onListenerDisconnected() {
        instance = null
    }

    override fun onListenerConnected() {
        instance = this
        if (!Store.captureActive(this)) Store.pruneRecent(this)
        // Seed the recent list with whatever is already showing (from apps we care about).
        activeNotifications?.forEach { record(it) }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        val seen = record(sbn) ?: return
        val actions = sbn.notification.actions.orEmpty()
            .filter { it.remoteInputs.isNullOrEmpty() && it.actionIntent != null }
            .map { it.title.toString() to it.actionIntent }
        // Some apps (OneLogin) post different kinds of button depending on lock state; log which.
        Log.i("NotiFire", "posted ${sbn.packageName} buttons=" + actions.joinToString { (label, pi) ->
            "$label:" + when { pi.isActivity -> "activity"; pi.isBroadcast -> "broadcast"; pi.isService -> "service"; else -> "other" }
        })

        // A text-message code rule: the code, or a note that Android hid the message from us.
        val codeRule = Store.rules(this).firstOrNull { it.showCode && it.matches(seen) }
        val code = codeRule?.let { Codes.find(seen.codeText) }
        if (codeRule != null) {
            val redacted = code == null && Codes.isRedacted(seen.matchText)
            Log.i("NotiFire", "text code from ${sbn.packageName}: " +
                when { code != null -> "found (${code.length} chars)"; redacted -> "hidden by Android (grant RECEIVE_SENSITIVE_NOTIFICATIONS)"; else -> "none" })
            // Some senders text the same code from two numbers at once (EDerm): one alert is enough.
            if (code != null && Alerter.active?.code == code && !Alerter.isActive(sbn.key)) {
                Log.i("NotiFire", "same code already on screen; not alerting again")
                return
            }
            // A new message in the same conversation is a new alert, not an update of the old one.
            if (code != null && Alerter.isActive(sbn.key) && Alerter.active?.code != code) Alerter.stop(this)
        }

        // The notification we're already alerting on changed (e.g. new buttons): refresh the alert.
        if (Alerter.isActive(sbn.key)) {
            Alerter.update(sbn.key, seen.title, seen.text, sbn.notification.contentIntent, actions)
            return
        }

        val rule = Store.rules(this).firstOrNull { it.matches(seen) } ?: return
        val alert = {
            // Code alerts are judged by the code: a conversation's notification keeps its buttons.
            val sig = if (rule.showCode) "code:${code ?: seen.matchText}" else null
            if (Alerter.shouldAlert(sbn.key, seen.title, seen.text, actions, sig)) {
                val text = if (rule.showCode && seen.latest.isNotBlank()) seen.latest else seen.text
                Alerter.start(this, rule, sbn.key, seen.title, text, sbn.notification.contentIntent, actions, user = sbn.user, code = code)
            }
        }

        // Press a "show me the real buttons" button first and alert on the updated notification.
        // Only once per notification; if no update arrives soon, alert on this version anyway.
        val target = rule.autoPressTarget(actions.map { it.first })
        if (target != null && Alerter.markAutoPressed(sbn.key)) {
            val sent = runCatching { actions.first { it.first == target }.second.send() }
                .onFailure { Log.w("NotiFire", "auto-press \"$target\" failed", it) }
                .isSuccess
            Log.i("NotiFire", "auto-pressed \"$target\" on ${sbn.packageName}: sent=$sent")
            if (sent) {
                Alerter.alertIfNoUpdate(sbn.key, alert)
                return
            }
        }
        Alerter.cancelPendingAlert(sbn.key)
        alert()
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        // Approved/denied/dismissed in the source app: stop ringing.
        Alerter.sourceRemoved(this, sbn.key)
    }

    private fun hasChildren(summary: StatusBarNotification): Boolean = runCatching {
        activeNotifications.orEmpty().any {
            it.key != summary.key && it.groupKey == summary.groupKey &&
                it.notification.flags and Notification.FLAG_GROUP_SUMMARY == 0
        }
    }.getOrDefault(true)

    private fun record(sbn: StatusBarNotification): Seen? {
        if (sbn.packageName == packageName) return null
        // Apps without a rule are ignored outright unless capture mode is on.
        if (!Store.wanted(this, sbn.packageName)) return null
        // A group summary usually repeats its children, so skip it, unless it's alone: Ally posts its
        // login request as a summary with no children.
        if (sbn.notification.flags and Notification.FLAG_GROUP_SUMMARY != 0 && hasChildren(sbn)) return null
        val seen = sbn.toSeen(this)
        // Code rules (a texting app): keep only messages with a code, not everyone's texts.
        val rules = Store.rules(this).filter { it.enabled && it.pkg == sbn.packageName }
        val codesOnly = rules.isNotEmpty() && rules.all { it.showCode } && !Store.captureActive(this)
        if (codesOnly && Codes.find(seen.codeText) == null && !Codes.isRedacted(seen.matchText)) return null
        return seen.also { Store.addRecent(this, it) }
    }
}

fun StatusBarNotification.toSeen(ctx: Context): Seen {
    val e = notification.extras
    val title = e.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
    val lines = e.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)?.joinToString("\n")
    val text = listOfNotNull(
        (e.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: e.getCharSequence(Notification.EXTRA_TEXT))?.toString(),
        lines,
        e.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString(),
    ).filter { it.isNotBlank() }.joinToString("\n")
    val actions = notification.actions.orEmpty().map { it.title.toString() }
    // Text messages come as MessagingStyle: the last message is the one that just arrived.
    val latest = e.getParcelableArray(Notification.EXTRA_MESSAGES, android.os.Parcelable::class.java)
        ?.let { Notification.MessagingStyle.Message.getMessagesFromBundleArray(it) }
        ?.lastOrNull()?.text?.toString().orEmpty()
    return Seen(packageName, appLabel(ctx, packageName), notification.channelId.orEmpty(), title, text, postTime, actions, latest)
}

fun appLabel(ctx: Context, pkg: String): String = runCatching {
    val pm = ctx.packageManager
    pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
}.getOrDefault(pkg)
