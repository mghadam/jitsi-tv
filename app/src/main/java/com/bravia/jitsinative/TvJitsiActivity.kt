package com.bravia.jitsinative

import android.app.Activity
import android.app.Instrumentation
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import org.jitsi.meet.sdk.BroadcastIntentHelper
import org.jitsi.meet.sdk.JitsiMeetActivity
import org.jitsi.meet.sdk.JitsiMeetConferenceOptions
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.HashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * TV-tailored JitsiMeetActivity:
 * - Prevents duplicate joins (double-click / echo) while a call is already active.
 * - Automatically completes Jitsi internal-auth "I am the host" / Login dialogs when
 *   credentials are supplied via local build config (tv.local.properties).
 * - Immediately hangs up cleanly and exits the app on TV standby (power off) or Home/input switch.
 * - Full-screen by default; pressing any D-pad button reveals a focusable TV control bar
 *   (Mute Mic, Camera Off, Hide Menu, Hang Up) navigable with Left/Right + OK/Center,
 *   which automatically hides after 10 seconds of inactivity.
 */
class TvJitsiActivity : JitsiMeetActivity() {

    private val hangingUp = AtomicBoolean(false)
    private var shouldExitWholeApp = false
    private var ignoreNextCenterUp = false
    private var lastBackPressMs = 0L
    private val mainHandler = Handler(Looper.getMainLooper())
    private var screenOffReceiverRegistered = false
    private var audioMuted = false
    private var videoMuted = false

    private var clickedIamHost = false
    private var filledCredentials = false
    private var okClickAttempts = 0
    private var authWatchDeadlineMs = 0L

    @Volatile
    private var logcatProcess: Process? = null
    private val restoringTimers = ConcurrentHashMap<String, Runnable>()

    private lateinit var osdBar: LinearLayout
    private lateinit var micBtn: Button
    private lateinit var camBtn: Button
    private lateinit var hideBtn: Button
    private lateinit var hangUpBtn: Button

