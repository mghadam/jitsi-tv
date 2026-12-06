package com.bravia.jitsinative

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import org.jitsi.meet.sdk.JitsiMeetConferenceOptions
import org.jitsi.meet.sdk.JitsiMeetUserInfo
import java.net.MalformedURLException
import java.net.URL

class MainActivity : AppCompatActivity() {

    private lateinit var serverInput: EditText
    private lateinit var roomInput: EditText
    private lateinit var nameInput: EditText
    private lateinit var autoJoinCheck: CheckBox
    private lateinit var forceTurnCheck: CheckBox
    private var lastLaunchAtMs: Long = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        val savedServer = prefs.getString(KEY_SERVER, BuildConfig.DEFAULT_SERVER_URL) ?: BuildConfig.DEFAULT_SERVER_URL
        val savedRoom = prefs.getString(KEY_ROOM, BuildConfig.DEFAULT_ROOM) ?: BuildConfig.DEFAULT_ROOM
        val savedName = prefs.getString(KEY_NAME, BuildConfig.DEFAULT_DISPLAY_NAME) ?: BuildConfig.DEFAULT_DISPLAY_NAME
        val savedAutoJoin = prefs.getBoolean(KEY_AUTO_JOIN, BuildConfig.DEFAULT_AUTO_JOIN)
        val savedForceTurn = prefs.getBoolean(KEY_FORCE_TURN_RELAY, BuildConfig.DEFAULT_FORCE_TURN_RELAY)

