package com.kaur.museclipador

import android.content.Context
import android.view.KeyEvent
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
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
    /** Acessibilidade precisa de frame de continuação mesmo com dedo parado. */
    val needsHeartbeat: Boolean get() = false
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
    @Volatile var lastKeyDiag = "nenhuma tecla ainda"
    @Volatile var lastFrameAt = 0L
    @Volatile var gesturesOk = 0
    @Volatile var gesturesCancelled = 0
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
        var sentDown = false
    }

    private val lock = ReentrantLock()
    private var delayExec: ScheduledExecutorService? = null
    @Volatile private var keyCaptureAt = 0L
    @Volatile private var camIdleTicks = 0
    @Volatile private var fireStartedAt = 0L

    fun armKeyCapture(capture: (Int) -> Unit) {
        keyCaptureAt = System.currentTimeMillis()
        keyCapture = capture
    }

    private val pointers = ConcurrentHashMap<String, Pointer>()
    private val usedIds = ConcurrentHashMap.newKeySet<Int>()
    private val heldKeys = ConcurrentHashMap.newKeySet<Int>()
    private val keyOrder = java.util.Collections.synchronizedList(mutableListOf<Int>())
    @Volatile var joyVecXPublic = 0f
    @Volatile var joyVecYPublic = 0f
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

    @Synchronized
    fun start(ctx: Context) {
        profile = Store.activeProfile(ctx)
        settings = Store.loadSettings(ctx)
        if (running) { ServerLink.tryConnect(ctx); return }
        suspended = settings.typingMode
        running = true
        val hz = settings.pollingHz.coerceIn(30, 240)
        val tickUs = 1_000_000L / hz
        val tickMs = (tickUs / 1000).coerceAtLeast(1)
        tickExec = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "muse-tick").apply { isDaemon = true; priority = Thread.MAX_PRIORITY }
        }.also {
            it.scheduleWithFixedDelay({ runCatching { tick(tickMs) } }, 0, tickUs, TimeUnit.MICROSECONDS)
        }
        macroExec = Executors.newScheduledThreadPool(4) { r ->
            Thread(r, "muse-macro").apply { isDaemon = true }
        }
        delayExec = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "muse-delay").apply { isDaemon = true }
        }
        ServerLink.tryConnect(ctx)
        // Reconecta sozinho se o Shizuku/ADB ativar depois do jogo aberto.
        Thread {
            while (running) {
                Thread.sleep(3000)
                if (running && !ServerLink.connected) ServerLink.tryConnect(ctx)
            }
        }.apply { isDaemon = true; name = "muse-reconnect" }.start()
        onStateChanged?.invoke()
    }

    @Synchronized
    fun stop() {
        running = false
        cameraSuspended = false
        keyCapture = null
        tickExec?.shutdownNow()
        runCatching { tickExec?.awaitTermination(150, TimeUnit.MILLISECONDS) }
        tickExec = null
        releaseAllPointers()
        macroExec?.shutdownNow(); macroExec = null
        delayExec?.shutdownNow(); delayExec = null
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
        if (running) releaseAllPointers()
        heldKeys.clear(); loopMacros.clear()
        camRecenterPending = false
        joyVecX = 0f; joyVecY = 0f
        profile = Store.activeProfile(ctx)
        settings = Store.loadSettings(ctx)
        camX = -1f; camY = -1f
        ServerLink.tryConnect(ctx)
    }

    // ---------------------------------------------------------------- entrada

    /** Retorna true se a tecla foi consumida pelo mapeamento. */
    private val lastKeyEvent = ConcurrentHashMap<Int, Long>()

    fun onKey(code: Int, down: Boolean): Boolean {
        // Dedupe: mesma tecla/fase vindo de acessibilidade + servidor.
        val dedupeKey = code * 2 + if (down) 1 else 0
        val nowMs = System.currentTimeMillis()
        val last = lastKeyEvent[dedupeKey] ?: 0L
        if (nowMs - last < 60 && keyCapture == null) return true
        lastKeyEvent[dedupeKey] = nowMs
        if (down) lastKeyAt = nowMs
        // Editor capturando tecla: apertou G, cria botão G; espaço, cria espaço.
        keyCapture?.let { capture ->
            if (System.currentTimeMillis() - keyCaptureAt > 10_000) {
                keyCapture = null
            } else {
                if (down) {
                    keyCapture = null
                    if (code != KeyEvent.KEYCODE_ESCAPE) capture(code)
                }
                return true
            }
        }
        val p = profile ?: return false
        if (!running) return false

        // Tecla da Visão de jogo: suspende/libera a câmera (mouse livre com setinha).
        val cameraNode = p.nodes.firstOrNull { it.type == NodeType.CAMERA }
        if (!suspended && cameraNode != null &&
            code == cameraNode.suspendKeyCode) {
            if (settings.holdToShowCursor) {
                // Segure para mostrar o cursor: soltou, a câmera volta.
                setCameraSuspended(down)
            } else if (down && code !in heldKeys) {
                setCameraSuspended(!cameraSuspended)
            }
            if (down) heldKeys.add(code) else heldKeys.remove(code)
            return true
        }
        // Com a visão suspensa, clique do mouse toca onde a setinha está.
        if (cameraSuspended && code == Keys.MOUSE_LEFT && !suspended) {
            if (cursorX < 0f) { cursorX = screenW / 2f; cursorY = screenH / 2f }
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
        if (down) {
            heldKeys.add(code)
            if (!wasHeld) { keyOrder.remove(code); keyOrder.add(code) }
        } else {
            heldKeys.remove(code); keyOrder.remove(code)
        }
        if (down && wasHeld) return true // ignora auto-repeat do teclado

        var consumed = false
        if (down) {
            val matched = p.nodes.firstOrNull { it.keyCode == code }
            lastKeyDiag = if (matched != null)
                "${Keys.name(code)} → ${matched.label}"
            else "${Keys.name(code)} → sem botão neste perfil"
        }
        for (node in p.nodes) {
            when (node.type) {
                NodeType.TOUCH, NodeType.FIRE -> if (node.keyCode == code) {
                    consumed = true
                    handleTouchNode(node, down)
                }
                NodeType.SWIPE -> if (node.keyCode == code) {
                    consumed = true
                    if (down) runSwipe(node)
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

    private val repeatJobs = ConcurrentHashMap<String, Boolean>()
    private val longPressAt = ConcurrentHashMap<String, Long>()

    private fun handleTouchNode(node: KeyNode, down: Boolean) {
        val key = "node:${node.id}"
        when (node.touchMode) {
            1 -> if (down) { // toque ao apertar
                pointerDown(key, node.x * screenW, node.y * screenH)
                macroExec?.schedule({ pointerUp(key) }, 70, TimeUnit.MILLISECONDS)
            }
            2 -> { // toque ao segurar longo
                if (down) {
                    longPressAt[node.id] = System.currentTimeMillis()
                    macroExec?.schedule({
                        if (longPressAt[node.id] != null && node.keyCode in heldKeys) {
                            pointerDown(key, node.x * screenW, node.y * screenH)
                            macroExec?.schedule({ pointerUp(key) }, 70, TimeUnit.MILLISECONDS)
                        }
                    }, 450, TimeUnit.MILLISECONDS)
                } else longPressAt.remove(node.id)
            }
            else -> { // segurar (normal) + Multiply
                if (down) {
                    pointerDown(key, node.x * screenW, node.y * screenH)
                    if (node.repeatMs > 0) {
                        repeatJobs[node.id] = true
                        Thread {
                            while (repeatJobs[node.id] == true && running) {
                                Thread.sleep(node.repeatMs.coerceAtLeast(60))
                                if (repeatJobs[node.id] != true) break
                                pointerUp(key)
                                Thread.sleep(45)
                                if (repeatJobs[node.id] == true) {
                                    pointerDown(key, node.x * screenW, node.y * screenH)
                                }
                            }
                        }.apply { isDaemon = true }.start()
                    }
                } else {
                    repeatJobs[node.id] = false
                    pointerUp(key)
                }
            }
        }
    }

    private fun runSwipe(node: KeyNode) {
        val key = "swipe:${node.id}"
        val cx = node.x * screenW; val cy = node.y * screenH
        val len = node.radiusDp * density * 2.2f
        pointerDown(key, cx, cy)
        val steps = 8
        for (i in 1..steps) {
            macroExec?.schedule({
                pointers[key]?.let { it.y = cy - len * i / steps }
            }, i * 18L, TimeUnit.MILLISECONDS)
        }
        macroExec?.schedule({ pointerUp(key) }, steps * 18L + 40, TimeUnit.MILLISECONDS)
    }

    fun setCameraSuspended(value: Boolean) {
        if (cameraSuspended == value) return
        cameraSuspended = value
        // Levanta tiro/ADS/cursor: nada fica preso ao trocar de modo.
        profile?.nodes?.filter { it.keyCode < 0 }?.forEach { pointerUp("node:${it.id}") }
        pointerUp("cursor")
        heldKeys.removeAll { it < 0 }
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
        if (KeyEvent.KEYCODE_CTRL_LEFT in heldKeys || KeyEvent.KEYCODE_CTRL_RIGHT in heldKeys) {
            // Pinch-to-zoom com Ctrl + rodinha.
            val cx = screenW / 2f; val cy = screenH / 2f
            val start = 90f * density
            val end = if (steps > 0) start * 1.9f else start * 0.45f
            pointerDown("pinch1", cx - start, cy)
            pointerDown("pinch2", cx + start, cy)
            val stepsAnim = 8
            for (i in 1..stepsAnim) {
                macroExec?.schedule({
                    val off = start + (end - start) * i / stepsAnim
                    pointers["pinch1"]?.x = cx - off
                    pointers["pinch2"]?.x = cx + off
                }, i * 20L, TimeUnit.MILLISECONDS)
            }
            macroExec?.schedule({
                pointerUp("pinch1"); pointerUp("pinch2")
            }, stepsAnim * 20L + 50, TimeUnit.MILLISECONDS)
            return
        }
        val code = if (steps > 0) Keys.SCROLL_UP else Keys.SCROLL_DOWN
        val repeats = (abs(steps) * settings.scrollSpeed).roundToInt().coerceIn(1, 10)
        val nodes = profile?.nodes?.filter {
            (it.type == NodeType.TOUCH || it.type == NodeType.FIRE) && it.keyCode == code
        } ?: return
        repeat(repeats) { i ->
            macroExec?.schedule({
                nodes.forEach { pointerDown("node:${it.id}", it.x * screenW, it.y * screenH) }
            }, i * 90L, TimeUnit.MILLISECONDS)
            macroExec?.schedule({
                nodes.forEach { pointerUp("node:${it.id}") }
            }, i * 90L + 45, TimeUnit.MILLISECONDS)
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
                    Thread {
                        while (loopMacros[node.id] == true && running && !suspended) {
                            runMacroActions(macro.actions)
                            val total = macro.actions.sumOf { it.delayMs + it.durationMs }.coerceAtLeast(60)
                            Thread.sleep(total)
                        }
                    }.apply { isDaemon = true; name = "muse-macro-loop" }.start()
                } else loopMacros[node.id] = false
            }
        }
    }

    private fun runMacroActions(actions: List<MacroAction>) {
        val exec = macroExec ?: return
        var at = 0L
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
        return -1
    }

    private fun pointerDown(key: String, x: Float, y: Float) = lock.withLock {
        val existing = pointers[key]
        if (existing != null) {
            if (existing.phase == PointerPhase.UP) {
                // Apertou de novo antes do tick: ressuscita o dedo.
                existing.phase = PointerPhase.DOWN
                existing.sentDown = false
                existing.x = x; existing.y = y
                existing.prevX = x; existing.prevY = y
            }
            return@withLock
        }
        val id = allocId()
        if (id >= 0) pointers[key] = Pointer(id, x, y)
    }

    private fun pointerUp(key: String) = lock.withLock {
        pointers[key]?.let { it.phase = PointerPhase.UP }
    }

    private fun releaseAllPointers() {
        lock.withLock {
            if (pointers.isEmpty()) { injector?.releaseAll(); return }
            pointers.values.forEach { it.phase = PointerPhase.UP }
            // Frame final imediato (sem delay) para nenhum toque ficar preso.
            runCatching { dispatchFrameLocked(16, immediate = true) }
            pointers.clear(); usedIds.clear()
            injector?.releaseAll()
        }
    }

    // ---------------------------------------------------------------- tick

    private fun tick(tickMs: Long) {
        if (!running || suspended) return
        updateJoystick()
        updateCamera()
        pointers["cursor"]?.let { it.x = cursorX; it.y = cursorY }
        dispatchFrame(tickMs)
    }

    private fun updateJoystick() {
        val node = profile?.nodes?.firstOrNull { it.type == NodeType.JOYSTICK } ?: return
        var tx = 0f; var ty = 0f
        // Última tecla apertada vence no eixo (strafe igual PC/Panda).
        val order = keyOrder.toList()
        fun lastOf(vararg codes: Int): Int =
            codes.maxOfOrNull { order.lastIndexOf(it) } ?: -1
        val upAt = lastOf(KeyEvent.KEYCODE_W, KeyEvent.KEYCODE_DPAD_UP)
        val downAt = lastOf(KeyEvent.KEYCODE_S, KeyEvent.KEYCODE_DPAD_DOWN)
        val leftAt = lastOf(KeyEvent.KEYCODE_A, KeyEvent.KEYCODE_DPAD_LEFT)
        val rightAt = lastOf(KeyEvent.KEYCODE_D, KeyEvent.KEYCODE_DPAD_RIGHT)
        if (upAt >= 0 || downAt >= 0) ty = if (upAt > downAt) -1f else 1f
        if (leftAt >= 0 || rightAt >= 0) tx = if (leftAt > rightAt) -1f else 1f
        val len = hypot(tx, ty)
        if (len > 1f) { tx /= len; ty /= len }
        // Suavização por tempo: mesma resposta em qualquer polling.
        val alpha = (0.65f * 120f / settings.pollingHz.coerceIn(30, 240)).coerceIn(0.1f, 1f)
        joyVecX += (tx - joyVecX) * alpha
        joyVecY += (ty - joyVecY) * alpha
        joyVecXPublic = joyVecX; joyVecYPublic = joyVecY
        val active = tx != 0f || ty != 0f
        if (!active) { joyVecX = 0f; joyVecY = 0f }
        val cx = node.x * screenW; val cy = node.y * screenH
        val radius = node.radiusDp * density
        if (active) {
            val existed = pointers.containsKey("joy")
            pointerDown("joy", cx, cy)
            if (existed) {
                pointers["joy"]?.let {
                    it.x = cx + joyVecX * radius
                    it.y = cy + joyVecY * radius
                }
            }
        } else {
            joyVecX = 0f; joyVecY = 0f
            pointerUp("joy")
        }
    }

    private fun updateCamera() {
        if (cameraSuspended) return
        val node = profile?.nodes?.firstOrNull { it.type == NodeType.CAMERA } ?: run {
            accumDx.set(0); accumDy.set(0); return
        }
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
        val firingNow = profile?.nodes?.any {
            it.type == NodeType.FIRE && it.keyCode in heldKeys
        } == true
        if (dx == 0 && dy == 0) {
            if (!pointers.containsKey("cam")) return
            if (!firingNow || settings.recoilControl <= 0f) {
                // Levanta o dedo da câmera após ~150ms parado.
                if (++camIdleTicks > 18) {
                    pointerUp("cam")
                    camX = cx; camY = cy
                    camIdleTicks = 0
                }
                return
            }
        } else camIdleTicks = 0

        val ads = Keys.MOUSE_RIGHT in heldKeys
        // Sensibilidade X/Y mora dentro da Visão de jogo (perfil).
        val baseX = profile?.sensX ?: settings.mouseSensitivity
        val baseY = profile?.sensY ?: settings.mouseSensitivity
        val adsFactor = if (ads) settings.adsSensitivity / settings.mouseSensitivity.coerceAtLeast(0.1f) else 1f
        var moveX = dx * baseX * adsFactor * if (settings.invertX) -1f else 1f
        var moveY = dy * baseY * adsFactor * if (settings.invertY) -1f else 1f
        if (settings.preciseAim) {
            // Mira mais precisa: movimento pequeno anda menos, grande normal.
            val mag = hypot(moveX, moveY)
            val factor = (mag / 40f).coerceIn(0.35f, 1f)
            moveX *= factor; moveY *= factor
        }
        // Compensação de recuo escalada pelo tempo (igual em qualquer polling).
        if (firingNow && settings.recoilControl > 0f) {
            // Recuo multi-estágio: cresce durante a rajada.
            if (fireStartedAt == 0L) fireStartedAt = System.currentTimeMillis()
            val heldMs = System.currentTimeMillis() - fireStartedAt
            val stage = when {
                heldMs < 400 -> 0.6f
                heldMs < 1000 -> 1f
                else -> 1.45f
            }
            moveY += settings.recoilControl * stage *
                (1000f / settings.pollingHz.coerceIn(30, 240)) / 16.7f
        } else fireStartedAt = 0L

        camX += moveX; camY += moveY
        val camExisted = pointers.containsKey("cam") &&
            pointers["cam"]?.phase != PointerPhase.UP
        if (!camExisted) {
            // Pousa no centro; o movimento entra no próximo tick.
            camX = cx; camY = cy
            pointerDown("cam", cx, cy)
            return
        }
        pointerDown("cam", camX, camY)
        pointers["cam"]?.let { it.x = camX; it.y = camY }

        val offset = hypot(camX - cx, camY - cy)
        val nearEdge = camX < 48f || camY < 48f || camX > screenW - 48f || camY > screenH - 48f
        val fastMove = settings.releaseWhileMoving && hypot(moveX, moveY) > radius * 0.9f
        val limit = if (settings.limitMouseArea) radius * 1.1f else radius * 1.9f
        if (offset > limit || nearEdge || fastMove) {
            pointerUp("cam")
            camRecenterPending = true
        }
    }

    private fun dispatchFrame(tickMs: Long) = lock.withLock {
        dispatchFrameLocked(tickMs, immediate = false)
    }

    private fun dispatchFrameLocked(tickMs: Long, immediate: Boolean) {
        if (pointers.isEmpty()) return
        val frames = mutableListOf<PointerFrame>()
        val finished = mutableListOf<String>()
        var changed = false
        for ((key, p) in pointers) {
            val x = p.x.coerceIn(0f, screenW.toFloat())
            val y = p.y.coerceIn(0f, screenH.toFloat())
            val phase = when {
                p.phase == PointerPhase.UP -> PointerPhase.UP
                p.phase == PointerPhase.DOWN -> PointerPhase.DOWN
                else -> PointerPhase.MOVE
            }
            if (phase != PointerPhase.MOVE || x != p.prevX || y != p.prevY) changed = true
            if (phase == PointerPhase.UP && !p.sentDown) {
                // Toque rápido demais: manda DOWN+UP, senão o pulo/tiro some.
                frames += PointerFrame(p.id, x, y, x, y, PointerPhase.DOWN)
            }
            frames += PointerFrame(p.id, p.prevX, p.prevY, x, y, phase)
            if (phase == PointerPhase.DOWN) p.sentDown = true
            p.prevX = x; p.prevY = y
            if (phase == PointerPhase.UP) finished += key else p.phase = PointerPhase.MOVE
        }
        try {
            if (injector == null) {
                injector = MapperAccessibilityService.instance?.let { AccessibilityInjector(it) }
            }
            if (changed || injector?.needsHeartbeat == true) {
                val delay = settings.commandDelayMs
                if (!immediate && delay > 0 && delayExec != null) {
                    val snapshot = frames.toList()
                    delayExec?.schedule({ injector?.frame(snapshot, tickMs) }, delay, TimeUnit.MILLISECONDS)
                } else {
                    lastFrameAt = System.currentTimeMillis()
                    injector?.frame(frames, tickMs)
                }
            }
        } finally {
            for (key in finished) pointers.remove(key)?.let { usedIds.remove(it.id) }
        }
    }

    private val JOYSTICK_KEYS = setOf(
        KeyEvent.KEYCODE_W, KeyEvent.KEYCODE_A, KeyEvent.KEYCODE_S, KeyEvent.KEYCODE_D,
        KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
        KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT
    )
}
