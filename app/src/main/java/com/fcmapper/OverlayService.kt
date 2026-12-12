package com.fcmapper

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import rikka.shizuku.Shizuku
import kotlin.math.hypot

class OverlayService : Service() {

    companion object {
        @Volatile var isRunning = false
        private const val CHANNEL_ID = "fc_mapper_channel"
        private const val PREFS_NAME = "fc_mapper_layout"
    }

    private lateinit var wm: WindowManager
    private var mapperService: IMapperService? = null
    private var isEditMode = false

    private var toggleButton: TextView? = null
    private var stopButton: TextView? = null
    private val markerViews = ArrayList<View>()

    private val userServiceArgs by lazy {
        Shizuku.UserServiceArgs(
            ComponentName(packageName, MapperEngineService::class.java.name)
        )
            .daemon(false)
            .processNameSuffix("mapper")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            mapperService = IMapperService.Stub.asInterface(service)
            pushConfigToEngine()
            runCatching { mapperService?.setActive(!isEditMode) }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            mapperService = null
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager

        startAsForeground()
        createFloatingToggle()

        if (Shizuku.pingBinder()) {
            runCatching { Shizuku.bindUserService(userServiceArgs, serviceConnection) }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return START_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        hideLayoutMarkers()
        toggleButton?.let { runCatching { wm.removeView(it) } }
        stopButton?.let { runCatching { wm.removeView(it) } }
        runCatching { mapperService?.setActive(false) }
        runCatching { Shizuku.unbindUserService(userServiceArgs, serviceConnection, true) }
        super.onDestroy()
    }

    private fun startAsForeground() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "FC Mapper Always-On Service",
            NotificationManager.IMPORTANCE_LOW
        )
        nm.createNotificationChannel(channel)

