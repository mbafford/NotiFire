package com.mbafford.notifire

import android.app.ActivityOptions
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.LauncherApps
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.UserHandle
import android.os.SystemClock
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.VibratorManager
import android.provider.Settings
import android.util.Log
import kotlin.math.roundToInt
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * Plays a short burst on the alarm stream (which silent mode and most DND settings leave alone)
 * and shows a full-screen alert over the lock screen.
 *
 * While the source notification still has buttons (a request is waiting), the alert stays up
 * until the notification goes away or loses its buttons, or the user presses Stop: either the
 * app's own screen or this alert should always be showing. Notifications without buttons
 * close after the rule's time, as before.
 */
object Alerter {
    private const val CHANNEL = "alerts"
    private const val QUIET_CHANNEL = "alert_status"
    private const val NOTIF_ID = 1
    private const val REALERT_AFTER_MS = 2 * 60_000L
    private const val AUTO_PRESS_WAIT_MS = 4_000L
    private const val CHECK_SCREEN_MS = 1_500L
    private const val CHECK_BACKGROUND_MS = 8_000L
    private const val RESHOW_AFTER_MS = 30_000L

    data class Active(
        val rule: Rule,
        val key: String,
        val title: String,
        val text: String,
        val silent: Boolean,
        /** What tapping the source notification does; null if it does nothing. */
        val contentIntent: PendingIntent?,
        /** The notification's own buttons (label to what pressing it sends), minus reply boxes. */
        val actions: List<Pair<String, PendingIntent>> = emptyList(),
        /** The profile the source notification came from (a work profile app is in another user). */
        val user: UserHandle = Process.myUserHandle(),
        /** One-time code found in a text message (rule.showCode), shown big with a Copy button. */
        val code: String? = null,
    ) {
        /** The notification had buttons when the alert started (a request with Approve/Deny style answers). */
        val hasButtons get() = actions.isNotEmpty()
    }

    /** Compose state, so the alert screen redraws when the notification updates. */
    var active: Active? by mutableStateOf(null)
        private set

    /** Called when the alert ends, so the full-screen activity can close itself. */
    var onStopped: (() -> Unit)? = null

    private val handler = Handler(Looper.getMainLooper())
    private var appCtx: Context? = null
    private var ringtone: Ringtone? = null
    private var savedAlarmVolume: Int? = null
    /** Per notification key: what we last alerted on and when (see [shouldAlert]). */
    private val alertedSig = mutableMapOf<String, Pair<String, Long>>()
    private val timeout = Runnable { timedOut() }
    private val soundDone = Runnable { appCtx?.let(::stopSound) }
    private val escalate = Runnable { escalateNow() }
    private val autoPressedAt = mutableMapOf<String, Long>()
    private val pendingAlerts = mutableMapOf<String, Runnable>()

    fun isActive(key: String) = active?.key == key

    /** The source notification changed while we're showing it: swap in its new text and buttons. */
    @Synchronized
    fun update(key: String, title: String, text: String, contentIntent: PendingIntent?, actions: List<Pair<String, PendingIntent>>) {
        val a = active?.takeIf { it.key == key } ?: return
        handler.removeCallbacks(timeout)
        active = a.copy(title = title, text = text, contentIntent = contentIntent, actions = actions)
        Log.i("NotiFire", "alert updated, buttons=${actions.map { it.first }}")
        // A request whose buttons went away was answered (OneLogin reposts "approved" with none).
        if (a.hasButtons && actions.isEmpty() && !a.rule.showCode) {
            Log.i("NotiFire", "request answered (buttons gone); closing alert")
            appCtx?.let(::stop)
            return
        }
        if (!a.rule.showCode) alertedSig[key] = signature(title, text, actions) to SystemClock.elapsedRealtime()
        handler.postDelayed(timeout, a.rule.durationSec * 1000L)
    }

    /** The rule's time is up (or the short wait after a press): close, unless a request is still waiting. */
    @Synchronized
    private fun timedOut() {
        val a = active ?: return
        val app = appCtx ?: return
        if (stillWaiting(a)) {
            Log.i("NotiFire", "time up but request still waiting; keeping alert")
            stopSound(app)
            return
        }
        stop(app)
    }

