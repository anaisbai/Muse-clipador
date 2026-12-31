package com.kaur.museclipador

import android.content.Context
import android.view.KeyEvent
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

enum class PointerPhase { DOWN, MOVE, UP }

data class PointerFrame(
    val pointerId: Int,
    val prevX: Float, val prevY: Float,
    val x: Float, val y: Float,
    val phase: PointerPhase
)

/** Quem realmente injeta os toques: acessibilidade ou servidor ADB (shell). */
interface Injector {
    val name: String
    fun frame(frames: List<PointerFrame>, tickMs: Long)
    fun releaseAll()
}

/**
 * Motor de mapeamento.
 *
 * Decisões anti-bug (câmera / analógico / tiro):
 * - Um único thread de tick (polling configurável) monta TODOS os dedos ativos
 *   num único frame. Nunca despacha gestos concorrentes disputando entre si,
 *   que é a causa clássica de câmera travando e tiro falhando.
 * - Cada dedo tem id fixo enquanto está pressionado; soltar um dedo nunca
 *   cancela os outros (analógico + câmera + tiro ao mesmo tempo).
 * - Câmera: ao chegar perto da borda da área, o dedo levanta e pousa de novo
 *   no centro no tick seguinte, sem arrastar de volta (sem giro invertido).
 * - Delta do mouse é acumulado entre ticks e limitado, então um pico de
 *   movimento não vira um salto gigante de câmera.
 * - Suspender/digitar/parar sempre solta todos os dedos (watchdog), para
 *   nenhum toque ficar "preso" na tela do jogo.
 */
object Engine {
    @Volatile var running = false
        private set
    @Volatile var suspended = false
        private set
    /** Visão de jogo suspensa: câmera solta, mouse vira setinha livre. */
    @Volatile var cameraSuspended = false
        private set
    @Volatile var cursorX = -1f
    @Volatile var cursorY = -1f
    var onCursorChanged: (() -> Unit)? = null
    /** Editor aguardando o usuário apertar uma tecla para criar o botão. */
    @Volatile var keyCapture: ((Int) -> Unit)? = null
    @Volatile var lastKeyAt = 0L
    @Volatile var lastMouseAt = 0L
    @Volatile var profile: Profile? = null
    @Volatile var settings: AppSettings = AppSettings()
    @Volatile var injector: Injector? = null
    @Volatile var screenW = 1080
    @Volatile var screenH = 2400
    @Volatile var density = 2.5f
    var onStateChanged: (() -> Unit)? = null

    private class Pointer(val id: Int, var x: Float, var y: Float) {
        var prevX = x
        var prevY = y
        var phase = PointerPhase.DOWN
    }

    private val pointers = ConcurrentHashMap<String, Pointer>()
    private val usedIds = ConcurrentHashMap.newKeySet<Int>()
    private val heldKeys = ConcurrentHashMap.newKeySet<Int>()
    private val loopMacros = ConcurrentHashMap<String, Boolean>()
    private var tickExec: ScheduledExecutorService? = null
    private var macroExec: ScheduledExecutorService? = null

    private val accumDx = AtomicInteger(0)
    private val accumDy = AtomicInteger(0)
    @Volatile private var camX = -1f
    @Volatile private var camY = -1f
    @Volatile private var camRecenterPending = false
    @Volatile private var joyVecX = 0f
    @Volatile private var joyVecY = 0f

