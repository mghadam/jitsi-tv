package com.bravia.jitsinative

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.KeyEvent
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import org.jitsi.meet.sdk.BroadcastIntentHelper
import org.jitsi.meet.sdk.JitsiMeetActivity
import org.jitsi.meet.sdk.JitsiMeetConferenceOptions
import java.util.HashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * TV-tailored JitsiMeetActivity:
 * - Prevents duplicate joins (double-click / echo) while a call is already active.
 * - Immediately hangs up cleanly and exits the app on TV standby (power off) or Home/input switch.
 * - Maps TV remote keys cleanly for full-screen calls without a stuck touch toolbar:
 *     - Back / Stop: Hang up & exit
 *     - OK / Center / Mute: Toggle microphone mute
 *     - Menu / Play-Pause / Info: Toggle camera on/off
 */
class TvJitsiActivity : JitsiMeetActivity() {

    private val hangingUp = AtomicBoolean(false)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var screenOffReceiverRegistered = false
    private var audioMuted = false
    private var videoMuted = false

    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            if (action == Intent.ACTION_SCREEN_OFF || action == SONY_SCREEN_OFF_ACTION) {
                Log.i(TAG, "TV screen-off broadcast received ($action) — hanging up call")
                hangUpAndExit(action, exitWholeApp = true)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        isInCall.set(true)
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

    override fun onNewIntent(intent: Intent) {
        if (isInCall.get() && !hangingUp.get()) {
            Log.i(TAG, "Ignoring duplicate join intent while call is already active")
            return
        }
        super.onNewIntent(intent)
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        Log.i(TAG, "User left Jitsi activity (Home / input switch) — hanging up call")
        hangUpAndExit("onUserLeaveHint", exitWholeApp = true)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_BACK,
                KeyEvent.KEYCODE_ESCAPE,
                KeyEvent.KEYCODE_MEDIA_STOP -> {
                    Toast.makeText(this, "Leaving call…", Toast.LENGTH_SHORT).show()
                    hangUpAndExit("remote_back", exitWholeApp = false)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_CENTER,
                KeyEvent.KEYCODE_ENTER,
                KeyEvent.KEYCODE_MUTE -> {
                    audioMuted = !audioMuted
                    LocalBroadcastManager.getInstance(this)
                        .sendBroadcast(BroadcastIntentHelper.buildSetAudioMutedIntent(audioMuted))
                    Toast.makeText(
                        this,
                        if (audioMuted) "Mic Muted" else "Mic On",
                        Toast.LENGTH_SHORT
                    ).show()
                    return true
                }
                KeyEvent.KEYCODE_MENU,
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                KeyEvent.KEYCODE_INFO -> {
                    videoMuted = !videoMuted
                    LocalBroadcastManager.getInstance(this)
                        .sendBroadcast(BroadcastIntentHelper.buildSetVideoMutedIntent(videoMuted))
                    Toast.makeText(
                        this,
                        if (videoMuted) "Camera Off" else "Camera On",
                        Toast.LENGTH_SHORT
                    ).show()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_UP,
                KeyEvent.KEYCODE_DPAD_DOWN,
                KeyEvent.KEYCODE_DPAD_LEFT,
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    // Prevent D-pad navigation from summoning or getting stuck on touch overlays
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onConferenceTerminated(extraData: HashMap<String, Any>?) {
        super.onConferenceTerminated(extraData)
        Log.i(TAG, "Conference terminated cleanly")
    }

    override fun onReadyToClose() {
        super.onReadyToClose()
        if (hangingUp.get()) {
            finishAffinity()
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        isInCall.set(false)
        if (screenOffReceiverRegistered) {
            try {
                unregisterReceiver(screenOffReceiver)
            } catch (_: IllegalArgumentException) {
            }
            screenOffReceiverRegistered = false
        }
        super.onDestroy()
    }

    private fun hangUpAndExit(reason: String, exitWholeApp: Boolean) {
        if (!hangingUp.compareAndSet(false, true)) return
        Log.i(TAG, "hangUpAndExit(reason=$reason, exitWholeApp=$exitWholeApp)")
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
        // Give Jitsi ~600ms to send the clean XMPP leave stanza and release the UVC camera before closing
        mainHandler.postDelayed({
            if (!isFinishing && !isDestroyed) {
                if (exitWholeApp) {
                    finishAffinity()
                } else {
                    finish()
                }
            }
        }, 600L)
    }

    companion object {
        private const val TAG = "JitsiNative-TvAct"
        private const val SONY_SCREEN_OFF_ACTION = "com.sony.dtv.intent.action.SCREEN_OFF"
        private const val ACTION_JITSI_MEET_CONFERENCE = "org.jitsi.meet.CONFERENCE"
        private const val JITSI_MEET_CONFERENCE_OPTIONS = "JitsiMeetConferenceOptions"

        val isInCall = AtomicBoolean(false)

        fun launch(context: Context, options: JitsiMeetConferenceOptions) {
            if (isInCall.get()) {
                Log.i(TAG, "Call already active — bringing TvJitsiActivity to front instead of re-joining")
                val resumeIntent = Intent(context, TvJitsiActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP
                    if (context !is Activity) {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                }
                context.startActivity(resumeIntent)
                return
            }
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
