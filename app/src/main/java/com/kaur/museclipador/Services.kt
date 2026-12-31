package com.kaur.museclipador

import android.accessibilityservice.AccessibilityService
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.os.Build
import android.os.IBinder
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.Toast
import kotlin.math.hypot

/**
 * Serviço de acessibilidade: captura teclado físico (flagRequestFilterKeyEvents)
 * e injeta os toques. Sem ROOT. Quando o servidor ADB está ativo, ele assume
 * a injeção (menor latência) e este serviço continua como reserva.
 */
class MapperAccessibilityService : AccessibilityService() {
    companion object {
        @Volatile var instance: MapperAccessibilityService? = null
    }

    override fun onServiceConnected() {
        instance = this
        updateScreenSize()
        if (!ServerLink.connected) Engine.injector = AccessibilityInjector(this)
        Engine.onStateChanged?.invoke()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            updateScreenSize()
            // Perfil automático: abriu o jogo, troca pro perfil dele.
            val pkg = event.packageName?.toString() ?: return
            if (pkg == packageName) return
            val match = Store.loadProfiles(this).firstOrNull { it.packageName == pkg }
            if (match != null && Engine.profile?.id != match.id) {
                Store.setActiveProfileId(this, match.id)
                Engine.reload(this)
                Engine.onStateChanged?.invoke()
            }
        }
    }

    override fun onInterrupt() = Unit

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (!Engine.running && Engine.keyCapture == null) return false
        val down = event.action == KeyEvent.ACTION_DOWN
        if (event.action != KeyEvent.ACTION_DOWN && event.action != KeyEvent.ACTION_UP) return false
        // Botões do mouse via acessibilidade viram clique do mapeador.
        val code = when (event.keyCode) {
            KeyEvent.KEYCODE_BUTTON_1 -> Keys.MOUSE_LEFT
            KeyEvent.KEYCODE_BUTTON_2 -> Keys.MOUSE_RIGHT
            KeyEvent.KEYCODE_BUTTON_3 -> Keys.MOUSE_MIDDLE
            else -> event.keyCode
        }
        // Acessibilidade sempre entrega; o Engine deduplica com o servidor.
        return Engine.onKey(code, down)
    }

    override fun onDestroy() {
        if (instance == this) {
            instance = null
            if (!ServerLink.connected) Engine.injector = null
        }
        super.onDestroy()
    }

    private fun updateScreenSize() {
        val wm = getSystemService(WindowManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // maximumWindowMetrics = tela inteira; troca conforme a rotação,
            // senão o toque cai no lugar errado com o jogo em paisagem.
            val bounds = wm.maximumWindowMetrics.bounds
            @Suppress("DEPRECATION")
            val rotation = wm.defaultDisplay?.rotation ?: 0
            val landscape = rotation == android.view.Surface.ROTATION_90 ||
                rotation == android.view.Surface.ROTATION_270
            val w = maxOf(bounds.width(), bounds.height())
            val h = minOf(bounds.width(), bounds.height())
            if (landscape) { Engine.screenW = w; Engine.screenH = h }
            else { Engine.screenW = h; Engine.screenH = w }
        } else {
            @Suppress("DEPRECATION") val metrics = DisplayMetrics()
            @Suppress("DEPRECATION") wm.defaultDisplay.getRealMetrics(metrics)
            Engine.screenW = metrics.widthPixels; Engine.screenH = metrics.heightPixels
        }
        Engine.density = resources.displayMetrics.density
    }
}

/**
 * Bolinha flutuante + desenho dos componentes dentro do jogo.
 * Toque na bolinha abre o menu rápido: iniciar/parar, suspender/digitar,
 * editar keymap, configurações e fechar.
 */