    fun start(ctx: Context) {
        profile = Store.activeProfile(ctx)
        settings = Store.loadSettings(ctx)
        suspended = settings.typingMode
        if (running) return
        running = true
        val hz = settings.pollingHz.coerceIn(30, 240)
        val tickMs = (1000L / hz).coerceAtLeast(4)
        tickExec = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "muse-tick").apply { isDaemon = true; priority = Thread.MAX_PRIORITY }
        }.also {
            it.scheduleAtFixedRate({ runCatching { tick(tickMs) } }, 0, tickMs, TimeUnit.MILLISECONDS)
        }
        macroExec = Executors.newScheduledThreadPool(2) { r ->
            Thread(r, "muse-macro").apply { isDaemon = true }
        }
        ServerLink.tryConnect(ctx)
        onStateChanged?.invoke()
    }

    fun stop() {
        running = false
        cameraSuspended = false
        keyCapture = null
        releaseAllPointers()
        tickExec?.shutdownNow(); tickExec = null
        macroExec?.shutdownNow(); macroExec = null
        heldKeys.clear(); loopMacros.clear()
        onStateChanged?.invoke()
    }

    fun setSuspended(value: Boolean) {
        if (suspended == value) return
        suspended = value
        if (value) {
            releaseAllPointers()
            heldKeys.clear(); loopMacros.clear()
            accumDx.set(0); accumDy.set(0)
        }
        onStateChanged?.invoke()
    }

    fun reload(ctx: Context) {
        val wasRunning = running
        if (wasRunning) releaseAllPointers()
        profile = Store.activeProfile(ctx)
        settings = Store.loadSettings(ctx)
        camX = -1f; camY = -1f
    }

    // ---------------------------------------------------------------- entrada

    /** Retorna true se a tecla foi consumida pelo mapeamento. */
    fun onKey(code: Int, down: Boolean): Boolean {
        if (down) lastKeyAt = System.currentTimeMillis()
        // Editor capturando tecla: apertou G, cria botão G; espaço, cria espaço.
        keyCapture?.let { capture ->
            if (down) {
                keyCapture = null
                capture(code)
            }
            return true
        }
        val p = profile ?: return false
        if (!running) return false

        // Tecla da Visão de jogo: suspende/libera a câmera (mouse livre com setinha).
        val cameraNode = p.nodes.firstOrNull { it.type == NodeType.CAMERA }
        if (cameraNode != null && (code == cameraNode.suspendKeyCode || code == KeyEvent.KEYCODE_F8)) {
            if (down && code !in heldKeys) setCameraSuspended(!cameraSuspended)
            if (down) heldKeys.add(code) else heldKeys.remove(code)
            return true
        }
        // Com a visão suspensa, clique do mouse toca onde a setinha está.
        if (cameraSuspended && code < 0) {
            if (down) pointerDown("cursor", cursorX, cursorY) else pointerUp("cursor")
            return true
        }

        // Suspender/digitar funciona mesmo suspenso (é como volta).
        val suspendNode = p.nodes.firstOrNull { it.type == NodeType.SUSPEND && it.keyCode == code }
        if (suspendNode != null) {
            if (down && code !in heldKeys) setSuspended(!suspended)
            if (down) heldKeys.add(code) else heldKeys.remove(code)
            return true
        }
        if (suspended) return false // digitação normal: tecla passa pro jogo

        val wasHeld = code in heldKeys
        if (down) heldKeys.add(code) else heldKeys.remove(code)
        if (down && wasHeld) return true // ignora auto-repeat do teclado

        var consumed = false
        for (node in p.nodes) {
            when (node.type) {
                NodeType.TOUCH, NodeType.FIRE -> if (node.keyCode == code) {
                    consumed = true
                    if (down) pointerDown("node:${node.id}", node.x * screenW, node.y * screenH)
                    else pointerUp("node:${node.id}")
                }
                NodeType.MACRO -> if (node.keyCode == code) {
                    consumed = true
                    handleMacroKey(node, down)
                }
                NodeType.JOYSTICK -> if (code in JOYSTICK_KEYS) consumed = true
                else -> Unit
            }
        }
        return consumed
    }

    fun onMouseButton(code: Int, down: Boolean): Boolean = onKey(code, down)

    fun setCameraSuspended(value: Boolean) {
        if (cameraSuspended == value) return
        cameraSuspended = value
        if (value) {
            pointerUp("cam")
            camRecenterPending = false
            if (cursorX < 0f) { cursorX = screenW / 2f; cursorY = screenH / 2f }
        }
        accumDx.set(0); accumDy.set(0)
        onStateChanged?.invoke()
        onCursorChanged?.invoke()
    }

    fun onMouseDelta(dx: Int, dy: Int) {
        lastMouseAt = System.currentTimeMillis()
        if (!running || suspended) return
        if (cameraSuspended) {
            // Setinha própria do mapeador anda pela tela.
            if (cursorX < 0f) { cursorX = screenW / 2f; cursorY = screenH / 2f }
            cursorX = (cursorX + dx * 1.4f).coerceIn(0f, screenW.toFloat())
            cursorY = (cursorY + dy * 1.4f).coerceIn(0f, screenH.toFloat())
            onCursorChanged?.invoke()
            return
        }
        // Limita picos: um delta absurdo (troca de dispositivo) não gira a câmera 360°.
        accumDx.addAndGet(dx.coerceIn(-600, 600))
        accumDy.addAndGet(dy.coerceIn(-600, 600))
    }

    fun onScroll(steps: Int) {
        if (!running || suspended || steps == 0) return
        val code = if (steps > 0) Keys.SCROLL_UP else Keys.SCROLL_DOWN
        val repeats = (abs(steps) * settings.scrollSpeed).roundToInt().coerceIn(1, 10)
        repeat(repeats) {
            onKey(code, true)
            macroExec?.schedule({ onKey(code, false) }, 40, TimeUnit.MILLISECONDS)
        }
    }

    // ---------------------------------------------------------------- macros

    private fun handleMacroKey(node: KeyNode, down: Boolean) {
        val macro = profile?.macroById(node.macroId) ?: return
        when (macro.mode) {
            MacroMode.DOWN -> if (down) runMacroActions(macro.actions)
            MacroMode.UP -> if (!down) runMacroActions(macro.actions)
            MacroMode.DOWN_UP -> runMacroActions(if (down) macro.actions else macro.upActions)
            MacroMode.LOOP -> {
                if (down) {
                    loopMacros[node.id] = true
                    macroExec?.execute {
                        while (loopMacros[node.id] == true && running && !suspended) {
                            runMacroActions(macro.actions)
                            val total = macro.actions.sumOf { it.delayMs + it.durationMs }.coerceAtLeast(60)
                            Thread.sleep(total)
                        }
                    }
                } else loopMacros[node.id] = false
            }
        }
    }

    private fun runMacroActions(actions: List<MacroAction>) {
        val exec = macroExec ?: return
        var at = settings.commandDelayMs
        for (action in actions) {
            at += action.delayMs
            val key = "macro:${System.nanoTime()}"
            exec.schedule({
                if (running && !suspended) pointerDown(key, action.x * screenW, action.y * screenH)
            }, at, TimeUnit.MILLISECONDS)
            exec.schedule({ pointerUp(key) }, at + action.durationMs.coerceAtLeast(20), TimeUnit.MILLISECONDS)
            at += action.durationMs
        }
    }

    // ---------------------------------------------------------------- dedos

    private fun allocId(): Int {
        for (i in 0 until 20) if (usedIds.add(i)) return i
        return 19
    }

    private fun pointerDown(key: String, x: Float, y: Float) {
        pointers.computeIfAbsent(key) { Pointer(allocId(), x, y) }
    }

    private fun pointerUp(key: String) {
        pointers[key]?.let { it.phase = PointerPhase.UP }
    }

    private fun releaseAllPointers() {
        if (pointers.isEmpty()) { injector?.releaseAll(); return }
        pointers.values.forEach { it.phase = PointerPhase.UP }
        // Frame final imediato para nenhum toque ficar preso.
        runCatching { dispatchFrame(16) }
        pointers.clear(); usedIds.clear()
        injector?.releaseAll()
    }

    // ---------------------------------------------------------------- tick

    private fun tick(tickMs: Long) {
        if (!running || suspended) return
        updateJoystick()
        updateCamera()
        dispatchFrame(tickMs)
    }

    private fun updateJoystick() {
        val node = profile?.nodes?.firstOrNull { it.type == NodeType.JOYSTICK } ?: return
        var tx = 0f; var ty = 0f
        if (KeyEvent.KEYCODE_W in heldKeys || KeyEvent.KEYCODE_DPAD_UP in heldKeys) ty -= 1f
        if (KeyEvent.KEYCODE_S in heldKeys || KeyEvent.KEYCODE_DPAD_DOWN in heldKeys) ty += 1f
        if (KeyEvent.KEYCODE_A in heldKeys || KeyEvent.KEYCODE_DPAD_LEFT in heldKeys) tx -= 1f
        if (KeyEvent.KEYCODE_D in heldKeys || KeyEvent.KEYCODE_DPAD_RIGHT in heldKeys) tx += 1f
        val len = hypot(tx, ty)
        if (len > 1f) { tx /= len; ty /= len }
        // Suavização leve: responde rápido sem tremer nas diagonais.
        joyVecX += (tx - joyVecX) * 0.65f
        joyVecY += (ty - joyVecY) * 0.65f
        val active = tx != 0f || ty != 0f || hypot(joyVecX, joyVecY) > 0.08f
        val cx = node.x * screenW; val cy = node.y * screenH
        val radius = node.radiusDp * density
        if (active) {
            pointerDown("joy", cx, cy)
            pointers["joy"]?.let {
                it.x = cx + joyVecX * radius
                it.y = cy + joyVecY * radius
            }
        } else {
            joyVecX = 0f; joyVecY = 0f
            pointerUp("joy")
        }
    }

    private fun updateCamera() {
        if (cameraSuspended) return
        val node = profile?.nodes?.firstOrNull { it.type == NodeType.CAMERA } ?: return
        val cx = node.x * screenW; val cy = node.y * screenH
        val radius = node.radiusDp * density

        if (camRecenterPending) {
            // Tick seguinte ao levantamento: pousa no centro e só então consome o delta.
            camX = cx; camY = cy
            camRecenterPending = false
            pointerDown("cam", cx, cy)
            return
        }
        val dx = accumDx.getAndSet(0)
        val dy = accumDy.getAndSet(0)
        if (camX < 0f) { camX = cx; camY = cy }
        if (dx == 0 && dy == 0 && !pointers.containsKey("cam")) return

        val ads = Keys.MOUSE_RIGHT in heldKeys
        // Sensibilidade X/Y mora dentro da Visão de jogo (perfil).
        val baseX = profile?.sensX ?: settings.mouseSensitivity
        val baseY = profile?.sensY ?: settings.mouseSensitivity
        val adsFactor = if (ads) settings.adsSensitivity / settings.mouseSensitivity.coerceAtLeast(0.1f) else 1f
        var moveX = dx * baseX * adsFactor * if (settings.invertX) -1f else 1f
        var moveY = dy * baseY * adsFactor * if (settings.invertY) -1f else 1f
        // Compensação de recuo: enquanto atira, puxa a câmera pra baixo.
        val firing = profile?.nodes?.any {
            it.type == NodeType.FIRE && it.keyCode in heldKeys
        } == true
        if (firing && settings.recoilControl > 0f) moveY += settings.recoilControl

        camX += moveX; camY += moveY
        pointerDown("cam", camX, camY)
        pointers["cam"]?.let { it.x = camX; it.y = camY }

        val offset = hypot(camX - cx, camY - cy)
        val nearEdge = camX < 48f || camY < 48f || camX > screenW - 48f || camY > screenH - 48f
        if (offset > radius * 1.9f || nearEdge) {
            pointerUp("cam")
            camRecenterPending = true
        }
    }

    private fun dispatchFrame(tickMs: Long) {
        if (pointers.isEmpty()) return
        val frames = mutableListOf<PointerFrame>()
        val finished = mutableListOf<String>()
        for ((key, p) in pointers) {
            val phase = when {
                p.phase == PointerPhase.UP -> PointerPhase.UP
                p.phase == PointerPhase.DOWN -> PointerPhase.DOWN
                else -> PointerPhase.MOVE
            }
            frames += PointerFrame(p.id, p.prevX, p.prevY, p.x, p.y, phase)
            p.prevX = p.x; p.prevY = p.y
            if (phase == PointerPhase.UP) finished += key else p.phase = PointerPhase.MOVE
        }
        val delay = settings.commandDelayMs
        if (delay > 0 && tickExec != null && Thread.currentThread().name != "muse-delay") {
            val snapshot = frames.toList()
            macroExec?.schedule({ injector?.frame(snapshot, tickMs) }, delay, TimeUnit.MILLISECONDS)
        } else {
            injector?.frame(frames, tickMs)
        }
        for (key in finished) pointers.remove(key)?.let { usedIds.remove(it.id) }
    }

    private val JOYSTICK_KEYS = setOf(
        KeyEvent.KEYCODE_W, KeyEvent.KEYCODE_A, KeyEvent.KEYCODE_S, KeyEvent.KEYCODE_D,
        KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
        KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT
    )
}
