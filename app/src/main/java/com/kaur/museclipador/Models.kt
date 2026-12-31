package com.kaur.museclipador

import android.view.KeyEvent
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

enum class NodeType(val label: String) {
    TOUCH("Toque"),
    JOYSTICK("Analógico"),
    CAMERA("Visão de jogo"),
    MACRO("Macro"),
    FIRE("Botão de tiro"),
    SUSPEND("Suspender / Digitar"),
    SWIPE("Deslize (swipe)")
}

enum class MacroMode(val label: String) {
    DOWN("Key Down (ao pressionar)"),
    UP("Key Up (ao soltar)"),
    LOOP("Loop (enquanto segurar)"),
    DOWN_UP("Down/Up (pressionar e soltar)")
}

/** Ação de macro: toque em (x,y) relativos 0..1, após [delayMs], segurando [durationMs]. */
data class MacroAction(
    var x: Float = 0.5f,
    var y: Float = 0.5f,
    var delayMs: Long = 0,
    var durationMs: Long = 50
) {
    fun toJson() = JSONObject()
        .put("x", x.toDouble()).put("y", y.toDouble())
        .put("delayMs", delayMs).put("durationMs", durationMs)

    companion object {
        fun fromJson(o: JSONObject) = MacroAction(
            o.optDouble("x", 0.5).toFloat(), o.optDouble("y", 0.5).toFloat(),
            o.optLong("delayMs", 0), o.optLong("durationMs", 50)
        )
    }
}

data class Macro(
    var id: String = UUID.randomUUID().toString(),
    var name: String = "Macro",
    var mode: MacroMode = MacroMode.DOWN,
    var actions: MutableList<MacroAction> = mutableListOf(),
    var upActions: MutableList<MacroAction> = mutableListOf()
) {
    fun toJson() = JSONObject()
        .put("id", id).put("name", name).put("mode", mode.name)
        .put("actions", JSONArray().also { a -> actions.forEach { a.put(it.toJson()) } })
        .put("upActions", JSONArray().also { a -> upActions.forEach { a.put(it.toJson()) } })

    companion object {
        fun fromJson(o: JSONObject): Macro {
            fun list(key: String): MutableList<MacroAction> {
                val arr = o.optJSONArray(key) ?: JSONArray()
                return MutableList(arr.length()) { MacroAction.fromJson(arr.getJSONObject(it)) }
            }
            return Macro(
                o.optString("id", UUID.randomUUID().toString()),
                o.optString("name", "Macro"),
                runCatching { MacroMode.valueOf(o.optString("mode", "DOWN")) }.getOrDefault(MacroMode.DOWN),
                list("actions"), list("upActions")
            )
        }
    }
}

/**
 * Componente do keymap. [x]/[y] são relativos (0..1) ao tamanho da tela,
 * então o mesmo perfil funciona em qualquer resolução/orientação.
 * [keyCode] usa KeyEvent.KEYCODE_*; valores especiais negativos = mouse.
 */
data class KeyNode(
    var id: String = UUID.randomUUID().toString(),
    var type: NodeType = NodeType.TOUCH,
    var label: String = "Toque",
    var keyCode: Int = KeyEvent.KEYCODE_F,
    var x: Float = 0.5f,
    var y: Float = 0.5f,
    var radiusDp: Float = 34f,
    var macroId: String? = null,
    /** Só na Visão de jogo: tecla que suspende/libera a câmera (mouse livre). */
    var suspendKeyCode: Int = KeyEvent.KEYCODE_ALT_LEFT,
    /** 0 segurar, 1 toque ao apertar, 2 toque ao segurar longo. */
    var touchMode: Int = 0,
    /** Multiply: repetir o toque enquanto segura (ms, 0 = desligado). */
    var repeatMs: Long = 0
) {
    fun toJson() = JSONObject()
        .put("id", id).put("type", type.name).put("label", label)
        .put("keyCode", keyCode).put("x", x.toDouble()).put("y", y.toDouble())
        .put("radiusDp", radiusDp.toDouble()).put("macroId", macroId ?: JSONObject.NULL)
        .put("suspendKeyCode", suspendKeyCode)
        .put("touchMode", touchMode).put("repeatMs", repeatMs)

    companion object {
        fun fromJson(o: JSONObject) = KeyNode(
            o.optString("id", UUID.randomUUID().toString()),
            runCatching { NodeType.valueOf(o.optString("type", "TOUCH")) }.getOrDefault(NodeType.TOUCH),
            o.optString("label", "Toque"),
            o.optInt("keyCode", KeyEvent.KEYCODE_F),
            o.optDouble("x", 0.5).toFloat(), o.optDouble("y", 0.5).toFloat(),
            o.optDouble("radiusDp", 34.0).toFloat(),
            if (o.isNull("macroId")) null else o.optString("macroId").ifBlank { null },
            o.optInt("suspendKeyCode", KeyEvent.KEYCODE_ALT_LEFT),
            o.optInt("touchMode", 0),
            o.optLong("repeatMs", 0)
        )
    }
}