    /**
     * A button on the alert was pressed (and the alert screen closed). Judge it by the source
     * notification: after a moment, if it's gone or has no buttons, the request was answered;
     * if it's still there with buttons (or came straight back), tap the notification so the app
     * opens. OneLogin's Accept on a push that arrived while the phone was locked opens a screen
     * that closes itself at once; tapping its notification opens the request screen that works.
     * A button that opens a screen is judged after [CHECK_SCREEN_MS]; a background one after
     * [CHECK_BACKGROUND_MS], since OneLogin's background Accept takes ~4s to update.
     */
    @Synchronized
    fun pressed(ctx: Context, label: String, opensScreen: Boolean) {
        val a = active ?: return
        // A text message's own buttons (Mark as read) don't answer anything; we're done.
        if (a.rule.showCode) return stop(ctx.applicationContext)
        stopSound(ctx.applicationContext)
        handler.removeCallbacks(timeout)
        handler.removeCallbacks(reshow)
        verifying = a.key
        handler.postDelayed({ verify(label) }, if (opensScreen) CHECK_SCREEN_MS else CHECK_BACKGROUND_MS)
    }

    /** The user opened the app or notification from the alert: come back later only if still waiting. */
    @Synchronized
    fun handedOff(ctx: Context) {
        if (active?.rule?.showCode == true) return stop(ctx.applicationContext)
        stopSound(ctx.applicationContext)
        handler.removeCallbacks(timeout)
        handler.removeCallbacks(reshow)
        handler.postDelayed(reshow, RESHOW_AFTER_MS)
    }

    @Synchronized
    private fun verify(label: String) {
        val key = verifying ?: return
        verifying = null
        val app = appCtx ?: return
        val sbn = AlertListener.current(key)
        if (sbn == null || sbn.notification.actions.isNullOrEmpty()) {
            Log.i("NotiFire", "\"$label\" worked: notification ${if (sbn == null) "gone" else "has no buttons"}")
            stop(app)
            return
        }
        val tap = sbn.notification.contentIntent
        if (active?.rule?.screenButton != ScreenButton.OPEN_NOTIFICATION || tap == null) {
            Log.i("NotiFire", "\"$label\" didn't answer the request; showing the alert again")
            showAgain(app)
            return
        }
        val sent = runCatching { tap.send(app, 0, null, null, null, null, backgroundStartOptions()) }
            .onFailure { Log.w("NotiFire", "tapping the notification failed", it) }.isSuccess
        Log.i("NotiFire", "\"$label\" didn't answer the request; tapped the notification: sent=$sent")
        if (sent) handler.postDelayed(reshow, RESHOW_AFTER_MS) else showAgain(app)
    }

    /** Still waiting long after a hand-off: put the alert back (quietly). */
    private val reshow = Runnable {
        val app = appCtx ?: return@Runnable
        val a = active ?: return@Runnable
        if (!stillWaiting(a)) return@Runnable stop(app)
        Log.i("NotiFire", "request still waiting ${RESHOW_AFTER_MS / 1000}s after hand-off; showing the alert again")
        showAgain(app)
    }

    /**
     * The request is still in the shade: the source notification is there and, if it had
     * buttons, still has them. A notification without buttons (Chase's "Trying to sign in? Tap
     * to respond.") counts as waiting until it goes away.
     */
    private fun stillWaiting(a: Active): Boolean {
        // A text message isn't a request: it sits in the shade until read, so don't wait on it.
        if (a.rule.showCode) return false
        val sbn = AlertListener.current(a.key) ?: return false
        return !a.hasButtons || !sbn.notification.actions.isNullOrEmpty()
    }