        val notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("FC Controller Mapper Active")
            .setContentText("Always-on mapping running. Tap MAP on screen to move buttons.")
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(101, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(101, notification)
        }
    }

    private fun baseOverlayParams(w: Int, h: Int, x: Int, y: Int): WindowManager.LayoutParams {
        return WindowManager.LayoutParams(
            w,
            h,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            this.x = x
            this.y = y
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
    }

    private fun createFloatingToggle() {
        val dp = resources.displayMetrics.density
        val pill = TextView(this).apply {
            text = "MAP"
            textSize = 12f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding((12 * dp).toInt(), (6 * dp).toInt(), (12 * dp).toInt(), (6 * dp).toInt())
            background = GradientDrawable().apply {
                setColor(Color.argb(140, 20, 20, 20))
                cornerRadius = 18 * dp
                setStroke((1.5f * dp).toInt(), Color.argb(180, 255, 255, 255))
            }
        }

        val params = baseOverlayParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            (20 * dp).toInt(),
            (40 * dp).toInt()
        )

        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var dragged = false

        pill.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startX = params.x
                    startY = params.y
                    dragged = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (hypot(dx, dy) > 15f) dragged = true
                    if (dragged) {
                        params.x = (startX + dx).toInt()
                        params.y = (startY + dy).toInt()
                        wm.updateViewLayout(pill, params)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!dragged) toggleEditMode()
                    true
                }
                else -> false
            }
        }

        toggleButton = pill
        wm.addView(pill, params)
    }

    private fun toggleEditMode() {
        isEditMode = !isEditMode
        val dp = resources.displayMetrics.density
        val pill = toggleButton ?: return

        if (isEditMode) {
            runCatching { mapperService?.setActive(false) }
            pill.text = "DONE"
            (pill.background as? GradientDrawable)?.setColor(Color.argb(230, 16, 150, 72))
            showStopButton(dp)
            showLayoutMarkers()
        } else {
            pill.text = "MAP"
            (pill.background as? GradientDrawable)?.setColor(Color.argb(140, 20, 20, 20))
            stopButton?.let { runCatching { wm.removeView(it) } }
            stopButton = null
            hideLayoutMarkers()
            pushConfigToEngine()
            runCatching { mapperService?.setActive(true) }
        }
    }

    private fun showStopButton(dp: Float) {
        if (stopButton != null) return
        val btn = TextView(this).apply {
            text = "STOP"
            textSize = 12f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding((12 * dp).toInt(), (6 * dp).toInt(), (12 * dp).toInt(), (6 * dp).toInt())
            background = GradientDrawable().apply {
                setColor(Color.argb(230, 195, 35, 35))
                cornerRadius = 18 * dp
            }
            setOnClickListener { stopSelf() }
        }
        val params = baseOverlayParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            (110 * dp).toInt(),
            (40 * dp).toInt()
        )
        stopButton = btn
        wm.addView(btn, params)
    }

    private fun getSavedOrDefault(key: String, defaultVal: Float): Float {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getFloat(key, defaultVal)
    }

    private fun saveCoord(keyX: String, keyY: String, x: Float, y: Float) {
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putFloat(keyX, x)
            .putFloat(keyY, y)
            .apply()
    }

    private fun showLayoutMarkers() {
        hideLayoutMarkers()
        val bounds = wm.maximumWindowMetrics.bounds
        val w = bounds.width().toFloat()
        val h = bounds.height().toFloat()
        val dp = resources.displayMetrics.density

        addDraggableMarker(
            label = "LS",
            keyX = "ls_x", keyY = "ls_y",
            defaultX = w * 0.16f, defaultY = h * 0.72f,
            sizePx = (72 * dp).toInt(),
            color = Color.argb(190, 90, 90, 110)
        )
        addDraggableMarker(
            label = "A",
            keyX = "a_x", keyY = "a_y",
            defaultX = w * 0.78f, defaultY = h * 0.80f,
            sizePx = (56 * dp).toInt(),
            color = Color.argb(200, 34, 177, 76) // Xbox Green
        )
        addDraggableMarker(
            label = "B",
            keyX = "b_x", keyY = "b_y",
            defaultX = w * 0.89f, defaultY = h * 0.72f,
            sizePx = (56 * dp).toInt(),
            color = Color.argb(200, 220, 45, 45) // Xbox Red
        )
        addDraggableMarker(
            label = "X",
            keyX = "x_x", keyY = "x_y",
            defaultX = w * 0.72f, defaultY = h * 0.65f,
            sizePx = (56 * dp).toInt(),
            color = Color.argb(200, 35, 115, 225) // Xbox Blue
        )
        addDraggableMarker(
            label = "Y",
            keyX = "y_x", keyY = "y_y",
            defaultX = w * 0.83f, defaultY = h * 0.56f,
            sizePx = (56 * dp).toInt(),
            color = Color.argb(200, 230, 180, 20) // Xbox Yellow
        )
    }

    private fun addDraggableMarker(
        label: String,
        keyX: String,
        keyY: String,
        defaultX: Float,
        defaultY: Float,
        sizePx: Int,
        color: Int
    ) {
        val centerX = getSavedOrDefault(keyX, defaultX)
        val centerY = getSavedOrDefault(keyY, defaultY)
        saveCoord(keyX, keyY, centerX, centerY)

        val dp = resources.displayMetrics.density
        val circle = TextView(this).apply {
            text = label
            textSize = 16f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(color)
                setStroke((2 * dp).toInt(), Color.WHITE)
            }
        }

        val half = sizePx / 2f
        val params = baseOverlayParams(
            sizePx,
            sizePx,
            (centerX - half).toInt(),
            (centerY - half).toInt()
        )

        circle.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                    val rx = event.rawX
                    val ry = event.rawY
                    params.x = (rx - half).toInt()
                    params.y = (ry - half).toInt()
                    wm.updateViewLayout(circle, params)
                    saveCoord(keyX, keyY, rx, ry)
                    true
                }
                else -> true
            }
        }

        markerViews.add(circle)
        wm.addView(circle, params)
    }

    private fun hideLayoutMarkers() {
        for (v in markerViews) {
            runCatching { wm.removeView(v) }
        }
        markerViews.clear()
    }

    private fun pushConfigToEngine() {
        val bounds = wm.maximumWindowMetrics.bounds
        val w = bounds.width().toFloat()
        val h = bounds.height().toFloat()
        val dp = resources.displayMetrics.density

        val lsX = getSavedOrDefault("ls_x", w * 0.16f)
        val lsY = getSavedOrDefault("ls_y", h * 0.72f)
        val aX = getSavedOrDefault("a_x", w * 0.78f)
        val aY = getSavedOrDefault("a_y", h * 0.80f)
        val bX = getSavedOrDefault("b_x", w * 0.89f)
        val bY = getSavedOrDefault("b_y", h * 0.72f)
        val xX = getSavedOrDefault("x_x", w * 0.72f)
        val xY = getSavedOrDefault("x_y", h * 0.65f)
        val yX = getSavedOrDefault("y_x", w * 0.83f)
        val yY = getSavedOrDefault("y_y", h * 0.56f)

        val lsRadius = 68f * dp
        val swipeDist = 78f * dp

        runCatching {
            mapperService?.updateConfig(
                lsX, lsY, lsRadius,
                aX, aY,
                bX, bY,
                xX, xY,
                yX, yY,
                swipeDist
            )
        }
    }
}
