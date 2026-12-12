package com.fcmapper

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.hardware.input.InputManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.InputDevice
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import rikka.shizuku.Shizuku

class MainActivity : Activity() {

    private lateinit var statusText: TextView
    private lateinit var inputManager: InputManager

    private val shizukuPermissionListener =
        Shizuku.OnRequestPermissionResultListener { _, _ -> updateStatus() }

    private val inputDeviceListener = object : InputManager.InputDeviceListener {
        override fun onInputDeviceAdded(deviceId: Int) = runOnUiThread { updateStatus() }
        override fun onInputDeviceRemoved(deviceId: Int) = runOnUiThread { updateStatus() }
        override fun onInputDeviceChanged(deviceId: Int) = runOnUiThread { updateStatus() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        inputManager = getSystemService(Context.INPUT_SERVICE) as InputManager
        Shizuku.addRequestPermissionResultListener(shizukuPermissionListener)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 10)
        }

        val dp = resources.displayMetrics.density
        val pad = (20 * dp).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, (48 * dp).toInt(), pad, pad)
            setBackgroundColor(Color.parseColor("#121212"))
        }

        val title = TextView(this).apply {
            text = "FC Controller Mapper"
            textSize = 24f
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, (12 * dp).toInt())
        }

        statusText = TextView(this).apply {
            textSize = 15f
            setTextColor(Color.LTGRAY)
            setPadding(0, 0, 0, (20 * dp).toInt())
        }

        val btnOverlay = makeButton("1. Allow Overlay Permission", "#2B2B2B") {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
        }

        val btnShizuku = makeButton("2. Allow Shizuku Permission", "#2B2B2B") {
            if (!Shizuku.pingBinder()) {
                Toast.makeText(this, "Open the Shizuku app and start it first!", Toast.LENGTH_LONG).show()
            } else if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                Toast.makeText(this, "Shizuku already granted!", Toast.LENGTH_SHORT).show()
            } else {
                Shizuku.requestPermission(100)
            }
        }

        val btnStart = makeButton("3. START ALWAYS-ON MAPPER", "#1B8A3D") {
            if (!Settings.canDrawOverlays(this)) {
                Toast.makeText(this, "Grant Overlay Permission first", Toast.LENGTH_SHORT).show()
                return@makeButton
            }
            if (!Shizuku.pingBinder() || Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
                Toast.makeText(this, "Start & grant Shizuku first", Toast.LENGTH_SHORT).show()
                return@makeButton
            }
            startForegroundService(Intent(this, OverlayService::class.java))
            Toast.makeText(
                this,
                "Mapper ON! Open FC Mobile and tap the floating MAP button to place buttons.",
                Toast.LENGTH_LONG
            ).show()
            updateStatus()
        }

        val btnStop = makeButton("STOP MAPPER", "#B82828") {
            stopService(Intent(this, OverlayService::class.java))
            updateStatus()
        }

        val guide = TextView(this).apply {
            text = "\nHow to use:\n" +
                "• Connect your Xbox-layout controller (Bluetooth or USB).\n" +
                "• Tap START ALWAYS-ON MAPPER.\n" +
                "• Open FC Mobile (or any app) with your finger.\n" +
                "• In a match, tap the tiny floating MAP pill → drag LS, A, B, X, Y onto the game buttons → tap DONE.\n" +
                "• Hold A, B, X, or Y + flick Right Stick (Up/Down/Left/Right) to swipe from that button."
            textSize = 14f
            setTextColor(Color.parseColor("#AAAAAA"))
            setPadding(0, (16 * dp).toInt(), 0, 0)
        }

        root.addView(title)
        root.addView(statusText)
        root.addView(btnOverlay)
        root.addView(btnShizuku)
        root.addView(btnStart)
        root.addView(btnStop)
        root.addView(guide)

        setContentView(ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#121212"))
            addView(root)
        })
    }

    override fun onResume() {
        super.onResume()
        inputManager.registerInputDeviceListener(inputDeviceListener, null)
        updateStatus()
    }

    override fun onPause() {
        super.onPause()
        inputManager.unregisterInputDeviceListener(inputDeviceListener)
    }

    override fun onDestroy() {
        Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener)
        super.onDestroy()
    }

    private fun makeButton(label: String, hexColor: String, onClick: () -> Unit): Button {
        val dp = resources.displayMetrics.density
        return Button(this).apply {
            text = label
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor(hexColor))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = (12 * dp).toInt()
            }
            setOnClickListener { onClick() }
        }
    }

    private fun findConnectedControllerName(): String {
        for (id in InputDevice.getDeviceIds()) {
            val dev = InputDevice.getDevice(id) ?: continue
            val isGamepad = (dev.sources and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD
            val isJoystick = (dev.sources and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK
            if (isGamepad || isJoystick) return dev.name
        }
        return "None detected (connect Bluetooth/USB)"
    }

    private fun updateStatus() {
        val overlayOk = Settings.canDrawOverlays(this)
        val shizukuRunning = Shizuku.pingBinder()
        val shizukuGranted = shizukuRunning &&
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        val controller = findConnectedControllerName()
        val running = OverlayService.isRunning

        statusText.text = buildString {
            appendLine("Overlay Permission: ${if (overlayOk) "GRANTED" else "MISSING"}")
            appendLine(
                "Shizuku: ${
                    when {
                        shizukuGranted -> "READY"
                        shizukuRunning -> "PERMISSION NEEDED"
                        else -> "NOT RUNNING"
                    }
                }"
            )
            appendLine("Controller: $controller")
            append("Mapper Service: ${if (running) "ALWAYS ON" else "OFF"}")
        }
    }
}
