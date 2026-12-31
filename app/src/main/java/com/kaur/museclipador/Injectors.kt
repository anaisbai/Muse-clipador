package com.kaur.museclipador

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Path
import android.view.KeyEvent
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.concurrent.thread

/**
 * Injetor via Acessibilidade (dispatchGesture).
 * Todos os dedos ativos vão num único GestureDescription por tick, usando
 * continueStroke — é o que permite analógico + câmera + tiro simultâneos
 * sem um gesto cancelar o outro.
 */
class AccessibilityInjector(private val service: AccessibilityService) : Injector {
    override val name = "Acessibilidade"
    override val needsHeartbeat = true
    private val strokes = HashMap<Int, GestureDescription.StrokeDescription>()
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private var lastDispatchAt = 0L
    private var pending: List<PointerFrame>? = null

    private val callback = object : AccessibilityService.GestureResultCallback() {
        override fun onCompleted(gestureDescription: GestureDescription?) {
            Engine.gesturesOk++
        }
        override fun onCancelled(gestureDescription: GestureDescription?) {
            Engine.gesturesCancelled++
            synchronized(this@AccessibilityInjector) { strokes.clear() }
        }
    }

    @Synchronized
    override fun frame(frames: List<PointerFrame>, tickMs: Long) {
        if (frames.isEmpty()) return
        // Tap rápido DOWN+UP: um gesto só, atômico, 70ms (pular/agachar).
        val downIds = frames.filter { it.phase == PointerPhase.DOWN }.map { it.pointerId }.toSet()
        val taps = frames.filter { it.phase == PointerPhase.UP && it.pointerId in downIds }
        val rest = frames.filter { !(it.pointerId in taps.map { t -> t.pointerId }) }
        if (taps.isNotEmpty() && rest.isEmpty()) {
            dispatchTap(taps)
            return
        }
        val hasEdge = frames.any { it.phase != PointerPhase.MOVE }
        val nowMs = System.currentTimeMillis()
        // Coalesce MOVE/heartbeat a ~40Hz: gesto novo não cancela o anterior.
        if (!hasEdge && nowMs - lastDispatchAt < 25) {
            pending = frames
            return
        }
        lastDispatchAt = nowMs
        dispatch(frames, tickMs)
    }

    private fun dispatchTap(taps: List<PointerFrame>) {
        runCatching {
            val builder = GestureDescription.Builder()
            for (f in taps) {
                val path = Path().apply {
                    moveTo(f.x, f.y)
                    lineTo(f.x + 0.1f, f.y)
                }
                builder.addStroke(GestureDescription.StrokeDescription(path, 0, 70, false))
                strokes.remove(f.pointerId)
            }
            service.dispatchGesture(builder.build(), callback, handler)
            Engine.lastFrameAt = System.currentTimeMillis()
        }
    }

    private fun dispatch(frames: List<PointerFrame>, tickMs: Long) {
        if (frames.isEmpty()) return
        runCatching {
            val builder = GestureDescription.Builder()
            // Duração curta, perto do tick: gesto novo não cancela o anterior
            // e o heartbeat mantém o dedo vivo enquanto segura a tecla.
            val duration = 40L
            for (f in frames) {
                val path = Path().apply {
                    moveTo(f.prevX, f.prevY)
                    lineTo(if (f.x == f.prevX) f.x + 0.1f else f.x, f.y)
                }
                val willContinue = f.phase != PointerPhase.UP
                val previous = strokes[f.pointerId]
                val stroke = if (f.phase == PointerPhase.DOWN || previous == null) {
                    GestureDescription.StrokeDescription(path, 0, duration, willContinue)
                } else {
                    previous.continueStroke(path, 0, duration, willContinue)
                }
                if (willContinue) strokes[f.pointerId] = stroke else strokes.remove(f.pointerId)
                builder.addStroke(stroke)
            }
            val ok = service.dispatchGesture(builder.build(), callback, handler)
            Engine.lastFrameAt = System.currentTimeMillis()
            if (!ok) {
                Engine.gesturesCancelled++
                strokes.clear()
            }
        }.onFailure {
            Engine.gesturesCancelled++
            strokes.clear()
        }
    }

    @Synchronized
    override fun releaseAll() = strokes.clear()
}

/**
 * Injetor via servidor ativado por ADB (usuário shell, sem ROOT).
 * É o caminho de menor latência e multitouch real, igual ao método de
 * ativação dos mapeadores comerciais: o servidor injeta MotionEvents de
 * touchscreen e lê teclado/mouse direto do /dev/input.
 */
class ServerInjector(private val writer: BufferedWriter) : Injector {
    override val name = "Servidor ADB (sem ROOT)"

    @Synchronized
    override fun frame(frames: List<PointerFrame>, tickMs: Long) {
        runCatching {
            for (f in frames) {
                val cmd = when (f.phase) {
                    PointerPhase.DOWN -> "D"
                    PointerPhase.MOVE -> "M"
                    PointerPhase.UP -> "U"
                }
                writer.write("$cmd ${f.pointerId} ${f.x.toInt()} ${f.y.toInt()}\n")
            }
            writer.flush()
        }.onFailure { ServerLink.disconnect() }
    }

