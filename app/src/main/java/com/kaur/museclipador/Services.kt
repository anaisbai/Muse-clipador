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
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) updateScreenSize()
    }

    override fun onInterrupt() = Unit

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (!Engine.running) return false
        updateScreenSize()
        val down = event.action == KeyEvent.ACTION_DOWN
        if (event.action != KeyEvent.ACTION_DOWN && event.action != KeyEvent.ACTION_UP) return false
        return Engine.onKey(event.keyCode, down)
    }

    override fun onDestroy() {
        if (instance == this) instance = null
        super.onDestroy()
    }

    private fun updateScreenSize() {
        val wm = getSystemService(WindowManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            Engine.screenW = bounds.width(); Engine.screenH = bounds.height()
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

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(WindowManager::class.java)
        startForeground(NOTIF_ID, buildNotification())
        Engine.start(this)
        Engine.onStateChanged = { refresh() }
        refresh()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Engine.reload(this)
        if (!Engine.running) Engine.start(this)
        refresh()
        return START_STICKY
    }

    override fun onDestroy() {
        Engine.stop()
        listOf(ball, nodesView, menu).forEach { v ->
            v?.let { runCatching { wm.removeView(it) } }
        }
        ball = null; nodesView = null; menu = null
        super.onDestroy()
    }

    private fun overlayType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE

    private fun refresh() {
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
        item("🎯 Editar keymap") {
            startActivity(Intent(ctx, EditorActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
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

        fun start(ctx: Context) {
            val intent = Intent(ctx, OverlayService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx.startForegroundService(intent)
            else ctx.startService(intent)
        }

        fun stop(ctx: Context) = ctx.stopService(Intent(ctx, OverlayService::class.java))
    }
}

/** Desenha os componentes do perfil por cima do jogo (somente visual). */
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
                NodeType.TOUCH -> Color.parseColor("#FF7A1A")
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
        if (Engine.suspended) {
            textPaint.alpha = 255
            textPaint.textSize = 16f * Engine.density
            canvas.drawText("⏸ SUSPENSO — digitação normal", width / 2f, 64f * Engine.density, textPaint)
        }
    }
}
