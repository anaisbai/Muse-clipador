package com.kaur.museclipador

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.Toast
import kotlin.math.hypot

/**
 * Editor visual de keymap: arraste os componentes sobre a tela (paisagem,
 * como no jogo), toque para selecionar e trocar tecla/tamanho, adicione
 * toque, analógico, câmera, macro, tiro e suspender.
 */
class EditorActivity : Activity() {
    private lateinit var profiles: MutableList<Profile>
    private lateinit var profile: Profile
    private lateinit var canvas: EditorCanvas
    private var selected: KeyNode? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        profiles = Store.loadProfiles(this)
        profile = profiles.firstOrNull { it.id == Store.activeProfileId(this) } ?: profiles.first()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Ui.BG)
        }
        // Barra de ações (rolável na horizontal)
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun barButton(label: String, action: () -> Unit) {
            bar.addView(Ui.button(this, label) { action() }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { rightMargin = Ui.dp(this@EditorActivity, 8) }
            })
        }
        barButton("💾 Salvar") { save(); toast("Keymap “${profile.name}” salvo") }
        barButton("➕ Tecla") {
            toast("Aperte a tecla no teclado (ex.: G, espaço, F)…")
            Engine.armKeyCapture { code ->
                runOnUiThread {
                    val node = KeyNode(type = NodeType.TOUCH, label = Keys.name(code),
                        keyCode = code, x = 0.5f, y = 0.5f)
                    profile.nodes.add(node)
                    selected = node
                    canvas.invalidate()
                    toast("Tecla ${Keys.name(code)} adicionada")
                }
            }
        }
        barButton("🕹 Analógico") { addNode(NodeType.JOYSTICK) }
        barButton("👁 Visão de jogo") { addNode(NodeType.CAMERA) }
        barButton("🔫 Tiro") { addNode(NodeType.FIRE) }
        barButton("⚡ Macro") { addNode(NodeType.MACRO) }
        barButton("⏸ Suspender") { addNode(NodeType.SUSPEND) }
        barButton("✏ Editar selecionado") { editSelected() }
        barButton("🗑 Excluir selecionado") { deleteSelected() }
        barButton("🎚 Transparência") { opacityDialog() }
        barButton("📤 Exportar") { exportKeymap() }
        barButton("📥 Importar") { importKeymap() }
        barButton("↩ Restaurar padrão") {
            val fresh = Profile.default(profile.name, profile.packageName)
            profile.nodes = fresh.nodes
            profile.macros = fresh.macros
            selected = null
            canvas.invalidate()
            toast("Keymap padrão restaurado (toque em Salvar)")
        }
        root.addView(HorizontalScrollView(this).apply { addView(bar) })

        canvas = EditorCanvas()
        root.addView(canvas, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
        ))
        setContentView(root)
        toast("Arraste os componentes. Toque num deles para selecionar.")
    }

    override fun onKeyDown(keyCode: Int, event: android.view.KeyEvent?): Boolean {
        Engine.keyCapture?.let { capture ->
            Engine.keyCapture = null
            capture(keyCode)
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun save() {
        val index = profiles.indexOfFirst { it.id == profile.id }
        if (index >= 0) profiles[index] = profile else profiles.add(profile)
        Store.saveProfiles(this, profiles)
        Store.setActiveProfileId(this, profile.id)
        Engine.reload(this)
        Engine.onStateChanged?.invoke()
    }

    private fun addNode(type: NodeType) {
        if (type == NodeType.CAMERA && profile.nodes.any { it.type == NodeType.CAMERA }) {
            toast("Já existe uma Visão de jogo neste perfil")
            return
        }
        if (type == NodeType.JOYSTICK && profile.nodes.any { it.type == NodeType.JOYSTICK }) {
            toast("Já existe um analógico neste perfil")
            return
        }
        val node = when (type) {
            NodeType.JOYSTICK -> KeyNode(type = type, label = "Analógico",
                keyCode = android.view.KeyEvent.KEYCODE_W, x = 0.16f, y = 0.72f, radiusDp = 82f)
            NodeType.CAMERA -> KeyNode(type = type, label = "Visão de jogo",
                keyCode = Keys.MOUSE_MOVE, x = 0.62f, y = 0.45f, radiusDp = 90f)
            NodeType.FIRE -> KeyNode(type = type, label = "Atirar",
                keyCode = Keys.MOUSE_LEFT, x = 0.80f, y = 0.58f, radiusDp = 44f)
            NodeType.SWIPE -> KeyNode(type = type, label = "Deslize",
                keyCode = android.view.KeyEvent.KEYCODE_Q, x = 0.5f, y = 0.55f, radiusDp = 60f)
            NodeType.SUSPEND -> KeyNode(type = type, label = "Digitar",
                keyCode = android.view.KeyEvent.KEYCODE_F9, x = 0.50f, y = 0.10f, radiusDp = 28f)
            NodeType.MACRO -> {
                val macro = Macro(
                    name = "Macro ${profile.macros.size + 1}",
                    actions = mutableListOf(MacroAction(0.5f, 0.5f, 0, 60))
                )
                profile.macros.add(macro)
                KeyNode(type = type, label = macro.name,
                    keyCode = android.view.KeyEvent.KEYCODE_G, x = 0.66f, y = 0.82f,
                    macroId = macro.id)
            }
            NodeType.TOUCH -> KeyNode(type = type, label = "Toque",
                keyCode = android.view.KeyEvent.KEYCODE_F, x = 0.5f, y = 0.5f)
        }
        profile.nodes.add(node)
        selected = node
        canvas.invalidate()
    }

    private fun editSelected() {
        val node = selected ?: run { toast("Toque num componente primeiro"); return }
        val options = mutableListOf("Trocar tecla (atual: ${Keys.name(node.keyCode)})",
            "Renomear", "Tamanho do botão")
        if (node.type == NodeType.MACRO) options.add("Configurar macro")
        AlertDialog.Builder(this)
            .setTitle("${node.type.label}: ${node.label}")
            .setItems(options.toTypedArray()) { _, which ->
                when (which) {
                    0 -> chooseKey(node)
                    1 -> renameNode(node)
                    2 -> sizeDialog(node)
                    3 -> configureMacro(node)
                }
            }
            .show()
    }

    private fun chooseKey(node: KeyNode) {
        val names = Keys.assignable.map { Keys.name(it) }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Tecla para “${node.label}”")
            .setItems(names) { _, which ->
                node.keyCode = Keys.assignable[which]
                canvas.invalidate()
            }
            .show()
    }

    private fun renameNode(node: KeyNode) {
        val input = EditText(this).apply { setText(node.label) }
        AlertDialog.Builder(this)
            .setTitle("Nome do componente")
            .setView(input)
            .setPositiveButton("OK") { _, _ ->
                node.label = input.text.toString().ifBlank { node.label }
                canvas.invalidate()
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun sizeDialog(node: KeyNode) {
        val sizes = floatArrayOf(24f, 34f, 44f, 56f, 72f, 90f, 120f)
        AlertDialog.Builder(this)
            .setTitle("Raio do botão")
            .setItems(sizes.map { "${it.toInt()} dp" }.toTypedArray()) { _, which ->
                node.radiusDp = sizes[which]
                canvas.invalidate()
            }
            .show()
    }

    private fun opacityDialog() {
        val values = floatArrayOf(0.2f, 0.4f, 0.6f, 0.85f, 1f)
        AlertDialog.Builder(this)
            .setTitle("Transparência dos botões no jogo")
            .setItems(values.map { "${(it * 100).toInt()}% visível" }.toTypedArray()) { _, which ->
                profile.opacity = values[which]
                canvas.invalidate()
            }
            .show()
    }

    private fun deleteSelected() {
        val node = selected ?: run { toast("Toque num componente primeiro"); return }
        profile.nodes.remove(node)
        if (node.type == NodeType.MACRO) profile.macros.removeAll { it.id == node.macroId }
        selected = null
        canvas.invalidate()
    }

    /** Configuração completa da macro: modo, ações, tempos. */
    private fun configureMacro(node: KeyNode) {
        val macro = profile.macroById(node.macroId) ?: run { toast("Macro não encontrada"); return }
        val options = arrayOf(
            "Modo: ${macro.mode.label}",
            "Ações ao pressionar (${macro.actions.size})",
            "Ações ao soltar / Down-Up (${macro.upActions.size})",
            "Adicionar ação (centro da tela)",
            "Remover última ação"
        )
        AlertDialog.Builder(this)
            .setTitle("Macro: ${macro.name}")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> AlertDialog.Builder(this)
                        .setTitle("Modo de disparo")
                        .setItems(MacroMode.entries.map { it.label }.toTypedArray()) { _, i ->
                            macro.mode = MacroMode.entries[i]
                            configureMacro(node)
                        }.show()
                    1 -> editMacroActions(macro.actions) { configureMacro(node) }
                    2 -> editMacroActions(macro.upActions) { configureMacro(node) }
                    3 -> {
                        macro.actions.add(MacroAction(0.5f, 0.5f, 100, 60))
                        toast("Ação adicionada — ajuste posição/tempos na lista de ações")
                        configureMacro(node)
                    }
                    4 -> {
                        if (macro.actions.isNotEmpty()) macro.actions.removeAt(macro.actions.lastIndex)
                        configureMacro(node)
                    }
                }
            }
            .show()
    }

    private fun editMacroActions(actions: MutableList<MacroAction>, back: () -> Unit) {
        if (actions.isEmpty()) {
            toast("Nenhuma ação. Use “Adicionar ação”.")
            back()
            return
        }
        val labels = actions.mapIndexed { i, a ->
            "#${i + 1} toque em (${(a.x * 100).toInt()}%, ${(a.y * 100).toInt()}%) " +
                "espera ${a.delayMs}ms, segura ${a.durationMs}ms"
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Ações da macro")
            .setItems(labels) { _, which -> editMacroAction(actions[which], back) }
            .setNegativeButton("Voltar") { _, _ -> back() }
            .show()
    }

    private fun editMacroAction(action: MacroAction, back: () -> Unit) {
        val fields = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(Ui.dp(this@EditorActivity, 20), 0, Ui.dp(this@EditorActivity, 20), 0)
        }
        fun field(hint: String, value: String): EditText =
            EditText(this).apply {
                this.hint = hint
                setText(value)
                inputType = android.text.InputType.TYPE_CLASS_NUMBER or
                    android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
                fields.addView(this)
            }
        val xInput = field("X na tela (0 a 100%)", (action.x * 100).toInt().toString())
        val yInput = field("Y na tela (0 a 100%)", (action.y * 100).toInt().toString())
        val delayInput = field("Espera antes (ms)", action.delayMs.toString())
        val durationInput = field("Duração do toque (ms)", action.durationMs.toString())
        AlertDialog.Builder(this)
            .setTitle("Editar ação da macro")
            .setView(fields)
            .setPositiveButton("Salvar ação") { _, _ ->
                action.x = (xInput.text.toString().toFloatOrNull() ?: 50f).coerceIn(0f, 100f) / 100f
                action.y = (yInput.text.toString().toFloatOrNull() ?: 50f).coerceIn(0f, 100f) / 100f
                action.delayMs = delayInput.text.toString().toLongOrNull()?.coerceIn(0, 10000) ?: 0
                action.durationMs = durationInput.text.toString().toLongOrNull()?.coerceIn(10, 10000) ?: 60
                back()
            }
            .setNegativeButton("Cancelar") { _, _ -> back() }
            .show()
    }

    // ------------------------------------------------------------ importar/exportar

    private fun exportKeymap() {
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/json"
            putExtra(Intent.EXTRA_TITLE, "keymap-${profile.name}.json")
        }
        startActivityForResult(intent, REQ_EXPORT)
    }

    private fun importKeymap() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        startActivityForResult(intent, REQ_IMPORT)
    }

    @Deprecated("SAF clássico, suficiente aqui")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri: Uri = data?.data ?: return
        if (resultCode != RESULT_OK) return
        runCatching {
            when (requestCode) {
                REQ_EXPORT -> contentResolver.openOutputStream(uri)?.use {
                    it.write(Store.exportProfile(profile).toByteArray())
                }
                REQ_IMPORT -> {
                    val json = contentResolver.openInputStream(uri)?.bufferedReader()?.readText()
                        ?: error("arquivo vazio")
                    val imported = Store.importProfile(json)
                    profiles.add(imported)
                    Store.saveProfiles(this, profiles)
                    Store.setActiveProfileId(this, imported.id)
                    profile = imported
                    selected = null
                    canvas.invalidate()
                    toast("Keymap “${imported.name}” importado")
                }
            }
        }.onFailure { toast("Erro: ${it.message}") }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    companion object {
        private const val REQ_EXPORT = 1001
        private const val REQ_IMPORT = 1002
    }

    /** Tela do editor: desenha e arrasta os componentes. */
    inner class EditorCanvas : View(this@EditorActivity) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textAlign = Paint.Align.CENTER
        }
        private var dragging: KeyNode? = null

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            canvas.drawColor(Color.parseColor("#11161D"))
            // Grade de referência
            paint.color = Color.parseColor("#1E2631")
            paint.strokeWidth = 1f
            for (i in 1..3) {
                canvas.drawLine(width * i / 4f, 0f, width * i / 4f, height.toFloat(), paint)
                canvas.drawLine(0f, height * i / 4f, width.toFloat(), height * i / 4f, paint)
            }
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
                    NodeType.TOUCH -> Ui.ACCENT
                    NodeType.SWIPE -> Color.parseColor("#64D2FF")
                }
                paint.style = Paint.Style.FILL
                paint.color = color
                paint.alpha = (profile.opacity * 70).toInt()
                canvas.drawCircle(cx, cy, r, paint)
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = if (node == selected) 6f else 3f
                paint.alpha = 255
                canvas.drawCircle(cx, cy, r, paint)
                textPaint.textSize = 13f * density
                canvas.drawText(node.label, cx, cy, textPaint)
                textPaint.textSize = 10f * density
                canvas.drawText(Keys.name(node.keyCode), cx, cy + 14f * density, textPaint)
            }
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    val density = resources.displayMetrics.density
                    // Componente mais próximo dentro do raio (de trás pra frente: o de cima ganha)
                    dragging = profile.nodes.asReversed().firstOrNull { node ->
                        hypot(event.x - node.x * width, event.y - node.y * height) <=
                            node.radiusDp * density + 24f
                    }
                    selected = dragging
                    invalidate()
                    return dragging != null
                }
                MotionEvent.ACTION_MOVE -> {
                    dragging?.let {
                        it.x = (event.x / width).coerceIn(0.02f, 0.98f)
                        it.y = (event.y / height).coerceIn(0.02f, 0.98f)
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
    }
}