    private val hideOsdRunnable = Runnable { hideOsd() }

    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            if (action == Intent.ACTION_SCREEN_OFF || action == SONY_SCREEN_OFF_ACTION) {
                Log.i(TAG, "TV screen-off broadcast received ($action) — hanging up call")
                hangUpAndExit(action, exitWholeApp = true)
            }
        }
    }

    private val autoAuthRunnable = object : Runnable {
        override fun run() {
            if (hangingUp.get() || isFinishing || isDestroyed) return
            if (System.currentTimeMillis() > authWatchDeadlineMs) return
            try {
                checkAndAutoLogin()
            } catch (e: Exception) {
                Log.w(TAG, "Auto-login check error", e)
            }
            if (okClickAttempts < 4) {
                mainHandler.postDelayed(this, 1000L)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        isInCall.set(true)
        super.onCreate(savedInstanceState)

        setupTvOsdOverlay()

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

        if (BuildConfig.DEFAULT_USERNAME.isNotBlank() && BuildConfig.DEFAULT_PASSWORD.isNotBlank()) {
            authWatchDeadlineMs = System.currentTimeMillis() + 120_000L
            mainHandler.postDelayed(autoAuthRunnable, 1000L)
        }
    }

    private fun setupTvOsdOverlay() {
        val barBg = GradientDrawable().apply {
            setColor(0xE60F172A.toInt())
            cornerRadius = dp(16).toFloat()
            setStroke(dp(1), 0xFF334155.toInt())
        }

        osdBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = barBg
            setPadding(dp(16), dp(12), dp(16), dp(12))
            visibility = View.GONE
            elevation = dp(12).toFloat()
        }

        micBtn = createOsdButton("Mute Mic", normalColor = 0xFF1E293B.toInt()) {
            toggleMic()
            resetOsdAutoHide()
        }
        camBtn = createOsdButton("Camera Off", normalColor = 0xFF1E293B.toInt()) {
            toggleCamera()
            resetOsdAutoHide()
        }
        hideBtn = createOsdButton("Hide", normalColor = 0xFF1E293B.toInt()) {
            hideOsd()
        }
        hangUpBtn = createOsdButton("Hang Up", normalColor = 0xFFDC2626.toInt()) {
            hideOsd()
            Toast.makeText(this, "Ending call…", Toast.LENGTH_SHORT).show()
            hangUpAndExit("osd_hangup", exitWholeApp = true)
        }

        val buttons = listOf(micBtn, camBtn, hideBtn, hangUpBtn)
        buttons.forEachIndexed { idx, btn ->
            btn.id = View.generateViewId()
            osdBar.addView(btn)
        }
        for (i in buttons.indices) {
            buttons[i].nextFocusLeftId = buttons[(i - 1 + buttons.size) % buttons.size].id
            buttons[i].nextFocusRightId = buttons[(i + 1) % buttons.size].id
            buttons[i].nextFocusUpId = buttons[i].id
            buttons[i].nextFocusDownId = buttons[i].id
        }

        val lp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        ).apply {
            bottomMargin = dp(32)
        }
        (window.decorView as? FrameLayout)?.addView(osdBar, lp)
    }

    private fun createOsdButton(label: String, normalColor: Int, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            textSize = 16f
            isAllCaps = false
            isFocusable = true
            isFocusableInTouchMode = false
            setTextColor(0xFFF8FAFC.toInt())
            background = createOsdButtonBg(normalColor)
            setPadding(dp(22), dp(12), dp(22), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = dp(8)
                marginEnd = dp(8)
            }
            setOnClickListener { onClick() }
        }

    private fun createOsdButtonBg(normalColor: Int): StateListDrawable {
        val focused = GradientDrawable().apply {
            setColor(if (normalColor == 0xFFDC2626.toInt()) 0xFFEF4444.toInt() else 0xFF0284C7.toInt())
            cornerRadius = dp(10).toFloat()
            setStroke(dp(3), 0xFFFFFFFF.toInt())
        }
        val normal = GradientDrawable().apply {
            setColor(normalColor)
            cornerRadius = dp(10).toFloat()
            setStroke(dp(1), 0xFF475569.toInt())
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(intArrayOf(), normal)
        }
    }

    private fun showOsd() {
        if (osdBar.visibility != View.VISIBLE) {
            osdBar.visibility = View.VISIBLE
            micBtn.requestFocus()
        }
        resetOsdAutoHide()
    }

    private fun hideOsd() {
        mainHandler.removeCallbacks(hideOsdRunnable)
        if (osdBar.visibility == View.VISIBLE) {
            osdBar.visibility = View.GONE
        }
    }

    private fun resetOsdAutoHide() {
        mainHandler.removeCallbacks(hideOsdRunnable)
        mainHandler.postDelayed(hideOsdRunnable, OSD_AUTO_HIDE_MS)
    }

    private fun toggleMic() {
        audioMuted = !audioMuted
        LocalBroadcastManager.getInstance(this)
            .sendBroadcast(BroadcastIntentHelper.buildSetAudioMutedIntent(audioMuted))
        micBtn.text = if (audioMuted) "Unmute Mic" else "Mute Mic"
        micBtn.background = createOsdButtonBg(if (audioMuted) 0xFFB45309.toInt() else 0xFF1E293B.toInt())
    }

    private fun toggleCamera() {
        videoMuted = !videoMuted
        LocalBroadcastManager.getInstance(this)
            .sendBroadcast(BroadcastIntentHelper.buildSetVideoMutedIntent(videoMuted))
        camBtn.text = if (videoMuted) "Camera On" else "Camera Off"
        camBtn.background = createOsdButtonBg(if (videoMuted) 0xFFB45309.toInt() else 0xFF1E293B.toInt())
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    override fun onConferenceJoined(extraData: HashMap<String, Any>?) {
        super.onConferenceJoined(extraData)
        mainHandler.removeCallbacks(autoAuthRunnable)
        Log.i(TAG, "Conference joined — stopped auto-auth watcher, starting restoring-bug watcher")
        startRestoringWatcher()
    }

    override fun onParticipantLeft(extraData: HashMap<String, Any>?) {
        super.onParticipantLeft(extraData)
        val pid = extraData?.get("participantId")?.toString() ?: return
        clearRestoringTimersForPrefix(pid)
    }

    override fun onNewIntent(intent: Intent) {
        if (isInCall.get() && !hangingUp.get()) {
            Log.i(TAG, "Ignoring duplicate join intent while call is already active")
            return
        }
        super.onNewIntent(intent)
    }

    override fun onUserLeaveHint() {
        if (UvcVideoCapturer.awaitingUsbPermission.get()) {
            Log.i(TAG, "Ignoring onUserLeaveHint while Android USB permission dialog is showing")
            return
        }
        Log.i(TAG, "User left Jitsi activity (Home / input switch) — hanging up call")
        hangUpAndExit("onUserLeaveHint", exitWholeApp = true)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val osdVisible = osdBar.visibility == View.VISIBLE

        if (event.action == KeyEvent.ACTION_UP &&
            ignoreNextCenterUp &&
            (event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || event.keyCode == KeyEvent.KEYCODE_ENTER)
        ) {
            ignoreNextCenterUp = false
            return true
        }

        if (event.action == KeyEvent.ACTION_DOWN) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_MUTE -> {
                    if (event.repeatCount == 0) {
                        toggleMic()
                        showOsd()
                    }
                    return true
                }
                KeyEvent.KEYCODE_MEDIA_STOP -> {
                    if (event.repeatCount == 0) {
                        hideOsd()
                        Toast.makeText(this, "Ending call…", Toast.LENGTH_SHORT).show()
                        hangUpAndExit("remote_stop", exitWholeApp = true)
                    }
                    return true
                }
                KeyEvent.KEYCODE_BACK,
                KeyEvent.KEYCODE_ESCAPE -> {
                    if (event.repeatCount == 0) {
                        if (osdVisible) {
                            hideOsd()
                        } else {
                            val now = System.currentTimeMillis()
                            if (now - lastBackPressMs <= BACK_EXIT_WINDOW_MS) {
                                lastBackPressMs = 0L
                                Toast.makeText(this, "Ending call…", Toast.LENGTH_SHORT).show()
                                hangUpAndExit("remote_back_double", exitWholeApp = true)
                            } else {
                                lastBackPressMs = now
                                Toast.makeText(this, "Press Back again to end call and exit", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                    return true
                }
                KeyEvent.KEYCODE_DPAD_UP,
                KeyEvent.KEYCODE_DPAD_DOWN,
                KeyEvent.KEYCODE_DPAD_LEFT,
                KeyEvent.KEYCODE_DPAD_RIGHT,
                KeyEvent.KEYCODE_DPAD_CENTER,
                KeyEvent.KEYCODE_ENTER,
                KeyEvent.KEYCODE_MENU,
                KeyEvent.KEYCODE_INFO -> {
                    if (!osdVisible) {
                        if (event.repeatCount == 0) {
                            if (event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || event.keyCode == KeyEvent.KEYCODE_ENTER) {
                                ignoreNextCenterUp = true
                            }
                            showOsd()
                        }
                        return true
                    }
                    // OSD is visible: reset 10s hide timer on every remote interaction
                    resetOsdAutoHide()
                    if (event.keyCode == KeyEvent.KEYCODE_MENU || event.keyCode == KeyEvent.KEYCODE_INFO) {
                        if (event.repeatCount == 0) hideOsd()
                        return true
                    }
                    if (event.keyCode == KeyEvent.KEYCODE_DPAD_UP || event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
                        // Keep focus locked inside the OSD bar
                        return true
                    }
                    // Let Left / Right / Center / Enter navigate and click the OSD buttons normally
                    return super.dispatchKeyEvent(event)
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
            if (shouldExitWholeApp) {
                finishAffinity()
            } else {
                finish()
            }
        }
    }

    override fun onDestroy() {
        stopRestoringWatcher()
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

    private fun checkAndAutoLogin() {
        val roots = WindowInspector.getGlobalWindowViews()
        for (root in roots) {
            if (!root.isShown) continue
            val editTexts = mutableListOf<EditText>()
            val textViews = mutableListOf<TextView>()
            collectVisibleViews(root, editTexts, textViews)

            // Step 2: LoginDialog (username + password EditTexts + OK button)
            if (editTexts.size >= 2) {
                // If already showing "Connecting", wait for auth to complete
                val isConnecting = textViews.any {
                    it.text?.toString()?.trim()?.equals("connecting", ignoreCase = true) == true
                }
                if (isConnecting) {
                    Log.i(TAG, "LoginDialog is connecting — waiting for conference join")
                    return
                }
                val okBtn = findButtonByText(textViews, setOf("ok", "sign in"))
                    ?: textViews.lastOrNull { it.text?.toString()?.trim()?.lowercase() in setOf("log in", "log-in") }
                if (okBtn != null) {
                    if (!filledCredentials) {
                        Log.i(TAG, "Detected Jitsi LoginDialog — filling credentials")
                        filledCredentials = true
                        editTexts[0].setText(BuildConfig.DEFAULT_USERNAME)
                        editTexts[1].setText(BuildConfig.DEFAULT_PASSWORD)
                        // Next tick (1s later) will find the freshly laid-out OK button and tap it
                        return
                    }
                    if (okClickAttempts < 4) {
                        okClickAttempts++
                        Log.i(TAG, "Tapping LoginDialog OK button (attempt #$okClickAttempts)")
                        clickViewOrClickableAncestor(okBtn)
                    }
                    return
                }
            }

            // Step 1: WaitForOwnerDialog ("I am the host" / "LOG-IN")
            if (!clickedIamHost) {
                val hostBtn = findButtonByText(textViews, setOf("i am the host", "i'm the host", "log in", "log-in", "login"))
                if (hostBtn != null) {
                    Log.i(TAG, "Detected WaitForOwnerDialog — clicking '${hostBtn.text}'")
                    clickedIamHost = true
                    clickViewOrClickableAncestor(hostBtn)
                    return
                }
            }
        }
    }

    private fun collectVisibleViews(
        view: View,
        editTexts: MutableList<EditText>,
        textViews: MutableList<TextView>
    ) {
        if (view.visibility != View.VISIBLE) return
        if (view is EditText) {
            editTexts.add(view)
        } else if (view is TextView) {
            textViews.add(view)
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                collectVisibleViews(view.getChildAt(i), editTexts, textViews)
            }
        }
    }

    private fun findButtonByText(textViews: List<TextView>, targets: Set<String>): TextView? =
        textViews.firstOrNull { tv ->
            val t = tv.text?.toString()?.trim()?.lowercase() ?: ""
            t in targets
        }

    private fun clickViewOrClickableAncestor(view: View) {
        if (view.width > 0 && view.height > 0) {
            val loc = IntArray(2)
            view.getLocationOnScreen(loc)
            val cx = loc[0] + view.width / 2f
            val cy = loc[1] + view.height / 2f
            Log.i(TAG, "Injecting Instrumentation tap at ($cx, $cy) for '${(view as? TextView)?.text}'")
            Thread {
                try {
                    val inst = Instrumentation()
                    val downTime = SystemClock.uptimeMillis()
                    val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, cx, cy, 0).apply {
                        source = InputDevice.SOURCE_TOUCHSCREEN
                    }
                    inst.sendPointerSync(down)
                    down.recycle()
                    Thread.sleep(60L)
                    val up = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, cx, cy, 0).apply {
                        source = InputDevice.SOURCE_TOUCHSCREEN
                    }
                    inst.sendPointerSync(up)
                    up.recycle()
                } catch (e: Exception) {
                    Log.w(TAG, "Instrumentation tap failed, falling back to performClick", e)
                    mainHandler.post {
                        var current: View? = view
                        while (current != null) {
                            if (current.isClickable && current.performClick()) return@post
                            current = current.parent as? View
                        }
                        view.performClick()
                    }
                }
            }.start()
            return
        }
        var current: View? = view
        while (current != null) {
            if (current.isClickable && current.performClick()) {
                return
            }
            current = current.parent as? View
        }
        view.performClick()
    }

    private fun hangUpAndExit(reason: String, exitWholeApp: Boolean) {
        if (!hangingUp.compareAndSet(false, true)) return
        shouldExitWholeApp = exitWholeApp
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

    private fun startRestoringWatcher() {
        stopRestoringWatcher()
        Thread({
            try {
                val proc = ProcessBuilder(
                    "logcat", "-v", "raw", "-T", "1", "-s", "JitsiMeetSDK:D"
                ).redirectErrorStream(true).start()
                logcatProcess = proc
                val reader = BufferedReader(InputStreamReader(proc.inputStream))
                while (!hangingUp.get() && !isFinishing && !isDestroyed) {
                    val line = reader.readLine() ?: break
                    val match = STREAMING_STATUS_REGEX.find(line) ?: continue
                    val trackId = match.groupValues[1]
                    val status = match.groupValues[2].lowercase()
                    handleRemoteStreamingStatus(trackId, status)
                }
            } catch (e: Exception) {
                if (!hangingUp.get() && !isFinishing && !isDestroyed) {
                    Log.w(TAG, "Restoring watcher stopped", e)
                }
            }
        }, "jitsi-restoring-watcher").start()
    }

    private fun stopRestoringWatcher() {
        restoringTimers.values.forEach { mainHandler.removeCallbacks(it) }
        restoringTimers.clear()
        try {
            logcatProcess?.destroy()
        } catch (_: Exception) {}
        logcatProcess = null
    }

    private fun clearRestoringTimersForPrefix(prefix: String) {
        val keys = restoringTimers.keys.filter { it.startsWith(prefix) }
        for (k in keys) {
            restoringTimers.remove(k)?.let { mainHandler.removeCallbacks(it) }
        }
    }

    private fun handleRemoteStreamingStatus(trackId: String, status: String) {
        if (status == "restoring") {
            if (restoringTimers.containsKey(trackId)) return
            Log.w(TAG, "Remote track $trackId entered 'restoring' — arming ${STUCK_RESTORING_TIMEOUT_MS / 1000}s recovery timer")
            val timer = Runnable {
                restoringTimers.remove(trackId)
                triggerAutoReconnect("track $trackId stuck in restoring")
            }
            restoringTimers[trackId] = timer
            mainHandler.postDelayed(timer, STUCK_RESTORING_TIMEOUT_MS)
        } else {
            val removed = restoringTimers.remove(trackId)
            if (removed != null) {
                mainHandler.removeCallbacks(removed)
                Log.i(TAG, "Remote track $trackId transitioned to '$status' — cancelled recovery timer")
            }
        }
    }

    private fun triggerAutoReconnect(reason: String) {
        if (hangingUp.get() || isFinishing || isDestroyed) return
        val now = System.currentTimeMillis()
        val last = lastAutoReconnectMs.get()
        if (now - last < AUTO_RECONNECT_COOLDOWN_MS) {
            Log.w(TAG, "Skipping auto-reconnect ($reason) — cooldown active")
            return
        }
        if (!lastAutoReconnectMs.compareAndSet(last, now)) return
        if (!hangingUp.compareAndSet(false, true)) return

        Log.w(TAG, "Auto-reconnecting call: $reason")
        stopRestoringWatcher()
        Toast.makeText(this, "Video frozen — reconnecting…", Toast.LENGTH_SHORT).show()

        @Suppress("DEPRECATION")
        val savedOptions = intent?.getParcelableExtra<JitsiMeetConferenceOptions>(JITSI_MEET_CONFERENCE_OPTIONS)
        val appCtx = applicationContext

        try {
            LocalBroadcastManager.getInstance(this)
                .sendBroadcast(BroadcastIntentHelper.buildHangUpIntent())
        } catch (_: Exception) {}
        try {
            leave()
        } catch (_: Exception) {}

        mainHandler.postDelayed({
            if (!isFinishing && !isDestroyed) {
                finish()
            }
            if (savedOptions != null) {
                Handler(Looper.getMainLooper()).postDelayed({
                    isInCall.set(false)
                    launch(appCtx, savedOptions)
                }, 1200L)
            }
        }, 700L)
    }

    companion object {
        private const val TAG = "JitsiNative-TvAct"
        private const val OSD_AUTO_HIDE_MS = 10_000L
        private const val BACK_EXIT_WINDOW_MS = 3_000L
        private const val STUCK_RESTORING_TIMEOUT_MS = 20_000L
        private const val AUTO_RECONNECT_COOLDOWN_MS = 90_000L
        private val STREAMING_STATUS_REGEX = Regex("""Emit track streaming status\([^)]*\)\s+(\S+):\s+(\w+)""")
        private const val SONY_SCREEN_OFF_ACTION = "com.sony.dtv.intent.action.SCREEN_OFF"
        private const val ACTION_JITSI_MEET_CONFERENCE = "org.jitsi.meet.CONFERENCE"
        private const val JITSI_MEET_CONFERENCE_OPTIONS = "JitsiMeetConferenceOptions"

        val isInCall = AtomicBoolean(false)
        private val lastAutoReconnectMs = AtomicLong(0L)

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