class OverlayService : Service() {
    private lateinit var wm: WindowManager
    private var ball: View? = null
    private var nodesView: NodesOverlayView? = null
    private var menu: View? = null
    private var editView: EditOverlayView? = null
    private var cursorView: CursorOverlayView? = null
    private var editBar: View? = null
    private var editing = false
    private var sensitivityPanel: View? = null
    private var suspendedBeforeEdit = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(WindowManager::class.java)
        startForeground(NOTIF_ID, buildNotification())
        Engine.start(this)
        Engine.onStateChanged = { android.os.Handler(android.os.Looper.getMainLooper()).post { refresh() } }
        Engine.onCursorChanged = { cursorView?.postInvalidate() }
        refresh()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Engine.reload(this)
        if (!Engine.running) Engine.start(this)
        if (intent?.getStringExtra(EXTRA_MODE) == MODE_EDIT) showEditor() else refresh()
        return START_STICKY
    }

    override fun onDestroy() {
        Engine.stop()
        listOf(ball, nodesView, menu, editView, editBar, cursorView, sensitivityPanel).forEach { v ->
            v?.let { runCatching { wm.removeView(it) } }
        }
        ball = null; nodesView = null; menu = null; editView = null; editBar = null
        cursorView = null; sensitivityPanel = null
        Engine.onStateChanged = null
        Engine.onCursorChanged = null
        super.onDestroy()
    }

    /**
     * Editor flutuante POR CIMA do jogo: fundo transparente, então você vê o
     * HUD do Free Fire (ou outro jogo) atrás e arrasta cada botão do
     * mapeador exatamente pra cima do botão do jogo.
     */
    private fun showEditor() {
        if (editing) return
        suspendedBeforeEdit = Engine.suspended
        Engine.setSuspended(true) // não dispara toques enquanto edita
        menu?.let { runCatching { wm.removeView(it) } }; menu = null
        nodesView?.let { runCatching { wm.removeView(it) } }; nodesView = null
        ball?.let { runCatching { wm.removeView(it) } }; ball = null

        val profile = Store.activeProfile(this)
        val view = EditOverlayView(this, profile)
        editView = view
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            overlayType(),
            // Focável de propósito: o teclado físico vai direto pro editor,
            // então o "+" reconhece a tecla mesmo sem acessibilidade.
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        val added = runCatching { wm.addView(view, params) }.isSuccess
        if (!added) {
            Engine.setSuspended(suspendedBeforeEdit)
            toast("Permita a sobreposição para editar sobre o jogo")
            refresh()
            return
        }
        editing = true
        view.isFocusable = true
        view.isFocusableInTouchMode = true
        view.requestFocus()

        // Barra superior do editor
        val bar = android.widget.HorizontalScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#E6161C24"))
        }
        val row = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            setPadding(16, 12, 16, 12)
        }
        fun barButton(label: String, action: () -> Unit) {
            row.addView(Ui.button(this, label) { action() }.apply {
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { rightMargin = Ui.dp(this@OverlayService, 8) }
            })
        }
        barButton("💾 Salvar") { saveProfile(profile); Engine.reload(this); toast("Salvo e aplicado ✔") }
        barButton("▶ Salvar e ativar") {
            saveProfile(profile)
            closeEditor()
            Engine.reload(this)
            Engine.setSuspended(false)
            toast("Mapeamento ativado no jogo")
            refresh()
        }
        barButton("➕ Tecla") {
            toast("Aperte a tecla no teclado (ex.: G, espaço, F)…")
            Engine.armKeyCapture { code ->
                view.post {
                    profile.nodes.add(KeyNode(
                        type = NodeType.TOUCH, label = Keys.name(code),
                        keyCode = code, x = 0.5f, y = 0.5f
                    ))
                    view.invalidate()
                    toast("Tecla ${Keys.name(code)} adicionada — arraste pra cima do botão do jogo")
                }
            }
        }
        barButton("👁 Visão de jogo") {
            val existing = profile.nodes.firstOrNull { it.type == NodeType.CAMERA }
            if (existing != null) {
                view.selected = existing
                view.invalidate()
                toast("Visão de jogo selecionada — Alt suspende/libera a câmera")
            } else {
                profile.nodes.add(KeyNode(type = NodeType.CAMERA, label = "Visão de jogo",
                    keyCode = Keys.MOUSE_MOVE, x = 0.62f, y = 0.45f, radiusDp = 90f))
                view.invalidate()
            }
        }
        barButton("🎚 Sensibilidade XY") { showSensitivityPanel(profile, view) }
        barButton("🔫 Tiro") {
            profile.nodes.add(KeyNode(type = NodeType.FIRE, label = "Atirar",
                keyCode = Keys.MOUSE_LEFT, x = 0.8f, y = 0.58f, radiusDp = 44f))
            view.invalidate()
        }
        barButton("⌨ Trocar tecla") {
            val node = view.selected
            if (node == null) toast("Toque no botão que quer trocar (ex.: Correr/Shift)")
            else {
                toast("Aperte a nova tecla pra “${node.label}”…")
                Engine.armKeyCapture { code ->
                    view.post {
                        if (node.type == NodeType.CAMERA) node.suspendKeyCode = code
                        else node.keyCode = code
                        view.invalidate()
                        toast("“${node.label}” agora é ${Keys.name(code)}")
                    }
                }
            }
        }
        barButton("⏸ Suspender visão") {
            Engine.setCameraSuspended(!Engine.cameraSuspended)
            toast(if (Engine.cameraSuspended) "Visão suspensa — setinha livre" else "Visão ativa — câmera no mouse")
        }
        barButton("↕ Deslize") {
            toast("Aperte a tecla do deslize…")
            Engine.armKeyCapture { code ->
                view.post {
                    profile.nodes.add(KeyNode(type = NodeType.SWIPE, label = "Deslize",
                        keyCode = code, x = 0.5f, y = 0.55f, radiusDp = 60f))
                    view.invalidate()
                    toast("Deslize ${Keys.name(code)} criado — arraste pro lugar")
                }
            }
        }
        barButton("🔁 Modo tecla") {
            val node = view.selected
            if (node == null) toast("Toque num botão primeiro")
            else {
                node.touchMode = (node.touchMode + 1) % 3
                toast("“${node.label}”: " + when (node.touchMode) {
                    1 -> "toque ao apertar"
                    2 -> "toque ao segurar longo"
                    else -> "segurar"
                })
            }
        }
        barButton("✖️ Repetir") {
            val node = view.selected
            if (node == null) toast("Toque num botão primeiro")
            else {
                node.repeatMs = when (node.repeatMs) {
                    0L -> 180L; 180L -> 110L; 110L -> 70L; else -> 0L
                }
                toast(if (node.repeatMs == 0L) "Repetir desligado"
                    else "Repetir segurando: a cada ${node.repeatMs}ms")
            }
        }
        barButton("➖ Tamanho") {
            view.selected?.let {
                it.radiusDp = (it.radiusDp - 4f).coerceIn(18f, 120f)
                view.invalidate()
            } ?: toast("Toque num botão primeiro")
        }
        barButton("➕ Tamanho") {
            view.selected?.let {
                it.radiusDp = (it.radiusDp + 4f).coerceIn(18f, 120f)
                view.invalidate()
            } ?: toast("Toque num botão primeiro")
        }
        barButton("🗑 Excluir selecionado") {
            view.selected?.let { profile.nodes.remove(it); view.selected = null; view.invalidate() }
                ?: toast("Toque num botão primeiro")
        }
        barButton("✖ Fechar") {
            saveProfile(profile)
            Engine.reload(this)
            closeEditor()
            Engine.setSuspended(suspendedBeforeEdit)
            refresh()
        }
        bar.addView(row)
        editBar = bar
        val barParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START }
        runCatching { wm.addView(bar, barParams) }
        toast("Arraste cada botão pra cima do botão do jogo")
    }

    private fun showSensitivityPanel(profile: Profile, editView: EditOverlayView) {
        if (sensitivityPanel != null) return
        val panel = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(32, 24, 32, 24)
            background = Ui.roundedBg(Color.parseColor("#F0161C24"), 18f)
        }
        val settings = Engine.settings
        fun saveSettings() = Store.saveSettings(this, settings)
        val cameraNode = profile.nodes.firstOrNull { it.type == NodeType.CAMERA }
        panel.addView(Ui.section(this, "👁 Visão de jogo"))
        panel.addView(Ui.button(this,
            if (settings.holdToShowCursor)
                "SEGURE PARA MOSTRAR O CURSOR: ${cameraNode?.let { Keys.name(it.suspendKeyCode) } ?: "Alt"}"
            else
                "MOSTRAR/ESCONDER CURSOR (clique): ${cameraNode?.let { Keys.name(it.suspendKeyCode) } ?: "Alt"}") {
            toast("Aperte a tecla que vai mostrar o cursor…")
            Engine.armKeyCapture { code ->
                cameraNode?.suspendKeyCode = code
                panel.post { toast("Cursor agora é ${Keys.name(code)} — clicou mostra, clicou some") }
            }
        })
        panel.addView(Ui.slider(this, "X", 1f, 100f, profile.sensX * 20f,
            { "${it.toInt()} Level" }) { profile.sensX = it / 20f })
        panel.addView(Ui.slider(this, "Y", 1f, 100f, profile.sensY * 20f,
            { "${it.toInt()} Level" }) { profile.sensY = it / 20f })
        panel.addView(Ui.slider(this, "TAXA DE HZ", 30f, 300f, settings.pollingHz.toFloat(),
            { "${it.toInt()}HZ" }) {
            settings.pollingHz = it.toInt().coerceIn(30, 240); saveSettings()
        })
        panel.addView(Ui.toggle(this, "LIMITAR A ÁREA DO MOUSE", settings.limitMouseArea) {
            settings.limitMouseArea = it; saveSettings()
        })
        panel.addView(Ui.toggle(this, "SOLTE ENQUANTO O MOUSE SE MOVE", settings.releaseWhileMoving) {
            settings.releaseWhileMoving = it; saveSettings()
        })
        panel.addView(Ui.slider(this, "DELAY", 0f, 100f, settings.commandDelayMs.toFloat(),
            { "${it.toInt()}ms" }) {
            settings.commandDelayMs = it.toLong(); saveSettings()
        })
        panel.addView(Ui.toggle(this, "MIRA MAIS PRECISA", settings.preciseAim) {
            settings.preciseAim = it; saveSettings()
        })
        panel.addView(Ui.toggle(this, "Segurar mostra cursor (soltar volta câmera)",
            settings.holdToShowCursor) {
            settings.holdToShowCursor = it; saveSettings()
        })
        lateinit var params: WindowManager.LayoutParams
        panel.addView(Ui.button(this, "✔ Pronto", primary = true) {
            saveProfile(profile)
            Engine.reload(this)
            runCatching { wm.removeView(panel) }
            sensitivityPanel = null
            editView.invalidate()
        })
        params = WindowManager.LayoutParams(
            (340 * resources.displayMetrics.density).toInt(),
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.CENTER }
        if (runCatching { wm.addView(panel, params) }.isSuccess) sensitivityPanel = panel
    }

    private fun closeEditor() {
        editing = false
        Engine.keyCapture = null
        sensitivityPanel?.let { runCatching { wm.removeView(it) } }; sensitivityPanel = null
        editView?.let { runCatching { wm.removeView(it) } }; editView = null
        editBar?.let { runCatching { wm.removeView(it) } }; editBar = null
    }

    private fun saveProfile(profile: Profile) {
        val profiles = Store.loadProfiles(this)
        val index = profiles.indexOfFirst { it.id == profile.id }
        if (index >= 0) profiles[index] = profile else profiles.add(profile)
        Store.saveProfiles(this, profiles)
        Store.setActiveProfileId(this, profile.id)
    }

    private fun overlayType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE

    private fun refresh() {
        if (editing) return
        // Setinha própria do mapeador quando a visão está suspensa.
        if (Engine.running && Engine.cameraSuspended) {
            if (cursorView == null) {
                cursorView = CursorOverlayView(this).also { view ->
                    val params = WindowManager.LayoutParams(
                        WindowManager.LayoutParams.MATCH_PARENT,
                        WindowManager.LayoutParams.MATCH_PARENT,
                        overlayType(),
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                        PixelFormat.TRANSLUCENT
                    )
                    runCatching { wm.addView(view, params) }
                }
            }
            cursorView?.invalidate()
        } else {
            cursorView?.let { runCatching { wm.removeView(it) } }
            cursorView = null
        }
        val settings = Engine.settings
        // Componentes desenhados (não tocáveis: não roubam toque do jogo)
        if (settings.showNodesInGame && Engine.running) {
            if (nodesView == null) {
                nodesView = NodesOverlayView(this).also { view ->
                    val params = WindowManager.LayoutParams(
                        WindowManager.LayoutParams.MATCH_PARENT,
                        WindowManager.LayoutParams.MATCH_PARENT,
                        overlayType(),
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                        PixelFormat.TRANSLUCENT
                    )
                    runCatching { wm.addView(view, params) }
                }
            }
            nodesView?.invalidate()
        } else {
            nodesView?.let { runCatching { wm.removeView(it) } }
            nodesView = null
        }
        // Bolinha
        if (settings.showFloatingIcon) {
            if (ball == null) showBall()
            ball?.invalidate()
        } else {
            ball?.let { runCatching { wm.removeView(it) } }
            ball = null
        }
    }

    private fun showBall() {
        val size = (56 * resources.displayMetrics.density).toInt()
        val view = object : View(this) {
            private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            override fun onDraw(canvas: Canvas) {
                val r = width / 2f
                paint.color = when {
                    Engine.suspended -> Color.parseColor("#F5A623")
                    Engine.running -> Color.parseColor("#FF7A1A")
                    else -> Color.parseColor("#5A6472")
                }
                canvas.drawCircle(r, r, r - 4f, paint)
                paint.color = Color.WHITE
                paint.textAlign = Paint.Align.CENTER
                paint.textSize = r * 0.9f
                paint.isFakeBoldText = true
                canvas.drawText("M", r, r + paint.textSize * 0.36f, paint)
            }
        }
        val params = WindowManager.LayoutParams(
            size, size, overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 24; y = 240
        }
        var downX = 0f; var downY = 0f; var startX = 0; var startY = 0; var moved = false
        view.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX; downY = event.rawY
                    startX = params.x; startY = params.y; moved = false; true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX; val dy = event.rawY - downY
                    if (hypot(dx, dy) > 12f) moved = true
                    params.x = startX + dx.toInt(); params.y = startY + dy.toInt()
                    runCatching { wm.updateViewLayout(view, params) }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) toggleMenu(params.x, params.y + size)
                    true
                }
                else -> false
            }
        }
        ball = view
        runCatching { wm.addView(view, params) }
    }

    private fun toggleMenu(x: Int, y: Int) {
        menu?.let {
            runCatching { wm.removeView(it) }
            menu = null
            return
        }
        val ctx = this
        val layout = android.widget.LinearLayout(ctx).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(24, 24, 24, 24)
            background = Ui.roundedBg(Color.parseColor("#161C24"), 18f)
        }
        fun item(label: String, action: () -> Unit) {
            layout.addView(Ui.button(ctx, label) {
                toggleMenu(0, 0)
                action()
            })
        }
        item(if (Engine.suspended) "▶ Retomar mapeamento" else "⏸ Suspender / digitar") {
            Engine.setSuspended(!Engine.suspended)
            toast(if (Engine.suspended) "Mapeamento suspenso — pode digitar" else "Mapeamento ativo")
            refresh()
        }
        item("🎯 Editar HUD") { showEditor() }
        item("🎯 Recuo: ${recoilPresetName()} (tocar troca)") {
            val settings = Engine.settings
            settings.recoilControl = when {
                settings.recoilControl <= 0f -> 0.8f
                settings.recoilControl < 1.2f -> 1.6f
                settings.recoilControl < 2.2f -> 2.6f
                else -> 0f
            }
            Store.saveSettings(this, settings)
            toast("Recuo: ${recoilPresetName()}")
            refresh()
        }
        item(if (Engine.cameraSuspended) "👁 Retomar visão (câmera)" else "⏸ Suspender visão (setinha)") {
            Engine.setCameraSuspended(!Engine.cameraSuspended)
            toast(if (Engine.cameraSuspended) "Visão suspensa — setinha livre" else "Visão ativa")
            refresh()
        }
        item("⚙ Configurações do mouse") {
            startActivity(Intent(ctx, SettingsActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        item("🏠 Abrir Muse Clipador") {
            startActivity(Intent(ctx, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        item("✖ Parar e fechar bolinha") { stopSelf() }

        val params = WindowManager.LayoutParams(
            (260 * resources.displayMetrics.density).toInt(),
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            this.x = x; this.y = y
        }
        menu = layout
        runCatching { wm.addView(layout, params) }
    }

    private fun recoilPresetName(): String = when {
        Engine.settings.recoilControl <= 0f -> "Desligado"
        Engine.settings.recoilControl < 1.2f -> "Leve"
        Engine.settings.recoilControl < 2.2f -> "Médio"
        else -> "Forte"
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    private fun buildNotification(): Notification {
        val channelId = "muse_clipador"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(channelId, "Muse Clipador", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            Notification.Builder(this, channelId) else @Suppress("DEPRECATION") Notification.Builder(this)
        return builder
            .setContentTitle("Muse Clipador ativo")
            .setContentText("Mapeamento de teclado e mouse sem ROOT")
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val NOTIF_ID = 42
        const val EXTRA_MODE = "mode"
        const val MODE_EDIT = "edit"

        fun start(ctx: Context) {
            val intent = Intent(ctx, OverlayService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx.startForegroundService(intent)
            else ctx.startService(intent)
        }

        /** Abre o editor flutuante por cima do jogo (HUD do jogo visível atrás). */
        fun startEdit(ctx: Context) {
            val intent = Intent(ctx, OverlayService::class.java)
                .putExtra(EXTRA_MODE, MODE_EDIT)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx.startForegroundService(intent)
            else ctx.startService(intent)
        }

        fun stop(ctx: Context) = ctx.stopService(Intent(ctx, OverlayService::class.java))
    }
}

/** Desenha os componentes do perfil por cima do jogo (somente visual). */
/** Analógico redondo estilo Panda/GG: círculo grande com W A S D. */
object JoystickDraw {
    fun draw(canvas: Canvas, cx: Float, cy: Float, r: Float, density: Float, alpha: Int) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE; textAlign = Paint.Align.CENTER; this.alpha = alpha
        }
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 3f
        paint.color = Color.WHITE
        paint.alpha = alpha
        canvas.drawCircle(cx, cy, r, paint)
        val small = r * 0.34f
        val off = r * 0.58f
        val keys = listOf(
            "W" to (cx to cy - off), "S" to (cx to cy + off),
            "A" to (cx - off to cy), "D" to (cx + off to cy)
        )
        text.textSize = 13f * density
        for ((label, pos) in keys) {
            paint.alpha = alpha
            canvas.drawCircle(pos.first, pos.second, small, paint)
            canvas.drawText(label, pos.first, pos.second + text.textSize * 0.35f, text)
        }
        paint.style = Paint.Style.FILL
        paint.alpha = alpha / 2
        canvas.drawCircle(cx, cy, r * 0.12f, paint)
    }
}

class NodesOverlayView(ctx: Context) : View(ctx) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val profile = Engine.profile ?: return
        if (width > 0 && height > 0) {
            Engine.screenW = width; Engine.screenH = height
        }
        val alpha = (profile.opacity.coerceIn(0.1f, 1f) * 255).toInt()
        for (node in profile.nodes) {
            val cx = node.x * width
            val cy = node.y * height
            val r = node.radiusDp * Engine.density
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 3f
            paint.color = when (node.type) {
                NodeType.FIRE -> Color.parseColor("#FF3B30")
                NodeType.CAMERA -> Color.parseColor("#34C759")
                NodeType.JOYSTICK -> Color.parseColor("#0A84FF")
                NodeType.MACRO -> Color.parseColor("#BF5AF2")
                NodeType.SUSPEND -> Color.parseColor("#F5A623")
                NodeType.SWIPE -> Color.parseColor("#64D2FF")
                NodeType.SWIPE -> Color.parseColor("#64D2FF")
                NodeType.TOUCH -> Color.parseColor("#FF7A1A")
            }
            if (node.type == NodeType.JOYSTICK) {
                JoystickDraw.draw(canvas, cx, cy, r, Engine.density, alpha)
                continue
            }
            paint.alpha = alpha
            canvas.drawCircle(cx, cy, r, paint)
            paint.style = Paint.Style.FILL
            paint.alpha = (alpha * 0.18f).toInt()
            canvas.drawCircle(cx, cy, r, paint)
            textPaint.alpha = alpha
            textPaint.textSize = 13f * Engine.density
            canvas.drawText(node.label, cx, cy + textPaint.textSize * 0.35f, textPaint)
            textPaint.textSize = 10f * Engine.density
            canvas.drawText(Keys.name(node.keyCode), cx, cy + r + textPaint.textSize + 4f, textPaint)
        }
        textPaint.alpha = 200
        textPaint.textSize = 11f * Engine.density
        canvas.drawText(
            "${profile.name} · ${Engine.injector?.name ?: "sem injetor"} · recuo ${Engine.settings.recoilControl}",
            width / 2f, 20f * Engine.density, textPaint
        )
        if (Engine.suspended) {
            textPaint.alpha = 255
            textPaint.textSize = 16f * Engine.density
            canvas.drawText("⏸ SUSPENSO — digitação normal", width / 2f, 64f * Engine.density, textPaint)
        }
    }
}

/**
 * Tela do editor sobre o jogo: quase transparente (dá pra ver o HUD do jogo
 * atrás), componentes arrastáveis com o dedo/mouse.
 */
class EditOverlayView(ctx: Context, private val profile: Profile) : View(ctx) {
    var selected: KeyNode? = null
    private var dragging: KeyNode? = null
    private var grabDx = 0f
    private var grabDy = 0f
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        // Véu bem leve: marca que está editando sem esconder o jogo.
        canvas.drawColor(Color.parseColor("#14000000"))
        val density = resources.displayMetrics.density
        for (node in profile.nodes) {
            val cx = node.x * width
            val cy = node.y * height
            val r = node.radiusDp * density
            val color = when (node.type) {
                NodeType.FIRE -> Color.parseColor("#FF3B30")
                NodeType.CAMERA -> Color.parseColor("#34C759")
                NodeType.JOYSTICK -> Color.parseColor("#0A84FF")
                NodeType.MACRO -> Color.parseColor("#BF5AF2")
                NodeType.SUSPEND -> Color.parseColor("#F5A623")
                NodeType.SWIPE -> Color.parseColor("#64D2FF")
                NodeType.SWIPE -> Color.parseColor("#64D2FF")
                NodeType.TOUCH -> Color.parseColor("#FF7A1A")
            }
            if (node.type == NodeType.JOYSTICK) {
                JoystickDraw.draw(canvas, cx, cy, r, density, 255)
                if (node == selected) {
                    paint.style = Paint.Style.STROKE
                    paint.color = Color.parseColor("#FF7A1A")
                    paint.strokeWidth = 6f
                    paint.alpha = 255
                    canvas.drawCircle(cx, cy, r + 6f, paint)
                }
                textPaint.textSize = 13f * density
                canvas.drawText(node.label, cx, cy - r - 8f, textPaint)
                continue
            }
            paint.style = Paint.Style.FILL
            paint.color = color
            paint.alpha = 70
            canvas.drawCircle(cx, cy, r, paint)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = if (node == selected) 7f else 4f
            paint.alpha = 255
            canvas.drawCircle(cx, cy, r, paint)
            // Cruz no centro: é o ponto exato do toque.
            canvas.drawLine(cx - 14f, cy, cx + 14f, cy, paint)
            canvas.drawLine(cx, cy - 14f, cx, cy + 14f, paint)
            textPaint.textSize = 13f * density
            canvas.drawText(node.label, cx, cy - r - 8f, textPaint)
            textPaint.textSize = 10f * density
            canvas.drawText(Keys.name(node.keyCode), cx, cy + r + 16f * density, textPaint)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                val density = resources.displayMetrics.density
                dragging = profile.nodes.asReversed().firstOrNull { node ->
                    hypot(event.x - node.x * width, event.y - node.y * height) <=
                        node.radiusDp * density + 14f * density
                }
                selected = dragging
                dragging?.let {
                    grabDx = event.x - it.x * width
                    grabDy = event.y - it.y * height
                }
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                dragging?.let {
                    it.x = ((event.x - grabDx) / width).coerceIn(0.02f, 0.98f)
                    it.y = ((event.y - grabDy) / height).coerceIn(0.02f, 0.98f)
                    invalidate()
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                dragging = null
                performClick()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean = super.performClick()

    /** Teclado físico direto no editor (janela focável). */
    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        Engine.lastKeyAt = System.currentTimeMillis()
        Engine.keyCapture?.let { capture ->
            Engine.keyCapture = null
            capture(keyCode)
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    /** Mouse direto no editor: clique também pode virar tecla do botão. */
    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        Engine.lastMouseAt = System.currentTimeMillis()
        if (event.actionMasked == MotionEvent.ACTION_BUTTON_PRESS) {
            val code = when {
                event.buttonState and MotionEvent.BUTTON_PRIMARY != 0 -> Keys.MOUSE_LEFT
                event.buttonState and MotionEvent.BUTTON_SECONDARY != 0 -> Keys.MOUSE_RIGHT
                event.buttonState and MotionEvent.BUTTON_TERTIARY != 0 -> Keys.MOUSE_MIDDLE
                else -> null
            }
            if (code != null) {
                Engine.keyCapture?.let { capture ->
                    Engine.keyCapture = null
                    capture(code)
                    return true
                }
            }
        }
        return super.onGenericMotionEvent(event)
    }
}

/** Setinha própria do mapeador (cursor desenhado por nós, não o do Android). */
class CursorOverlayView(ctx: Context) : View(ctx) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!Engine.cameraSuspended) return
        val x = if (Engine.cursorX < 0f) width / 2f else Engine.cursorX
        val y = if (Engine.cursorY < 0f) height / 2f else Engine.cursorY
        var s = Engine.settings.cursorSizeDp * resources.displayMetrics.density
        when (Engine.settings.cursorStyle) {
            1 -> s *= 0.55f // seta pequena
            2 -> { // mira/cruz
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 4f
                paint.color = Engine.settings.cursorColor
                canvas.drawCircle(x, y, s * 0.55f, paint)
                canvas.drawLine(x - s, y, x - s * 0.3f, y, paint)
                canvas.drawLine(x + s * 0.3f, y, x + s, y, paint)
                canvas.drawLine(x, y - s, x, y - s * 0.3f, paint)
                canvas.drawLine(x, y + s * 0.3f, x, y + s, paint)
                paint.style = Paint.Style.FILL
                canvas.drawCircle(x, y, 4f, paint)
                return
            }
            3 -> { // círculo
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 4f
                paint.color = Engine.settings.cursorColor
                canvas.drawCircle(x, y, s * 0.5f, paint)
                paint.style = Paint.Style.FILL
                canvas.drawCircle(x, y, 5f, paint)
                return
            }
        }
        val path = android.graphics.Path().apply {
            moveTo(x, y)
            lineTo(x, y + s)
            lineTo(x + s * 0.32f, y + s * 0.72f)
            lineTo(x + s * 0.52f, y + s * 1.05f)
            lineTo(x + s * 0.68f, y + s * 0.95f)
            lineTo(x + s * 0.48f, y + s * 0.62f)
            lineTo(x + s * 0.78f, y + s * 0.62f)
            close()
        }
        paint.style = Paint.Style.FILL
        paint.color = Engine.settings.cursorColor
        canvas.drawPath(path, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 3f
        paint.color = Color.WHITE
        canvas.drawPath(path, paint)
    }
}