    private fun showAgain(app: Context) {
        runCatching {
            app.startActivity(Intent(app, AlertActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.onFailure { Log.w("NotiFire", "showing the alert again failed", it) }
    }

    /** We hold "display over other apps", which lets us start activities (and PendingIntents) from the background. */
    private fun backgroundStartOptions() = ActivityOptions.makeBasic().apply {
        if (Build.VERSION.SDK_INT >= 36) {
            setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOW_ALWAYS)
        } else {
            @Suppress("DEPRECATION")
            setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED)
        }
    }.toBundle()

    /**
     * Launch the source app's main screen in the profile the notification came from. A work
     * profile app (OneLogin in Island) is a separate install from the personal one, so this
     * goes through LauncherApps, which may start activities in our own profiles.
     */
    fun launchApp(ctx: Context, alert: Active): Boolean = runCatching {
        val la = ctx.getSystemService(LauncherApps::class.java)
        val main = la.getActivityList(alert.rule.pkg, alert.user).firstOrNull()
            ?: error("no launcher activity for ${alert.rule.pkg} in ${alert.user}")
        la.startMainActivity(main.componentName, alert.user, null, backgroundStartOptions())
        Log.i("NotiFire", "opened ${main.componentName.flattenToShortString()} in ${alert.user}")
    }.onFailure { Log.w("NotiFire", "opening ${alert.rule.pkg} in ${alert.user} failed", it) }.isSuccess

    /** Key of the notification whose button was just pressed, until [verify] runs. */
    private var verifying: String? = null

    /** True the first time a notification is auto-pressed, so we never loop pressing it. */
    @Synchronized
    fun markAutoPressed(key: String): Boolean {
        val now = SystemClock.elapsedRealtime()
        autoPressedAt.values.removeAll { now - it > REALERT_AFTER_MS }
        if (key in autoPressedAt) return false
        autoPressedAt[key] = now
        return true
    }

    /** Run [alert] in a few seconds unless the notification updates first (see [cancelPendingAlert]). */
    @Synchronized
    fun alertIfNoUpdate(key: String, alert: () -> Unit) {
        cancelPendingAlert(key)
        val r = Runnable {
            synchronized(this) { pendingAlerts.remove(key) }
            Log.i("NotiFire", "no update after auto-press, alerting on original")
            alert()
        }
        pendingAlerts[key] = r
        handler.postDelayed(r, AUTO_PRESS_WAIT_MS)
    }

    @Synchronized
    fun cancelPendingAlert(key: String) {
        pendingAlerts.remove(key)?.let(handler::removeCallbacks)
    }

    /**
     * Apps re-post the same notification on updates; don't alert twice for the same thing.
     * A notification with buttons is a request: alert again whenever its buttons are new
     * (OneLogin reuses one notification id for every request, with fresh buttons each time),
     * but not for a re-post of the same request. One without buttons alerts once per key
     * every couple of minutes, so a request's "approved" follow-up doesn't ring.
     */
    @Synchronized
    fun shouldAlert(
        key: String, title: String, text: String, actions: List<Pair<String, PendingIntent>>, sigOverride: String? = null,
    ): Boolean {
        val now = SystemClock.elapsedRealtime()
        alertedSig.values.removeAll { now - it.second > REALERT_AFTER_MS }
        val sig = sigOverride ?: signature(title, text, actions)
        val last = alertedSig[key]
        val again = when {
            last == null -> true
            sigOverride != null -> last.first != sig
            actions.isEmpty() -> false
            else -> last.first != sig
        }
        if (again) alertedSig[key] = sig to now
        else Log.i("NotiFire", "already alerted on this version of $key; not alerting again")
        return again
    }

    private fun signature(title: String, text: String, actions: List<Pair<String, PendingIntent>>) =
        if (actions.isEmpty()) "text:$title\n$text"
        else "buttons:" + actions.joinToString { (label, pi) -> "$label@${pi.hashCode()}" }

    @Synchronized
    fun start(
        ctx: Context,
        rule: Rule,
        key: String,
        title: String,
        text: String = "",
        contentIntent: PendingIntent? = null,
        actions: List<Pair<String, PendingIntent>> = emptyList(),
        silent: Boolean = Store.silentTestActive(ctx),
        user: UserHandle = Process.myUserHandle(),
        code: String? = null,
    ) {
        val app = ctx.applicationContext
        stop(app)
        appCtx = app
        active = Active(rule, key, title, text, silent, contentIntent, actions, user, code)
        Log.i("NotiFire", "alert rule=${rule.id} pkg=${rule.pkg} silent=$silent escalateSec=${rule.escalateSec}")

        // Vibrate first. If nothing is pressed within escalateSec, vibrate again and play the sound.
        // Any press on the alert (button, open, stop) goes through stopSound, which cancels this.
        vibrate(app, rule, silent)
        if (rule.escalateSec <= 0) playSound(app, rule, silent)
        else handler.postDelayed(escalate, rule.escalateSec * 1000L)

        // A full-screen notification only takes over the screen when the phone is locked or idle.
        // With "display over other apps" we're allowed to open the alert directly, even mid-use,
        // and the notification is just a quiet status entry with a Stop button.
        val direct = Settings.canDrawOverlays(app)
        showNotification(app, rule, title, silent, direct)
        if (direct) {
            runCatching {
                app.startActivity(Intent(app, AlertActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }.onFailure { Log.w("NotiFire", "direct alert launch failed", it) }
        }
        handler.postDelayed(timeout, rule.durationSec * 1000L)
    }

    @Synchronized
    private fun escalateNow() {
        val a = active ?: return
        val app = appCtx ?: return
        Log.i("NotiFire", "no press after ${a.rule.escalateSec}s, escalating to sound silent=${a.silent}")
        vibrate(app, a.rule, a.silent)
        playSound(app, a.rule, a.silent)
    }

    /** Plays the rule's vibration pattern (see [Vibration]); a new call replaces the current one. */
    private fun vibrate(app: Context, rule: Rule, silent: Boolean) {
        val v = rule.vibration
        if (silent || v == Vibration.OFF) return
        app.getSystemService(VibratorManager::class.java).defaultVibrator.vibrate(
            VibrationEffect.createWaveform(v.timings, v.repeat),
            VibrationAttributes.createForUsage(VibrationAttributes.USAGE_ALARM),
        )
    }

    private fun playSound(app: Context, rule: Rule, silent: Boolean) {
        val uri = rule.sound(app)
        if (!silent && uri != null) {
            val audio = app.getSystemService(AudioManager::class.java)
            savedAlarmVolume = audio.getStreamVolume(AudioManager.STREAM_ALARM)
            val max = audio.getStreamMaxVolume(AudioManager.STREAM_ALARM)
            val min = audio.getStreamMinVolume(AudioManager.STREAM_ALARM)
            val level = (max * rule.volumePct / 100.0).roundToInt().coerceIn(maxOf(min, 1), max)
            audio.setStreamVolume(AudioManager.STREAM_ALARM, level, 0)
        }

        // A picked sound that's gone (e.g. file deleted) falls back to the default alarm.
        ringtone = uri?.let {
            RingtoneManager.getRingtone(app, it) ?: RingtoneManager.getRingtone(app, Rule.defaultAlarm(app))
        }?.apply {
            audioAttributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            isLooping = false // play once; soundSec only cuts off long sounds
            // Silent test still starts a real alarm-stream player, just at zero gain.
            if (silent) volume = 0f
            play()
        }
        handler.postDelayed(soundDone, rule.soundSec * 1000L)
    }

    @Synchronized
    fun sourceRemoved(ctx: Context, key: String) {
        cancelPendingAlert(key)
        // Right after a press, let verify() decide: the notification may come straight back.
        if (key == active?.key && key != verifying) stop(ctx.applicationContext)
    }

    /** Ends the sound and vibration (and any pending escalation) but leaves the alert on screen. */
    @Synchronized
    fun stopSound(ctx: Context) {
        handler.removeCallbacks(escalate)
        handler.removeCallbacks(soundDone)
        ringtone?.stop()
        ringtone = null
        ctx.getSystemService(VibratorManager::class.java).defaultVibrator.cancel()
        savedAlarmVolume?.let {
            ctx.getSystemService(AudioManager::class.java).setStreamVolume(AudioManager.STREAM_ALARM, it, 0)
        }
        savedAlarmVolume = null
    }

    @Synchronized
    fun stop(ctx: Context) {
        handler.removeCallbacks(timeout)
        handler.removeCallbacks(reshow)
        verifying = null
        stopSound(ctx)
        val wasActive = active != null
        active = null
        ctx.getSystemService(NotificationManager::class.java).cancel(NOTIF_ID)
        if (wasActive) onStopped?.invoke()
    }

    private fun showNotification(ctx: Context, rule: Rule, title: String, silent: Boolean, direct: Boolean) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Alerts", NotificationManager.IMPORTANCE_HIGH).apply {
                setSound(null, null) // we play our own sound on the alarm stream
                enableVibration(false)
            }
        )
        // No heads-up banner: it would sit on top of the alert screen we open ourselves.
        nm.createNotificationChannel(
            NotificationChannel(QUIET_CHANNEL, "Alert status", NotificationManager.IMPORTANCE_LOW)
        )
        val stop = PendingIntent.getBroadcast(
            ctx, 0, Intent(ctx, StopReceiver::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        // Over the lock screen this launches straight into AlertActivity; when the phone
        // is in use Android shows it as a heads-up notification instead.
        val fullScreen = PendingIntent.getActivity(
            ctx, 2,
            Intent(ctx, AlertActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val n = Notification.Builder(ctx, if (direct) QUIET_CHANNEL else CHANNEL)
            .setSmallIcon(R.drawable.ic_notifire_small)
            .setContentTitle("${rule.appLabel}: ${title.ifBlank { "notification" }}")
            .setContentText(
                if (silent) "Silent test: would have rung for ${rule.soundSec}s"
                else "Matched a NotiFire rule"
            )
            .setCategory(Notification.CATEGORY_ALARM)
            .setOngoing(true)
            .setContentIntent(fullScreen)
            .apply { if (!direct) setFullScreenIntent(fullScreen, true) }
            .setDeleteIntent(stop)
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .build()
        nm.notify(NOTIF_ID, n)
    }
}

class StopReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = Alerter.stop(context.applicationContext)
}