data class Profile(
    var id: String = UUID.randomUUID().toString(),
    var name: String = "Novo jogo",
    var packageName: String = "",
    var opacity: Float = 0.85f,
    /** Sensibilidade X/Y da Visão de jogo (dentro do perfil). */
    var sensX: Float = 1.6f,
    var sensY: Float = 1.6f,
    var nodes: MutableList<KeyNode> = mutableListOf(),
    var macros: MutableList<Macro> = mutableListOf()
) {
    fun macroById(id: String?) = macros.firstOrNull { it.id == id }

    fun toJson() = JSONObject()
        .put("id", id).put("name", name).put("packageName", packageName)
        .put("opacity", opacity.toDouble())
        .put("sensX", sensX.toDouble()).put("sensY", sensY.toDouble())
        .put("nodes", JSONArray().also { a -> nodes.forEach { a.put(it.toJson()) } })
        .put("macros", JSONArray().also { a -> macros.forEach { a.put(it.toJson()) } })

    companion object {
        fun fromJson(o: JSONObject): Profile {
            val nodesArr = o.optJSONArray("nodes") ?: JSONArray()
            val macrosArr = o.optJSONArray("macros") ?: JSONArray()
            return Profile(
                o.optString("id", UUID.randomUUID().toString()),
                o.optString("name", "Jogo"),
                o.optString("packageName", ""),
                o.optDouble("opacity", 0.85).toFloat(),
                o.optDouble("sensX", 1.6).toFloat(),
                o.optDouble("sensY", 1.6).toFloat(),
                MutableList(nodesArr.length()) { KeyNode.fromJson(nodesArr.getJSONObject(it)) },
                MutableList(macrosArr.length()) { Macro.fromJson(macrosArr.getJSONObject(it)) }
            )
        }

        /** Perfil padrão estilo Free Fire / PUBG: WASD + mouse câmera + tiro no botão esquerdo. */
        fun default(name: String, pkg: String): Profile {
            val macro = Macro(
                name = "Agachar + Atirar", mode = MacroMode.DOWN,
                actions = mutableListOf(
                    MacroAction(0.86f, 0.72f, 0, 60),
                    MacroAction(0.78f, 0.55f, 80, 400)
                ),
                upActions = mutableListOf(MacroAction(0.86f, 0.72f, 0, 60))
            )
            return Profile(
                name = name, packageName = pkg,
                macros = mutableListOf(macro),
                nodes = mutableListOf(
                    KeyNode(type = NodeType.JOYSTICK, label = "WASD", keyCode = KeyEvent.KEYCODE_W,
                        x = 0.16f, y = 0.72f, radiusDp = 82f),
                    KeyNode(type = NodeType.CAMERA, label = "Visão de jogo", keyCode = Keys.MOUSE_MOVE,
                        x = 0.62f, y = 0.45f, radiusDp = 90f),
                    KeyNode(type = NodeType.FIRE, label = "Atirar", keyCode = Keys.MOUSE_LEFT,
                        x = 0.80f, y = 0.58f, radiusDp = 44f),
                    KeyNode(type = NodeType.TOUCH, label = "Mira (ADS)", keyCode = Keys.MOUSE_RIGHT,
                        x = 0.68f, y = 0.62f, radiusDp = 36f),
                    KeyNode(type = NodeType.TOUCH, label = "Pular", keyCode = KeyEvent.KEYCODE_SPACE,
                        x = 0.90f, y = 0.82f),
                    KeyNode(type = NodeType.TOUCH, label = "Agachar", keyCode = KeyEvent.KEYCODE_C,
                        x = 0.86f, y = 0.72f),
                    KeyNode(type = NodeType.TOUCH, label = "Recarregar", keyCode = KeyEvent.KEYCODE_R,
                        x = 0.74f, y = 0.78f),
                    KeyNode(type = NodeType.TOUCH, label = "Interagir", keyCode = KeyEvent.KEYCODE_F,
                        x = 0.58f, y = 0.55f),
                    KeyNode(type = NodeType.TOUCH, label = "Correr", keyCode = KeyEvent.KEYCODE_SHIFT_LEFT,
                        x = 0.10f, y = 0.50f),
                    KeyNode(type = NodeType.MACRO, label = "Macro", keyCode = KeyEvent.KEYCODE_G,
                        x = 0.66f, y = 0.82f, macroId = macro.id),
                    KeyNode(type = NodeType.SUSPEND, label = "Digitar", keyCode = KeyEvent.KEYCODE_F9,
                        x = 0.50f, y = 0.08f, radiusDp = 28f)
                )
            )
        }
    }
}