        val scroll = ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(0xFF0F172A.toInt())
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(96, 48, 96, 48)
        }

        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                dp(560),
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val title = TextView(this).apply {
            text = "Jitsi TV HD (720p @ 30fps UVC)"
            textSize = 26f
            setTextColor(0xFFF8FAFC.toInt())
            setPadding(0, 0, 0, dp(8))
        }

        val subtitle = TextView(this).apply {
            text = "Native WebRTC + USB UVC webcam client for Android TV"
            textSize = 15f
            setTextColor(0xFF94A3B8.toInt())
            setPadding(0, 0, 0, dp(24))
        }

        serverInput = createField(
            initial = savedServer,
            hint = "https://meet.jit.si",
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        )
        roomInput = createField(
            initial = savedRoom,
            hint = "Room name",
            inputType = InputType.TYPE_CLASS_TEXT
        )
        nameInput = createField(
            initial = savedName,
            hint = "Display name",
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PERSON_NAME
        )

        autoJoinCheck = CheckBox(this).apply {
            text = "Auto-join room immediately when app opens"
            textSize = 15f
            isChecked = savedAutoJoin
            isFocusable = true
            setTextColor(0xFFCBD5E1.toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(12)
            }
        }

        forceTurnCheck = CheckBox(this).apply {
            text = "Force TURN Relay (TCP/TLS 443 — bypasses UDP throttling)"
            textSize = 15f
            isChecked = savedForceTurn
            isFocusable = true
            setTextColor(0xFFCBD5E1.toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(8)
            }
        }

        val joinBtn = Button(this).apply {
            text = "Join Call"
            textSize = 18f
            isAllCaps = false
            isFocusable = true
            setTextColor(0xFFFFFFFF.toInt())
            background = createButtonBackground()
            setPadding(dp(32), dp(14), dp(32), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(20)
            }
            setOnClickListener {
                val server = serverInput.text.toString().trim()
                val room = roomInput.text.toString().trim()
                val name = nameInput.text.toString().trim().ifEmpty { "TV User" }
                val autoJoin = autoJoinCheck.isChecked
                val forceTurn = forceTurnCheck.isChecked
                if (room.isEmpty()) {
                    Toast.makeText(this@MainActivity, "Please enter a room name", Toast.LENGTH_SHORT).show()
                    roomInput.requestFocus()
                    return@setOnClickListener
                }
                if (!isValidUrl(server)) {
                    Toast.makeText(this@MainActivity, "Please enter a valid server URL (https://...)", Toast.LENGTH_SHORT).show()
                    serverInput.requestFocus()
                    return@setOnClickListener
                }
                prefs.edit()
                    .putString(KEY_SERVER, server)
                    .putString(KEY_ROOM, room)
                    .putString(KEY_NAME, name)
                    .putBoolean(KEY_AUTO_JOIN, autoJoin)
                    .putBoolean(KEY_FORCE_TURN_RELAY, forceTurn)
                    .apply()
                joinConference(server = server, room = room, name = name, forceTurnRelay = forceTurn)
            }
        }

        form.addView(title)
        form.addView(subtitle)
        form.addView(createLabel("Jitsi Server URL"))
        form.addView(serverInput)
        form.addView(createLabel("Room Name"))
        form.addView(roomInput)
        form.addView(createLabel("Display Name"))
        form.addView(nameInput)
        form.addView(autoJoinCheck)
        form.addView(forceTurnCheck)
        form.addView(joinBtn)

        root.addView(form)
        scroll.addView(root)
        setContentView(scroll)

        // Focus Join immediately if a room is already configured; otherwise focus Room input
        if (savedRoom.isNotBlank()) {
            joinBtn.requestFocus()
        } else {
            roomInput.requestFocus()
        }

        ensurePermissions()
        val launchedByIntent = handleIntent(intent)
        if (!launchedByIntent && savedAutoJoin && savedRoom.isNotBlank() && isValidUrl(savedServer)) {
            joinConference(
                server = savedServer,
                room = savedRoom,
                name = savedName.ifBlank { "TV User" },
                forceTurnRelay = savedForceTurn
            )
        }
    }

    private fun createLabel(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 14f
        setTextColor(0xFFCBD5E1.toInt())
        setPadding(0, dp(10), 0, dp(4))
    }

    private fun createField(initial: String, hint: String, inputType: Int): EditText = EditText(this).apply {
        setText(initial)
        this.hint = hint
        this.inputType = inputType
        imeOptions = EditorInfo.IME_ACTION_NEXT or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        isSingleLine = true
        textSize = 16f
        setTextColor(0xFFF8FAFC.toInt())
        setHintTextColor(0xFF64748B.toInt())
        background = createInputBackground()
        setPadding(dp(16), dp(12), dp(16), dp(12))
    }

    private fun createInputBackground(): StateListDrawable {
        val focused = GradientDrawable().apply {
            setColor(0xFF1E293B.toInt())
            cornerRadius = dp(8).toFloat()
            setStroke(dp(2), 0xFF38BDF8.toInt())
        }
        val normal = GradientDrawable().apply {
            setColor(0xFF1E293B.toInt())
            cornerRadius = dp(8).toFloat()
            setStroke(dp(1), 0xFF334155.toInt())
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(intArrayOf(), normal)
        }
    }

    private fun createButtonBackground(): StateListDrawable {
        val focused = GradientDrawable().apply {
            setColor(0xFF0284C7.toInt())
            cornerRadius = dp(8).toFloat()
            setStroke(dp(3), 0xFFF8FAFC.toInt())
        }
        val normal = GradientDrawable().apply {
            setColor(0xFF2563EB.toInt())
            cornerRadius = dp(8).toFloat()
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(intArrayOf(), normal)
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun isValidUrl(url: String): Boolean = try {
        val parsed = URL(url)
        parsed.protocol == "https" || parsed.protocol == "http"
    } catch (_: MalformedURLException) {
        false
    }

    private fun handleIntent(intent: Intent?): Boolean {
        val room = intent?.getStringExtra("room")?.trim()
        if (!room.isNullOrEmpty()) {
            val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            val fallbackServer = prefs.getString(KEY_SERVER, BuildConfig.DEFAULT_SERVER_URL) ?: BuildConfig.DEFAULT_SERVER_URL
            val fallbackName = prefs.getString(KEY_NAME, BuildConfig.DEFAULT_DISPLAY_NAME) ?: BuildConfig.DEFAULT_DISPLAY_NAME
            val fallbackForceTurn = prefs.getBoolean(KEY_FORCE_TURN_RELAY, BuildConfig.DEFAULT_FORCE_TURN_RELAY)
            val server = intent.getStringExtra("server")?.trim().takeUnless { it.isNullOrEmpty() } ?: fallbackServer
            val name = intent.getStringExtra("name")?.trim().takeUnless { it.isNullOrEmpty() } ?: fallbackName
            val forceTurn = if (intent.hasExtra("forceTurnRelay")) {
                intent.getBooleanExtra("forceTurnRelay", fallbackForceTurn)
            } else {
                fallbackForceTurn
            }
            joinConference(server, room, name, forceTurn)
            return true
        }
        return false
    }

    private fun ensurePermissions() {
        val needed = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.CAMERA)
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (needed.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, needed.toTypedArray(), 2001)
        }
    }

    private fun joinConference(server: String, room: String, name: String, forceTurnRelay: Boolean) {
        val now = System.currentTimeMillis()
        if (now - lastLaunchAtMs < 2000L) {
            return
        }
        lastLaunchAtMs = now

        val userInfo = JitsiMeetUserInfo().apply {
            displayName = name
        }
        val builder = JitsiMeetConferenceOptions.Builder()
            .setServerURL(URL(server))
            .setRoom(room)
            .setUserInfo(userInfo)
            .setAudioMuted(false)
            .setVideoMuted(false)
            .setConfigOverride("resolution", 720)
            .setConfigOverride("p2p.enabled", false)
            .setConfigOverride("startWithAudioMuted", false)
            .setConfigOverride("startWithVideoMuted", false)
            .setFeatureFlag("prejoinpage.enabled", false)
            .setFeatureFlag("welcomepage.enabled", false)
            .setFeatureFlag("pip.enabled", false)
            .setFeatureFlag("invite.enabled", false)
            .setFeatureFlag("toolbox.enabled", false)
            .setFeatureFlag("notifications.enabled", false)
            .setFeatureFlag("meeting-name.enabled", false)
            .setFeatureFlag("conference-timer.enabled", false)
            .setFeatureFlag("raise-hand.enabled", false)
            .setFeatureFlag("reactions.enabled", false)
            .setFeatureFlag("chat.enabled", false)
            .setFeatureFlag("overflow-menu.enabled", false)

        if (forceTurnRelay) {
            builder
                .setConfigOverride("forceTurnRelay", true)
                .setConfigOverride("p2p.iceTransportPolicy", "relay")
        }

        TvJitsiActivity.launch(this, builder.build())
    }

    companion object {
        private const val PREFS_NAME = "jitsi_tv_prefs"
        private const val KEY_SERVER = "server"
        private const val KEY_ROOM = "room"
        private const val KEY_NAME = "name"
        private const val KEY_AUTO_JOIN = "auto_join"
        private const val KEY_FORCE_TURN_RELAY = "force_turn_relay"
    }
}