    @Synchronized
    override fun releaseAll() {
        runCatching { writer.write("R\n"); writer.flush() }
    }
}

/** Conexão com o servidor de ativação (localhost:27183). */
object ServerLink {
    const val PORT = 27183
    @Volatile var connected = false
        private set
    @Volatile var status: String = "não conectado"
    @Volatile var lastInputAt = 0L
    @Volatile var connectedAt = 0L
    private var socket: Socket? = null
    @Volatile private var connecting = false
    private var pendingWriter: BufferedWriter? = null

    /** Servidor provou que lê teclado/mouse recentemente? */
    fun alive(): Boolean =
        connected && (System.currentTimeMillis() - connectedAt < 6000 ||
            System.currentTimeMillis() - lastInputAt < 6000)

    fun tryConnect(ctx: Context) {
        if (connected || connecting) return
        connecting = true
        thread(name = "muse-server-link", isDaemon = true) {
            runCatching {
                val s = Socket()
                s.connect(InetSocketAddress("127.0.0.1", PORT), 800)
                s.tcpNoDelay = true
                socket = s
                val writer = BufferedWriter(OutputStreamWriter(s.getOutputStream()))
                val reader = BufferedReader(InputStreamReader(s.getInputStream()))
                connected = true
                connectedAt = System.currentTimeMillis()
                status = "conectado, aguardando confirmação do servidor…"
                pendingWriter = writer
                Engine.onStateChanged?.invoke()
                // Servidor manda entrada bruta: KEY <evdev> <0|1>, REL <dx> <dy>,
                // BTN <código> <0|1>, SCROLL <passos>
                while (true) {
                    val line = reader.readLine() ?: break
                    handleLine(line.trim())
                }
            }
            disconnect()
            connecting = false
        }
    }

    private fun handleLine(line: String) {
        val parts = line.split(' ')
        if (parts.isEmpty()) return
        if (parts[0] == "STATUS" || parts[0] == "HELLO") {
            status = line
            // Só vira injetor principal se o servidor confirma injeção OK.
            if (line.contains("injector=ok") || line.contains("injector=inputmanager") ||
                line.contains("injector=global") || line.contains("injector=iinputmanager")
            ) {
                pendingWriter?.let { Engine.injector = ServerInjector(it) }
            }
            Engine.onStateChanged?.invoke()
            return
        }
        if (parts.size < 2) return
        lastInputAt = System.currentTimeMillis()
        when (parts[0]) {
            "KEY" -> EvdevMap.toKeyCode(parts[1].toIntOrNull() ?: return)
                ?.let { Engine.onKey(it, parts.getOrNull(2) == "1") }
            "REL" -> Engine.onMouseDelta(
                parts[1].toIntOrNull() ?: 0, parts.getOrNull(2)?.toIntOrNull() ?: 0
            )
            "BTN" -> {
                val code = when (parts[1].toIntOrNull()) {
                    272 -> Keys.MOUSE_LEFT
                    273 -> Keys.MOUSE_RIGHT
                    274 -> Keys.MOUSE_MIDDLE
                    275 -> Keys.MOUSE_X1
                    276 -> Keys.MOUSE_X2
                    else -> return
                }
                Engine.onMouseButton(code, parts.getOrNull(2) == "1")
            }
            "SCROLL" -> Engine.onScroll(parts[1].toIntOrNull() ?: 0)
        }
    }

    fun disconnect() {
        val was = connected
        connected = false
        status = "não conectado"
        pendingWriter = null
        runCatching { socket?.close() }
        socket = null
        if (was) {
            // Volta pro injetor de acessibilidade se ele estiver disponível.
            Engine.injector = MapperAccessibilityService.instance?.let { AccessibilityInjector(it) }
            Engine.onStateChanged?.invoke()
        }
    }
}

