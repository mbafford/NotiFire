package com.mbafford.notifire.demo

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Person
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Uno: a stand-in two-factor app, for testing NotiFire and taking screenshots without a real push.
 * Mimics the two-step pattern some authenticators use: the first notification only has a
 * "Tap To View Actions" button; pressing it re-posts the notification with Approve / Deny.
 *
 * Also mimics OneLogin's broken pattern ("broken"): an Accept button that opens a screen which
 * closes itself at once without doing anything, while tapping the notification opens a request
 * screen whose Approve works. Every request reuses one notification id, and answering re-posts
 * it without buttons. Opening the request screen within a second of the broken one fails too.
 *
 * "signin" is a sign-in request with no buttons (Chase, Steam): tapping it opens the request
 * screen. It's posted the way Ally posts its own, as a group summary with no children.
 *
 * "code" is a text message with a one-time code, as a texting app posts it: one MessagingStyle
 * conversation whose newest message has the code (an older message has an older one), with
 * Mark as read. Pass --es code 123456 to choose the code; otherwise it's random.
 *
 *   adb shell am start -n com.mbafford.notifire.demo/.PostActivity --es kind login
 *   adb shell am start -n com.mbafford.notifire.demo/.PostActivity --es kind broken
 *   adb shell am start -n com.mbafford.notifire.demo/.PostActivity --es kind signin
 *   adb shell am start -n com.mbafford.notifire.demo/.PostActivity --es kind code
 *   adb shell am start -n com.mbafford.notifire.demo/.PostActivity --es kind message
 */
class PostActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        when (intent.getStringExtra("kind") ?: "login") {
            "login" -> Demo.postLogin(this, (System.currentTimeMillis() / 1000).toInt(), expanded = false)
            "broken" -> Demo.postBroken(this)
            "signin" -> Demo.postSignIn(this)
            "code" -> Demo.postCode(this, intent.getStringExtra("code") ?: (100000..999999).random().toString())
            "message" -> Demo.postMessage(this)
        }
        finish()
    }
}

class ActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Demo.EXPAND -> Demo.postLogin(context, intent.getIntExtra(Demo.ID, 0), expanded = true)
            Demo.APPROVE, Demo.DENY ->
                context.getSystemService(NotificationManager::class.java).cancel(intent.getIntExtra(Demo.ID, 0))
            Demo.BROKEN_DENY -> Demo.answerBroken(context, approved = false)
            Demo.MARK_READ -> context.getSystemService(NotificationManager::class.java).cancel(Demo.CODE_ID)
        }
    }
}

/** The broken Accept button's screen: shows for a moment (like OneLogin's), closes itself, does nothing. */
class BrokenAcceptActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(TextView(this).apply { text = "…" })
    }

    override fun onResume() {
        super.onResume()
        Demo.brokenAt = SystemClock.elapsedRealtime()
        window.decorView.postDelayed({ finish() }, 50)
    }
}

/**
 * The request screen tapping the notification opens; its Approve / Deny work. Opened from a
 * "signin" request ([Demo.SIGNIN] set), answering just clears that notification.
 */
class RequestActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val signIn = intent.getBooleanExtra(Demo.SIGNIN, false)
        fun answer(approved: Boolean) =
            if (signIn) getSystemService(NotificationManager::class.java).cancel(Demo.SIGNIN_ID)
            else Demo.answerBroken(this, approved)
        // Like OneLogin: opened too soon after the broken screen, this one gives up as well.
        if (SystemClock.elapsedRealtime() - Demo.brokenAt < 1_000) return finish()
        val pad = (24 * resources.displayMetrics.density).toInt()
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(pad, pad, pad, pad)
            addView(TextView(context).apply {
                text = "Approve sign-in to Tyrell Corporation VPN?"
                textSize = 22f
                gravity = Gravity.CENTER
            })
            addView(Button(context).apply {
                text = "Approve"
                setOnClickListener { answer(approved = true); finish() }
            })
            addView(Button(context).apply {
                text = "Deny"
                setOnClickListener { answer(approved = false); finish() }
            })
        })
    }
}

object Demo {
    const val BROKEN_DENY = "com.mbafford.notifire.demo.BROKEN_DENY"
    /** One id for every broken-style request, as OneLogin does. */
    private const val BROKEN_ID = 13397
    @Volatile var brokenAt = 0L
    private var brokenSeq = 0

