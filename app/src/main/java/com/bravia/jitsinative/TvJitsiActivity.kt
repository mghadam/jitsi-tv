package com.bravia.jitsinative

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import org.jitsi.meet.sdk.BroadcastIntentHelper
import org.jitsi.meet.sdk.JitsiMeetActivity
import org.jitsi.meet.sdk.JitsiMeetConferenceOptions
import java.util.concurrent.atomic.AtomicBoolean

/**
 * TV-tailored JitsiMeetActivity that immediately hangs up and releases the USB webcam/mic
 * when the TV enters standby (power off) or the user leaves the app (Home / input switch).
 */
class TvJitsiActivity : JitsiMeetActivity() {

    private val hangingUp = AtomicBoolean(false)
    private var screenOffReceiverRegistered = false

    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            if (action == Intent.ACTION_SCREEN_OFF || action == SONY_SCREEN_OFF_ACTION) {
                Log.i(TAG, "TV screen-off broadcast received ($action) — hanging up call")
                hangUpAndExit(action)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(SONY_SCREEN_OFF_ACTION)
        }
        ContextCompat.registerReceiver(
            this,
            screenOffReceiver,
            filter,
            ContextCompat.RECEIVER_EXPORTED
        )
        screenOffReceiverRegistered = true
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        Log.i(TAG, "User left Jitsi activity (Home / input switch) — hanging up call")
        hangUpAndExit("onUserLeaveHint")
    }

    override fun onDestroy() {
        if (screenOffReceiverRegistered) {
            try {
                unregisterReceiver(screenOffReceiver)
            } catch (_: IllegalArgumentException) {
            }
            screenOffReceiverRegistered = false
        }
        super.onDestroy()
    }

    private fun hangUpAndExit(reason: String) {
        if (!hangingUp.compareAndSet(false, true)) return
        Log.i(TAG, "hangUpAndExit(reason=$reason)")
        try {
            LocalBroadcastManager.getInstance(this)
                .sendBroadcast(BroadcastIntentHelper.buildHangUpIntent())
        } catch (e: Exception) {
            Log.w(TAG, "Error broadcasting HANG_UP", e)
        }
        try {
            leave()
        } catch (e: Exception) {
            Log.w(TAG, "Error calling leave()", e)
        }
        if (!isFinishing) {
            finish()
        }
    }

    companion object {
        private const val TAG = "JitsiNative-TvAct"
        private const val SONY_SCREEN_OFF_ACTION = "com.sony.dtv.intent.action.SCREEN_OFF"
        private const val ACTION_JITSI_MEET_CONFERENCE = "org.jitsi.meet.CONFERENCE"
        private const val JITSI_MEET_CONFERENCE_OPTIONS = "JitsiMeetConferenceOptions"

        fun launch(context: Context, options: JitsiMeetConferenceOptions) {
            val intent = Intent(context, TvJitsiActivity::class.java).apply {
                action = ACTION_JITSI_MEET_CONFERENCE
                putExtra(JITSI_MEET_CONFERENCE_OPTIONS, options)
                if (context !is Activity) {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK
                }
            }
            context.startActivity(intent)
        }
    }
}