/** Códigos evdev (linux/input-event-codes.h) -> KeyEvent do Android. */
object EvdevMap {
    private val map = HashMap<Int, Int>().apply {
        put(1, KeyEvent.KEYCODE_ESCAPE)
        val digits = listOf(
            KeyEvent.KEYCODE_1, KeyEvent.KEYCODE_2, KeyEvent.KEYCODE_3, KeyEvent.KEYCODE_4,
            KeyEvent.KEYCODE_5, KeyEvent.KEYCODE_6, KeyEvent.KEYCODE_7, KeyEvent.KEYCODE_8,
            KeyEvent.KEYCODE_9, KeyEvent.KEYCODE_0
        )
        digits.forEachIndexed { i, code -> put(2 + i, code) }
        put(14, KeyEvent.KEYCODE_DEL); put(15, KeyEvent.KEYCODE_TAB)
        // Linha QWERTY
        listOf(
            KeyEvent.KEYCODE_Q, KeyEvent.KEYCODE_W, KeyEvent.KEYCODE_E, KeyEvent.KEYCODE_R,
            KeyEvent.KEYCODE_T, KeyEvent.KEYCODE_Y, KeyEvent.KEYCODE_U, KeyEvent.KEYCODE_I,
            KeyEvent.KEYCODE_O, KeyEvent.KEYCODE_P
        ).forEachIndexed { i, code -> put(16 + i, code) }
        put(28, KeyEvent.KEYCODE_ENTER); put(29, KeyEvent.KEYCODE_CTRL_LEFT)
        listOf(
            KeyEvent.KEYCODE_A, KeyEvent.KEYCODE_S, KeyEvent.KEYCODE_D, KeyEvent.KEYCODE_F,
            KeyEvent.KEYCODE_G, KeyEvent.KEYCODE_H, KeyEvent.KEYCODE_J, KeyEvent.KEYCODE_K,
            KeyEvent.KEYCODE_L
        ).forEachIndexed { i, code -> put(30 + i, code) }
        put(42, KeyEvent.KEYCODE_SHIFT_LEFT)
        listOf(
            KeyEvent.KEYCODE_Z, KeyEvent.KEYCODE_X, KeyEvent.KEYCODE_C, KeyEvent.KEYCODE_V,
            KeyEvent.KEYCODE_B, KeyEvent.KEYCODE_N, KeyEvent.KEYCODE_M
        ).forEachIndexed { i, code -> put(44 + i, code) }
        put(54, KeyEvent.KEYCODE_SHIFT_RIGHT); put(56, KeyEvent.KEYCODE_ALT_LEFT)
        put(57, KeyEvent.KEYCODE_SPACE)
        listOf(
            KeyEvent.KEYCODE_F1, KeyEvent.KEYCODE_F2, KeyEvent.KEYCODE_F3, KeyEvent.KEYCODE_F4,
            KeyEvent.KEYCODE_F5, KeyEvent.KEYCODE_F6, KeyEvent.KEYCODE_F7, KeyEvent.KEYCODE_F8,
            KeyEvent.KEYCODE_F9, KeyEvent.KEYCODE_F10
        ).forEachIndexed { i, code -> put(59 + i, code) }
        put(87, KeyEvent.KEYCODE_F11); put(88, KeyEvent.KEYCODE_F12)
        put(97, KeyEvent.KEYCODE_CTRL_RIGHT); put(100, KeyEvent.KEYCODE_ALT_RIGHT)
        put(103, KeyEvent.KEYCODE_DPAD_UP); put(105, KeyEvent.KEYCODE_DPAD_LEFT)
        put(106, KeyEvent.KEYCODE_DPAD_RIGHT); put(108, KeyEvent.KEYCODE_DPAD_DOWN)
        put(12, KeyEvent.KEYCODE_MINUS); put(13, KeyEvent.KEYCODE_EQUALS)
        put(26, KeyEvent.KEYCODE_LEFT_BRACKET); put(27, KeyEvent.KEYCODE_RIGHT_BRACKET)
        put(39, KeyEvent.KEYCODE_SEMICOLON); put(40, KeyEvent.KEYCODE_APOSTROPHE)
        put(41, KeyEvent.KEYCODE_GRAVE); put(43, KeyEvent.KEYCODE_BACKSLASH)
        put(51, KeyEvent.KEYCODE_COMMA); put(52, KeyEvent.KEYCODE_PERIOD)
        put(53, KeyEvent.KEYCODE_SLASH); put(58, KeyEvent.KEYCODE_CAPS_LOCK)
        put(102, KeyEvent.KEYCODE_MOVE_HOME); put(104, KeyEvent.KEYCODE_PAGE_UP)
        put(107, KeyEvent.KEYCODE_MOVE_END); put(109, KeyEvent.KEYCODE_PAGE_DOWN)
        put(110, KeyEvent.KEYCODE_INSERT); put(111, KeyEvent.KEYCODE_FORWARD_DEL)
        put(125, KeyEvent.KEYCODE_META_LEFT); put(126, KeyEvent.KEYCODE_META_RIGHT)
        // Teclado numérico
        put(71, KeyEvent.KEYCODE_NUMPAD_7); put(72, KeyEvent.KEYCODE_NUMPAD_8)
        put(73, KeyEvent.KEYCODE_NUMPAD_9); put(75, KeyEvent.KEYCODE_NUMPAD_4)
        put(76, KeyEvent.KEYCODE_NUMPAD_5); put(77, KeyEvent.KEYCODE_NUMPAD_6)
        put(79, KeyEvent.KEYCODE_NUMPAD_1); put(80, KeyEvent.KEYCODE_NUMPAD_2)
        put(81, KeyEvent.KEYCODE_NUMPAD_3); put(82, KeyEvent.KEYCODE_NUMPAD_0)
        put(83, KeyEvent.KEYCODE_NUMPAD_DOT); put(96, KeyEvent.KEYCODE_NUMPAD_ENTER)
        put(98, KeyEvent.KEYCODE_NUMPAD_DIVIDE); put(55, KeyEvent.KEYCODE_NUMPAD_MULTIPLY)
        put(74, KeyEvent.KEYCODE_NUMPAD_SUBTRACT); put(78, KeyEvent.KEYCODE_NUMPAD_ADD)
    }

    fun toKeyCode(evdev: Int): Int? = map[evdev]
}
