package com.mbafford.notifire

import android.app.Activity
import android.app.ActivityOptions
import android.app.KeyguardManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.os.PersistableBundle
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Image
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap

/** Full-screen alert shown over the lock screen (showWhenLocked / turnScreenOn in the manifest). */
class AlertActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Alerter.active == null) return finish()
        Alerter.onStopped = { runOnUiThread { finish() } }

        setContent {
            val colors = if (isSystemInDarkTheme()) dynamicDarkColorScheme(this) else dynamicLightColorScheme(this)
            MaterialTheme(colorScheme = colors) {
                Surface(Modifier.fillMaxSize()) {
                    // Read inside composition so the screen redraws when the notification updates.
                    val alert = Alerter.active ?: return@Surface
                    Column(
                        Modifier.fillMaxSize().padding(32.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        val icon = remember(alert.rule.pkg) {
                            runCatching {
                                packageManager.getApplicationIcon(alert.rule.pkg).toBitmap(192, 192).asImageBitmap()
                            }.getOrNull()
                        }
                        if (icon != null) Image(icon, contentDescription = null, modifier = Modifier.size(96.dp))
                        Spacer(Modifier.height(16.dp))
                        Text(alert.rule.appLabel, style = MaterialTheme.typography.titleMedium)
                        Text(
                            alert.title.ifBlank { "Notification" },
                            style = MaterialTheme.typography.headlineMedium,
                            textAlign = TextAlign.Center,
                        )
                        // A code alert hides the message (it has the code in it) until the code may be shown.
                        val showCodeNow = alert.rule.codeOnLockScreen || unlocked
                        if (alert.rule.showCode) CodeBlock(alert, showCodeNow)
                        if (alert.text.isNotBlank() && (!alert.rule.showCode || showCodeNow)) Text(
                            alert.text,
                            style = MaterialTheme.typography.bodyLarge,
                            textAlign = TextAlign.Center,
                            maxLines = 6,
                        )
                        status?.let {
                            Text(
                                it,
                                color = MaterialTheme.colorScheme.primary,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.padding(top = 8.dp),
                            )
                        }
                        if (alert.silent) Text(
                            "Silent test",
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                        Spacer(Modifier.height(48.dp))
                        val (big, small) = alert.actions.partition { alert.rule.isBigButton(it.first) }
                        if (alert.rule.showCode) {
                            CodeButtons(alert, showCodeNow)
                        } else if (big.isEmpty()) {
                            // No big-button rule (or nothing matched): every button full width, as before.
                            alert.actions.forEach { (label, pi) ->
                                FilledTonalButton(
                                    onClick = { press(label, pi) },
                                    modifier = Modifier.fillMaxWidth().height(64.dp).padding(bottom = 8.dp),
                                ) { Text(label, style = MaterialTheme.typography.titleMedium) }
                            }
                        } else {
                            big.forEach { (label, pi) ->
                                Button(
                                    onClick = { press(label, pi) },
                                    modifier = Modifier.fillMaxWidth().height(96.dp).padding(bottom = 12.dp),
                                ) { Text(label, style = MaterialTheme.typography.headlineSmall) }
                            }
                            small.chunked(2).forEach { pair ->
                                Row(
                                    Modifier.fillMaxWidth().padding(bottom = 8.dp),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    pair.forEach { (label, pi) ->
                                        FilledTonalButton(
                                            onClick = { press(label, pi) },
                                            modifier = Modifier.weight(1f).height(48.dp),
                                        ) { Text(label, maxLines = 1) }
                                    }
                                }
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                        if (alert.rule.showCode) {
                            Button(onClick = ::open, modifier = Modifier.fillMaxWidth().height(64.dp)) {
                                Text("Open ${alert.rule.appLabel}", style = MaterialTheme.typography.titleMedium)
                            }
                        } else if (alert.actions.isEmpty()) {
                            // No buttons (Chase's sign-in request): opening it is the only action, so make it the big one.
                            Button(onClick = ::open, modifier = Modifier.fillMaxWidth().height(96.dp)) {
                                Text("Open ${alert.rule.appLabel}", style = MaterialTheme.typography.headlineSmall)
                            }
                        } else {
                            Button(onClick = ::open, modifier = Modifier.fillMaxWidth().height(64.dp)) {
                                Text(
                                    if (alert.contentIntent != null) "Open notification" else "Open ${alert.rule.appLabel}",
                                    style = MaterialTheme.typography.titleMedium,
                                )
                            }
                        }
                        Spacer(Modifier.height(12.dp))
                        OutlinedButton(onClick = ::dismiss, modifier = Modifier.fillMaxWidth().height(56.dp)) {
                            Text("Stop")
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun CodeBlock(alert: Alerter.Active, showCodeNow: Boolean) {
        val code = alert.code
        Spacer(Modifier.height(24.dp))
        when {
            code == null -> Text(
                "Android hid this message from NotiFire, so the code can't be shown. " +
                    "NotiFire's home screen says how to allow it. For now, open ${alert.rule.appLabel}.",
                color = MaterialTheme.colorScheme.error,
                textAlign = TextAlign.Center,
            )
            showCodeNow -> Text(
                Codes.pretty(code),
                style = MaterialTheme.typography.displayLarge,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center,
            )
            else -> {
                Text(
                    "• ".repeat(code.length).trim(),
                    style = MaterialTheme.typography.displayMedium,
                    textAlign = TextAlign.Center,
                )
                Text("Unlock to see the code", style = MaterialTheme.typography.bodyLarge)
            }
        }
        Spacer(Modifier.height(16.dp))
    }

    @Composable
    private fun CodeButtons(alert: Alerter.Active, showCodeNow: Boolean) {
        val code = alert.code
        if (code != null) {
            Button(
                onClick = { afterUnlock(close = false) { unlocked = true; if (showCodeNow) copy(code) } },
                modifier = Modifier.fillMaxWidth().height(96.dp).padding(bottom = 12.dp),
            ) {
                Text(if (showCodeNow) "Copy code" else "Unlock to see code", style = MaterialTheme.typography.headlineSmall)
            }
        }
        // The app's own buttons (Mark as read), minus any copy button of its own, which ours replaces.
        val own = alert.actions.filterNot { (label, _) ->
            label.isBlank() || label.contains("copy", ignoreCase = true) || (code != null && label.filter(Char::isLetterOrDigit).contains(code))
        }
        own.chunked(2).forEach { pair ->
            Row(Modifier.fillMaxWidth().padding(bottom = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                pair.forEach { (label, pi) ->
                    FilledTonalButton(onClick = { press(label, pi) }, modifier = Modifier.weight(1f).height(48.dp)) {
                        Text(label, maxLines = 1)
                    }
                }
            }
        }
    }

    /** Copy the code (marked sensitive, so the clipboard preview hides it) and close the alert. */
    private fun copy(code: String) {
        val clip = ClipData.newPlainText("Code", code)
        clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
        getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
        Log.i("NotiFire", "copied code to clipboard")
        status = "Copied"
        window.decorView.postDelayed({ dismiss() }, 800)
    }

    /** Whether the phone is unlocked; the code (and message) are only shown then, unless the rule says otherwise. */
    private var unlocked by mutableStateOf(false)

    override fun onResume() {
        super.onResume()
        unlocked = !getSystemService(KeyguardManager::class.java).isKeyguardLocked
    }

    override fun onDestroy() {
        Alerter.onStopped = null
        super.onDestroy()
    }

    private fun dismiss() {
        Alerter.stop(this)
        finish()
    }

    /**
     * Do what tapping the source notification would have done (falling back to the app's
     * main screen), then get out of the way. If the request is still waiting a while later,
     * the alert comes back (see [Alerter.handedOff]).
     */
    private fun open() = afterUnlock(close = false) {
        val alert = Alerter.active ?: return@afterUnlock
        if (alert.contentIntent == null || !send(alert.contentIntent, "content")) Alerter.launchApp(this, alert)
        Alerter.handedOff(this)
        finish()
    }

    /**
     * Press one of the source notification's buttons, e.g. a two-factor app's Approve, then
     * get out of the way. Whether it worked is judged by the notification, not by any screen:
     * if it goes away or loses its buttons the request was answered; if it's still there,
     * Alerter taps the notification so the app opens (see [Alerter.pressed]). No flashing
     * back and forth: the alert only returns if the request is still waiting much later.
     */
    private fun press(label: String, pi: PendingIntent) = afterUnlock(close = false) {
        if (!send(pi, "action \"$label\"" + if (pi.isActivity) " (opens a screen)" else "")) {
            status = "Couldn't press $label. Try Open notification."
            return@afterUnlock
        }
        Alerter.pressed(this, label, opensScreen = pi.isActivity)
        finish()
    }

    private var status by mutableStateOf<String?>(null)

    /**
     * Always unlock first (fingerprint/face/PIN prompt), so the alert can't be used to
     * act on a notification from a locked phone. Then run [then], and close the alert if [close].
     */
    private fun afterUnlock(close: Boolean, then: () -> Unit) {
        Alerter.stopSound(this)
        val go = { then(); if (close) dismiss() }
        val km = getSystemService(KeyguardManager::class.java)
        if (!km.isKeyguardLocked) return go()
        km.requestDismissKeyguard(this as Activity, object : KeyguardManager.KeyguardDismissCallback() {
            override fun onDismissSucceeded() = go()
        })
    }

    /** We're the visible activity, so we may let the other app's activity start. */
    private fun visibleStartOptions(): Bundle = ActivityOptions.makeBasic().apply {
        if (Build.VERSION.SDK_INT >= 36) {
            setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOW_IF_VISIBLE)
        } else {
            @Suppress("DEPRECATION")
            setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED)
        }
    }.toBundle()

    private fun send(pi: PendingIntent, what: String): Boolean {
        return runCatching {
            pi.send(this, 0, null, null, null, null, visibleStartOptions())
            Log.i("NotiFire", "sent $what for ${pi.creatorPackage}")
        }.onFailure { Log.w("NotiFire", "sending $what failed", it) }.isSuccess
    }
}
