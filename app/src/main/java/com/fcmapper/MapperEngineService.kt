package com.fcmapper

import android.os.Process
import android.os.SystemClock
import android.view.InputDevice
import android.view.InputEvent
import android.view.MotionEvent
import java.io.FileInputStream
import java.lang.reflect.Method
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.system.exitProcess

class MapperEngineService : IMapperService.Stub() {

    companion object {
        private const val EV_SYN = 0
        private const val EV_KEY = 1
        private const val EV_ABS = 3

        // Standard Linux / Android Xbox-layout button scan codes
        private const val CODE_A = 304
        private const val CODE_B = 305
        private const val CODE_X = 307
        private const val CODE_Y = 308

        // Fixed multi-touch pointer IDs
        private const val PTR_LS = 0
        private const val PTR_A = 1
        private const val PTR_B = 2
        private const val PTR_X = 3
        private const val PTR_Y = 4

        private const val LS_DEADZONE = 0.14f
        private const val RS_TRIGGER = 0.45f
        private const val RS_RESET = 0.20f
    }

    private data class GamepadInfo(
        val path: String,
        val name: String,
        val lxMin: Int, val lxMax: Int,
        val lyMin: Int, val lyMax: Int,
        val rxCode: Int, val rxMin: Int, val rxMax: Int,
        val ryCode: Int, val ryMin: Int, val ryMax: Int
    )

    private val running = AtomicBoolean(true)
    private val active = AtomicBoolean(true)

    @Volatile private var controllerStatus = "Searching for controller..."

    // Mapped screen coordinates
    @Volatile private var lsX = 320f
    @Volatile private var lsY = 760f
    @Volatile private var lsRadius = 150f
    @Volatile private var aX = 1650f
    @Volatile private var aY = 860f
    @Volatile private var bX = 1880f
    @Volatile private var bY = 760f
    @Volatile private var xX = 1520f
    @Volatile private var xY = 690f
    @Volatile private var yX = 1750f
    @Volatile private var yY = 600f
    @Volatile private var swipeDist = 175f

    private val injector = TouchInjector()
    private val swipeExecutor = Executors.newSingleThreadExecutor()
    private val stateLock = Any()

    // Live analog & button state
    private var lxNorm = 0f
    private var lyNorm = 0f
    private var rxNorm = 0f
    private var ryNorm = 0f
    private var lsDown = false
    private var rsTriggered = false

    private val heldButtons = ArrayList<Int>()
    private var activeSwipeBtn = -1
    private var swipeInProgress = false
    private var releasedDuringSwipe = false

    private val readerThread = Thread({ readLoop() }, "FCMapperReader")

    init {
        readerThread.isDaemon = true
        readerThread.start()
    }

    override fun destroy() {
        running.set(false)
        active.set(false)
        injector.releaseAll()
        swipeExecutor.shutdownNow()
        exitProcess(0)
    }

    override fun updateConfig(
        lsX: Float, lsY: Float, lsRadius: Float,
        aX: Float, aY: Float,
        bX: Float, bY: Float,
        xX: Float, xY: Float,
        yX: Float, yY: Float,
        swipeDist: Float
    ) {
        this.lsX = lsX
        this.lsY = lsY
        this.lsRadius = lsRadius
        this.aX = aX
        this.aY = aY
        this.bX = bX
        this.bY = bY
        this.xX = xX
        this.xY = xY
        this.yX = yX
        this.yY = yY
        this.swipeDist = swipeDist
    }

    override fun setActive(isActive: Boolean) {
        val wasActive = active.getAndSet(isActive)
        if (wasActive && !isActive) {
            resetAllInput()
        }
    }

    override fun getControllerStatus(): String = controllerStatus

    private fun resetAllInput() {
        synchronized(stateLock) {
            heldButtons.clear()
            activeSwipeBtn = -1
            swipeInProgress = false
            releasedDuringSwipe = false
            lsDown = false
            rsTriggered = false
            lxNorm = 0f
            lyNorm = 0f
            rxNorm = 0f
            ryNorm = 0f
        }
        injector.releaseAll()
    }