    /** A OneLogin-style request: Accept opens [BrokenAcceptActivity]; the notification opens [RequestActivity]. */
    fun postBroken(ctx: Context) {
        val nm = channels(ctx)
        val seq = ++brokenSeq // fresh PendingIntents for each request, like a real new push
        val accept = PendingIntent.getActivity(
            ctx, 1000 + seq, Intent(ctx, BrokenAcceptActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val open = PendingIntent.getActivity(
            ctx, 2000 + seq, Intent(ctx, RequestActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val deny = PendingIntent.getBroadcast(
            ctx, 3000 + seq, Intent(BROKEN_DENY).setClass(ctx, ActionReceiver::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        nm.notify(
            BROKEN_ID,
            Notification.Builder(ctx, "login")
                .setSmallIcon(R.drawable.ic_uno_small)
                .setContentTitle("Access to Tyrell Corporation VPN has been requested")
                .setContentIntent(open)
                .setAutoCancel(true)
                .addAction(Notification.Action.Builder(null, "Accept", accept).build())
                .addAction(Notification.Action.Builder(null, "Deny", deny).build())
                .build(),
        )
    }

    /** Answering re-posts the same notification without buttons, as OneLogin does. */
    fun answerBroken(ctx: Context, approved: Boolean) {
        channels(ctx).notify(
            BROKEN_ID,
            Notification.Builder(ctx, "login")
                .setSmallIcon(R.drawable.ic_uno_small)
                .setContentTitle(if (approved) "Sign-in approved" else "Sign-in denied")
                .build(),
        )
    }

    const val SIGNIN = "signin"
    const val SIGNIN_ID = 3

    /** A sign-in request with no buttons (Chase, Steam), posted as a childless group summary (Ally). */
    fun postSignIn(ctx: Context) {
        val open = PendingIntent.getActivity(
            ctx, 4000,
            Intent(ctx, RequestActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra(SIGNIN, true),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        channels(ctx).notify(
            SIGNIN_ID,
            Notification.Builder(ctx, "login")
                .setSmallIcon(R.drawable.ic_uno_small)
                .setContentTitle("Trying to sign in?")
                .setContentText("Tap to respond to the sign-in request for Tyrell Corporation VPN.")
                .setContentIntent(open)
                .setAutoCancel(true)
                .setGroup("signin")
                .setGroupSummary(true)
                .build(),
        )
    }

    const val MARK_READ = "com.mbafford.notifire.demo.MARK_READ"
    const val CODE_ID = 4

    /** A text with a one-time [code], in a conversation whose older message has an older code. */
    fun postCode(ctx: Context, code: String) {
        val now = System.currentTimeMillis()
        val me = Person.Builder().setName("You").build()
        val sender = Person.Builder().setName("72975").build()
        val style = Notification.MessagingStyle(me)
            .addMessage("Your Uno code is 115820. It expires in 10 minutes.", now - 20 * 60_000, sender)
            .addMessage("Your Uno code is $code. It expires in 10 minutes. Don't share it with anyone.", now, sender)
        val read = PendingIntent.getBroadcast(
            ctx, 5000, Intent(MARK_READ).setClass(ctx, ActionReceiver::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        channels(ctx).notify(
            CODE_ID,
            Notification.Builder(ctx, "texts")
                .setSmallIcon(android.R.drawable.sym_action_chat)
                .setCategory(Notification.CATEGORY_MESSAGE)
                .setStyle(style)
                .setWhen(now)
                .addAction(Notification.Action.Builder(null, "Mark as read", read).build())
                .build(),
        )
    }

    const val EXPAND = "com.mbafford.notifire.demo.EXPAND"
    const val APPROVE = "com.mbafford.notifire.demo.APPROVE"
    const val DENY = "com.mbafford.notifire.demo.DENY"
    const val ID = "id"
    private const val MESSAGE_ID = 2

    /** Each login request gets its own notification [id], like a real push would. */
    fun postLogin(ctx: Context, id: Int, expanded: Boolean) {
        val nm = channels(ctx)
        val b = Notification.Builder(ctx, "login")
            .setSmallIcon(R.drawable.ic_uno_small)
            .setCategory(Notification.CATEGORY_MESSAGE)
            .setAutoCancel(true)
        if (expanded) {
            b.setContentTitle("Verify your identity")
                .setContentText("Are you signing in to Tyrell Corporation VPN?")
                .addAction(action(ctx, "Approve", APPROVE, id))
                .addAction(action(ctx, "Deny", DENY, id))
        } else {
            b.setContentTitle("Login request")
                .setContentText("Are you signing in to Tyrell Corporation VPN?")
                .addAction(action(ctx, "Tap To View Actions", EXPAND, id))
        }
        nm.notify(id, b.build())
    }

    fun postMessage(ctx: Context) {
        channels(ctx).notify(
            MESSAGE_ID,
            Notification.Builder(ctx, "messages")
                .setSmallIcon(android.R.drawable.sym_action_chat)
                .setContentTitle("Alex")
                .setContentText("Dinner at 7?")
                .build(),
        )
    }

    private fun action(ctx: Context, label: String, act: String, id: Int): Notification.Action {
        val pi = PendingIntent.getBroadcast(
            ctx, act.hashCode() xor id,
            Intent(act).setClass(ctx, ActionReceiver::class.java).putExtra(ID, id),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Action.Builder(null, label, pi).build()
    }

    private fun channels(ctx: Context): NotificationManager {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("login", "Uno Push requests", NotificationManager.IMPORTANCE_HIGH))
        nm.createNotificationChannel(NotificationChannel("messages", "Messages", NotificationManager.IMPORTANCE_DEFAULT))
        nm.createNotificationChannel(NotificationChannel("texts", "Text messages", NotificationManager.IMPORTANCE_HIGH))
        return nm
    }
}