/** Códigos especiais (negativos) para mouse, fora da faixa do KeyEvent. */
object Keys {
    const val MOUSE_LEFT = -1
    const val MOUSE_RIGHT = -2
    const val MOUSE_MIDDLE = -3
    const val MOUSE_MOVE = -4
    const val SCROLL_UP = -5
    const val SCROLL_DOWN = -6
    const val MOUSE_X1 = -7
    const val MOUSE_X2 = -8

    fun name(code: Int): String = when (code) {
        MOUSE_LEFT -> "Mouse esquerdo"
        MOUSE_RIGHT -> "Mouse direito"
        MOUSE_MIDDLE -> "Mouse meio"
        MOUSE_MOVE -> "Movimento do mouse"
        SCROLL_UP -> "Scroll ↑"
        SCROLL_DOWN -> "Scroll ↓"
        MOUSE_X1 -> "Mouse lateral 1"
        MOUSE_X2 -> "Mouse lateral 2"
        else -> KeyEvent.keyCodeToString(code).removePrefix("KEYCODE_")
    }

    /** Teclas oferecidas no editor para atribuir a um componente. */
    val assignable: List<Int> = listOf(
        MOUSE_LEFT, MOUSE_RIGHT, MOUSE_MIDDLE, MOUSE_X1, MOUSE_X2, SCROLL_UP, SCROLL_DOWN,
        KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.KEYCODE_CTRL_LEFT,
        KeyEvent.KEYCODE_ALT_LEFT, KeyEvent.KEYCODE_TAB, KeyEvent.KEYCODE_ENTER,
        KeyEvent.KEYCODE_ESCAPE, KeyEvent.KEYCODE_F1, KeyEvent.KEYCODE_F2, KeyEvent.KEYCODE_F3,
        KeyEvent.KEYCODE_F4, KeyEvent.KEYCODE_F5, KeyEvent.KEYCODE_F6, KeyEvent.KEYCODE_F7,
        KeyEvent.KEYCODE_F8, KeyEvent.KEYCODE_F9, KeyEvent.KEYCODE_F10, KeyEvent.KEYCODE_F11,
        KeyEvent.KEYCODE_F12
    ) + (KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z).toList() +
        (KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9).toList()
}

/** Configurações globais do mouse/comportamento. */
data class AppSettings(
    var mouseSensitivity: Float = 1.6f,
    var adsSensitivity: Float = 0.9f,
    var pollingHz: Int = 120,
    var recoilControl: Float = 0f,
    var scrollSpeed: Float = 1f,
    var invertX: Boolean = false,
    var invertY: Boolean = false,
    var commandDelayMs: Long = 0,
    var typingMode: Boolean = false,
    var showFloatingIcon: Boolean = true,
    var showNodesInGame: Boolean = true,
    var vibration: Boolean = false,
    /** Setinha própria do mapeador: cor (ARGB) e tamanho em dp. */
    var cursorColor: Int = 0xFFFF7A1A.toInt(),
    var cursorSizeDp: Float = 26f,
    /** Modelo da setinha: 0 seta, 1 seta pequena, 2 mira/cruz, 3 círculo. */
    var cursorStyle: Int = 0,
    /** Segurar a tecla mostra o cursor; soltar volta a câmera. */
    var holdToShowCursor: Boolean = false,
    /** Limitar a área do mouse (câmera não sai do círculo da Visão). */
    var limitMouseArea: Boolean = false,
    /** Solte enquanto o mouse se move (recentra a câmera ao mover rápido). */
    var releaseWhileMoving: Boolean = false,
    /** Mira mais precisa: suaviza movimentos pequenos do mouse. */
    var preciseAim: Boolean = false
)