    private fun readLoop() {
        val is64 = Process.is64Bit()
        val eventSize = if (is64) 24 else 16
        val typeOffset = if (is64) 16 else 8
        val codeOffset = if (is64) 18 else 10
        val valueOffset = if (is64) 20 else 12
        val buf = ByteArray(eventSize)

        while (running.get()) {
            val pad = findGamepad()
            if (pad == null) {
                controllerStatus = "Waiting for Xbox controller..."
                try {
                    Thread.sleep(1500)
                } catch (_: InterruptedException) {
                    break
                }
                continue
            }

            controllerStatus = "Connected: ${pad.name}"
            try {
                FileInputStream(pad.path).use { fis ->
                    while (running.get()) {
                        var offset = 0
                        while (offset < eventSize) {
                            val read = fis.read(buf, offset, eventSize - offset)
                            if (read <= 0) throw java.io.EOFException("Disconnected")
                            offset += read
                        }

                        if (!active.get()) continue

                        val bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)
                        val type = bb.getShort(typeOffset).toInt() and 0xFFFF
                        val code = bb.getShort(codeOffset).toInt() and 0xFFFF
                        val value = bb.getInt(valueOffset)

                        when (type) {
                            EV_KEY -> handleButton(code, value)
                            EV_ABS -> handleAxis(pad, code, value)
                            EV_SYN -> if (code == 0) handleSync()
                        }
                    }
                }
            } catch (_: Exception) {
                resetAllInput()
                controllerStatus = "Controller disconnected. Reconnecting..."
                try {
                    Thread.sleep(1000)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }
    }

    private fun btnCoords(ptrId: Int): Pair<Float, Float> = when (ptrId) {
        PTR_A -> aX to aY
        PTR_B -> bX to bY
        PTR_X -> xX to xY
        PTR_Y -> yX to yY
        else -> 0f to 0f
    }

    private fun handleButton(code: Int, value: Int) {
        val ptrId = when (code) {
            CODE_A -> PTR_A
            CODE_B -> PTR_B
            CODE_X -> PTR_X
            CODE_Y -> PTR_Y
            else -> return
        }

        if (value == 1) {
            val (bx, by) = btnCoords(ptrId)
            synchronized(stateLock) {
                heldButtons.remove(ptrId)
                heldButtons.add(ptrId)
                if (activeSwipeBtn == ptrId) {
                    releasedDuringSwipe = false
                }
            }
            injector.down(ptrId, bx, by)
        } else if (value == 0) {
            var deferUp = false
            synchronized(stateLock) {
                heldButtons.remove(ptrId)
                if (activeSwipeBtn == ptrId && swipeInProgress) {
                    releasedDuringSwipe = true
                    deferUp = true
                } else if (activeSwipeBtn == ptrId) {
                    activeSwipeBtn = -1
                }
            }
            if (!deferUp) {
                injector.up(ptrId)
            }
        }
    }

    private fun handleAxis(pad: GamepadInfo, code: Int, value: Int) {
        when (code) {
            0 -> lxNorm = normalize(value, pad.lxMin, pad.lxMax)
            1 -> lyNorm = normalize(value, pad.lyMin, pad.lyMax)
            pad.rxCode -> rxNorm = normalize(value, pad.rxMin, pad.rxMax)
            pad.ryCode -> ryNorm = normalize(value, pad.ryMin, pad.ryMax)
        }
    }

    private fun handleSync() {
        // 1. Left Joystick smooth virtual drag
        var lx = lxNorm
        var ly = lyNorm
        val lMag = hypot(lx, ly)
        if (lMag < LS_DEADZONE) {
            if (lsDown) {
                lsDown = false
                injector.up(PTR_LS)
            }
        } else {
            if (lMag > 1f) {
                lx /= lMag
                ly /= lMag
            }
            val tx = lsX + lx * lsRadius
            val ty = lsY + ly * lsRadius
            if (!lsDown) {
                lsDown = true
                injector.down(PTR_LS, tx, ty)
            } else {
                injector.move(PTR_LS, tx, ty)
            }
        }

        // 2. Right Joystick directional swipe on any held face button (A, B, X, or Y)
        val rMag = hypot(rxNorm, ryNorm)
        if (!rsTriggered && rMag >= RS_TRIGGER) {
            val targetBtn: Int?
            synchronized(stateLock) {
                targetBtn = heldButtons.lastOrNull()
                if (targetBtn != null) {
                    rsTriggered = true
                    activeSwipeBtn = targetBtn
                    swipeInProgress = true
                    releasedDuringSwipe = false
                }
            }

            if (targetBtn != null) {
                val dist = swipeDist
                val dx: Float
                val dy: Float
                if (abs(rxNorm) >= abs(ryNorm)) {
                    dx = if (rxNorm > 0f) dist else -dist
                    dy = 0f
                } else {
                    dx = 0f
                    dy = if (ryNorm > 0f) dist else -dist
                }

                val (startX, startY) = btnCoords(targetBtn)
                swipeExecutor.execute {
                    val steps = 6
                    for (i in 1..steps) {
                        val frac = i.toFloat() / steps.toFloat()
                        injector.move(targetBtn, startX + dx * frac, startY + dy * frac)
                        try {
                            Thread.sleep(7)
                        } catch (_: InterruptedException) {
                            return@execute
                        }
                    }

                    var shouldLiftNow = false
                    synchronized(stateLock) {
                        swipeInProgress = false
                        if (activeSwipeBtn == targetBtn && releasedDuringSwipe) {
                            shouldLiftNow = true
                            activeSwipeBtn = -1
                            releasedDuringSwipe = false
                        }
                    }
                    if (shouldLiftNow) {
                        injector.up(targetBtn)
                    }
                }
            }
        } else if (rsTriggered && rMag <= RS_RESET) {
            rsTriggered = false
            swipeExecutor.execute {
                val btnToReset: Int
                synchronized(stateLock) {
                    btnToReset = activeSwipeBtn
                    activeSwipeBtn = -1
                }
                if (btnToReset != -1) {
                    // Lift finger to trigger the FC Mobile skill/swipe action
                    injector.up(btnToReset)
                    try {
                        Thread.sleep(25)
                    } catch (_: InterruptedException) {
                        return@execute
                    }
                    // If user is still holding the button (e.g. X to keep sprinting), press back down
                    val stillHeld = synchronized(stateLock) { heldButtons.contains(btnToReset) }
                    if (stillHeld && active.get()) {
                        val (bx, by) = btnCoords(btnToReset)
                        injector.down(btnToReset, bx, by)
                    }
                }
            }
        }
    }

    private fun normalize(value: Int, min: Int, max: Int): Float {
        if (max == min) return 0f
        val norm = ((value - min).toFloat() / (max - min).toFloat()) * 2f - 1f
        return norm.coerceIn(-1f, 1f)
    }

    private fun findGamepad(): GamepadInfo? {
        var proc: java.lang.Process? = null
        try {
            proc = ProcessBuilder("getevent", "-p").redirectErrorStream(true).start()
            val lines = proc.inputStream.bufferedReader().readLines()

            var devPath: String? = null
            var devName = "Xbox Controller"
            var section = ""
            var hasBtnA = false
            val absMap = HashMap<Int, Pair<Int, Int>>()

            val absRegex = Regex("""([0-9a-fA-F]{4})\s*:\s*value\s+-?\d+,\s*min\s+(-?\d+),\s*max\s+(-?\d+)""")
            val btnARegex = Regex("""\b0130\b""")

            fun buildIfValid(): GamepadInfo? {
                val path = devPath ?: return null
                if (!hasBtnA) return null
                val lx = absMap[0] ?: return null
                val ly = absMap[1] ?: return null

                // Auto-detect Right Stick axes for both USB (3,4) and Bluetooth (2,5) Xbox layouts
                val (rxCode, ryCode) = when {
                    absMap.containsKey(3) && absMap.containsKey(4) && absMap[3] == lx -> 3 to 4
                    absMap.containsKey(2) && absMap.containsKey(5) && absMap[2] == lx -> 2 to 5
                    absMap.containsKey(3) && absMap.containsKey(4) -> 3 to 4
                    absMap.containsKey(2) && absMap.containsKey(5) -> 2 to 5
                    else -> -1 to -1
                }
                val rx = absMap[rxCode] ?: (0 to 0)
                val ry = absMap[ryCode] ?: (0 to 0)

                return GamepadInfo(
                    path = path,
                    name = devName,
                    lxMin = lx.first, lxMax = lx.second,
                    lyMin = ly.first, lyMax = ly.second,
                    rxCode = rxCode, rxMin = rx.first, rxMax = rx.second,
                    ryCode = ryCode, ryMin = ry.first, ryMax = ry.second
                )
            }

            for (line in lines) {
                val trimmed = line.trim()
                if (trimmed.startsWith("add device")) {
                    buildIfValid()?.let { return it }
                    devPath = trimmed.substringAfter(":").trim()
                    devName = "Xbox Controller"
                    section = ""
                    hasBtnA = false
                    absMap.clear()
                } else if (trimmed.startsWith("name:")) {
                    devName = trimmed.substringAfter("\"").substringBeforeLast("\"")
                } else if (trimmed.startsWith("KEY (")) {
                    section = "KEY"
                    if (btnARegex.containsMatchIn(trimmed)) hasBtnA = true
                } else if (trimmed.startsWith("ABS (")) {
                    section = "ABS"
                    absRegex.find(trimmed)?.let { m ->
                        absMap[m.groupValues[1].toInt(16)] =
                            m.groupValues[2].toInt() to m.groupValues[3].toInt()
                    }
                } else if (trimmed.startsWith("REL (") || trimmed.startsWith("MSC (") ||
                    trimmed.startsWith("LED (") || trimmed.startsWith("FF (") ||
                    trimmed.startsWith("input props:")
                ) {
                    section = ""
                } else {
                    if (section == "KEY" && btnARegex.containsMatchIn(trimmed)) {
                        hasBtnA = true
                    } else if (section == "ABS") {
                        absRegex.find(trimmed)?.let { m ->
                            absMap[m.groupValues[1].toInt(16)] =
                                m.groupValues[2].toInt() to m.groupValues[3].toInt()
                        }
                    }
                }
            }
            return buildIfValid()
        } catch (_: Exception) {
            return null
        } finally {
            proc?.destroy()
        }
    }

    private class TouchInjector {
        private data class Pointer(val id: Int, var x: Float, var y: Float)

        private val lock = Any()
        private val pointers = ArrayList<Pointer>()
        private var downTime = 0L

        private val inputManager: Any
        private val injectMethod: Method

        init {
            // Android 14/15/16 uses InputManagerGlobal; Android 12/13 uses InputManager
            val cls = try {
                Class.forName("android.hardware.input.InputManagerGlobal")
            } catch (_: ClassNotFoundException) {
                Class.forName("android.hardware.input.InputManager")
            }
            inputManager = cls.getDeclaredMethod("getInstance").invoke(null)!!
            injectMethod = cls.getMethod(
                "injectInputEvent",
                InputEvent::class.java,
                Int::class.javaPrimitiveType
            )
        }

        fun down(id: Int, x: Float, y: Float) = synchronized(lock) {
            val existing = pointers.find { it.id == id }
            if (existing != null) {
                existing.x = x
                existing.y = y
                dispatch(MotionEvent.ACTION_MOVE, SystemClock.uptimeMillis())
                return
            }
            pointers.add(Pointer(id, x, y))
            val now = SystemClock.uptimeMillis()
            if (pointers.size == 1) {
                downTime = now
                dispatch(MotionEvent.ACTION_DOWN, now)
            } else {
                val idx = pointers.size - 1
                val action = MotionEvent.ACTION_POINTER_DOWN or
                    (idx shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
                dispatch(action, now)
            }
        }

        fun move(id: Int, x: Float, y: Float) = synchronized(lock) {
            val p = pointers.find { it.id == id } ?: return
            p.x = x
            p.y = y
            dispatch(MotionEvent.ACTION_MOVE, SystemClock.uptimeMillis())
        }

        fun up(id: Int) = synchronized(lock) {
            val idx = pointers.indexOfFirst { it.id == id }
            if (idx == -1) return
            val now = SystemClock.uptimeMillis()
            if (pointers.size == 1) {
                dispatch(MotionEvent.ACTION_UP, now)
                pointers.removeAt(idx)
            } else {
                val action = MotionEvent.ACTION_POINTER_UP or
                    (idx shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
                dispatch(action, now)
                pointers.removeAt(idx)
            }
        }

        fun releaseAll() = synchronized(lock) {
            while (pointers.isNotEmpty()) {
                up(pointers.last().id)
            }
        }

        private fun dispatch(action: Int, eventTime: Long) {
            val count = pointers.size
            if (count == 0) return

            val props = Array(count) { i ->
                MotionEvent.PointerProperties().apply {
                    id = pointers[i].id
                    toolType = MotionEvent.TOOL_TYPE_FINGER
                }
            }
            val coords = Array(count) { i ->
                MotionEvent.PointerCoords().apply {
                    x = pointers[i].x
                    y = pointers[i].y
                    pressure = 1.0f
                    size = 1.0f
                }
            }

            val event = MotionEvent.obtain(
                downTime,
                eventTime,
                action,
                count,
                props,
                coords,
                0,
                0,
                1.0f,
                1.0f,
                0,
                0,
                InputDevice.SOURCE_TOUCHSCREEN,
                0
            )
            try {
                injectMethod.invoke(inputManager, event, 0) // 0 = ASYNC (zero lag)
            } catch (_: Exception) {
            } finally {
                event.recycle()
            }
        }
    }
}
