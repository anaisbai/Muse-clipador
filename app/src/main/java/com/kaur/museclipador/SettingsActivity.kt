package com.kaur.museclipador

import android.app.Activity
import android.os.Bundle
import android.widget.Toast
import java.util.Locale

class SettingsActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val (scroll, column) = Ui.screen(this)
        setContentView(scroll)
        val s = Store.loadSettings(this)
        fun save() {
            Store.saveSettings(this, s)
            Engine.settings = s
        }
        fun fmt(v: Float) = String.format(Locale.US, "%.2f", v)

        column.addView(Ui.title(this, "⚙ Configurações"))
        column.addView(Ui.subtitle(this, "Mouse, câmera, recuo e comportamento. Salva automaticamente."))

        column.addView(Ui.section(this, "Mouse / câmera"))
        column.addView(Ui.slider(this, "Sensibilidade do mouse", 0.1f, 5f, s.mouseSensitivity, ::fmt) {
            s.mouseSensitivity = it; save()
        })
        val profileSens = Store.activeProfile(this)
        column.addView(Ui.slider(this, "Visão de jogo — sensibilidade X", 0.1f, 5f, profileSens.sensX, ::fmt) { value ->
            val profiles = Store.loadProfiles(this)
            profiles.firstOrNull { it.id == profileSens.id }?.sensX = value
            Store.saveProfiles(this, profiles)
            Engine.reload(this)
        })
        column.addView(Ui.slider(this, "Visão de jogo — sensibilidade Y", 0.1f, 5f, profileSens.sensY, ::fmt) { value ->
            val profiles = Store.loadProfiles(this)
            profiles.firstOrNull { it.id == profileSens.id }?.sensY = value
            Store.saveProfiles(this, profiles)
            Engine.reload(this)
        })
        column.addView(Ui.body(this,
            "Alt esquerdo suspende/libera a Visão de jogo: suspenso, o mouse vira " +
            "a setinha do mapeador e o clique toca onde ela estiver."))
        column.addView(Ui.slider(this, "Sensibilidade com mira (ADS)", 0.1f, 5f, s.adsSensitivity, ::fmt) {
            s.adsSensitivity = it; save()
        })
        column.addView(Ui.slider(this, "Polling rate (Hz)", 30f, 240f, s.pollingHz.toFloat(),
            { "${it.toInt()} Hz" }) {
            s.pollingHz = it.toInt(); save()
            Toast.makeText(this, "Polling aplicado ao reiniciar o mapeamento", Toast.LENGTH_SHORT).show()
        })
        column.addView(Ui.slider(this, "Compensação de recuo", 0f, 20f, s.recoilControl,
            { fmt(it) }) {
            s.recoilControl = it; save()
        })
        column.addView(Ui.body(this,
            "Recuo: enquanto o botão de tiro estiver pressionado, a câmera é puxada " +
            "pra baixo nesse valor a cada tick. Comece baixo (1–3) e suba aos poucos."))
        column.addView(Ui.slider(this, "Velocidade do scroll", 0.2f, 5f, s.scrollSpeed, ::fmt) {
            s.scrollSpeed = it; save()
        })
        column.addView(Ui.toggle(this, "Inverter eixo X do mouse", s.invertX) { s.invertX = it; save() })
        column.addView(Ui.toggle(this, "Inverter eixo Y do mouse", s.invertY) { s.invertY = it; save() })

        column.addView(Ui.section(this, "Comportamento"))
        column.addView(Ui.slider(this, "Atraso dos comandos (ms)", 0f, 200f,
            s.commandDelayMs.toFloat(), { "${it.toInt()} ms" }) {
            s.commandDelayMs = it.toLong(); save()
        })
        column.addView(Ui.toggle(this, "Digitação normal ao iniciar (Keyboard Typing)", s.typingMode) {
            s.typingMode = it; save()
            if (Engine.running) Engine.setSuspended(it)
        })
        column.addView(Ui.body(this,
            "Com a digitação normal, o mapeamento fica suspenso e o teclado digita " +
            "mensagens no jogo sem disparar os botões. Volte pela tecla de suspender (F9) " +
            "ou pelo menu da bolinha."))
        column.addView(Ui.toggle(this, "Mostrar ícone flutuante (bolinha)", s.showFloatingIcon) {
            s.showFloatingIcon = it; save(); Engine.onStateChanged?.invoke()
        })
        column.addView(Ui.toggle(this, "Mostrar componentes dentro do jogo", s.showNodesInGame) {
            s.showNodesInGame = it; save(); Engine.onStateChanged?.invoke()
        })
        column.addView(Ui.toggle(this, "Vibrar ao pressionar (se o aparelho suportar)", s.vibration) {
            s.vibration = it; save()
        })

        column.addView(Ui.section(this, "MUDAR O CURSOR"))
        val cursorStyles = listOf(
            "➤ Seta grande", "➤ Seta pequena", "⊕ Mira (cruz)", "◎ Círculo"
        )
        cursorStyles.forEachIndexed { index, name ->
            val selected = s.cursorStyle == index
            column.addView(Ui.button(this, "${if (selected) "●" else "○"} $name") {
                s.cursorStyle = index; save(); Engine.onCursorChanged?.invoke(); recreate()
            })
        }
        val cursorColors = listOf(
            "Laranja" to 0xFFFF7A1A.toInt(), "Verde" to 0xFF34C759.toInt(),
            "Azul" to 0xFF0A84FF.toInt(), "Rosa" to 0xFFFF2D95.toInt(),
            "Amarelo" to 0xFFFFD60A.toInt(), "Branco" to 0xFFFFFFFF.toInt(),
            "Vermelho" to 0xFFFF3B30.toInt(), "Roxo" to 0xFFBF5AF2.toInt()
        )
        for ((name, color) in cursorColors) {
            val selected = s.cursorColor == color
            column.addView(Ui.button(this, "${if (selected) "●" else "○"} Cor da setinha: $name") {
                s.cursorColor = color; save(); Engine.onCursorChanged?.invoke(); recreate()
            })
        }
        column.addView(Ui.slider(this, "Tamanho da setinha", 14f, 56f, s.cursorSizeDp,
            { "${it.toInt()} dp" }) {
            s.cursorSizeDp = it; save(); Engine.onCursorChanged?.invoke()
        })
        column.addView(Ui.body(this,
            "A setinha aparece quando você suspende a Visão de jogo (Alt ou F8, " +
            "ou pelo menu da bolinha M). O clique toca onde ela estiver."))

        column.addView(Ui.section(this, "Transparência dos botões"))
        val profile = Store.activeProfile(this)
        column.addView(Ui.slider(this, "Opacidade no perfil “${profile.name}”", 0.1f, 1f,
            profile.opacity, { "${(it * 100).toInt()}%" }) { value ->
            val profiles = Store.loadProfiles(this)
            profiles.firstOrNull { it.id == profile.id }?.opacity = value
            Store.saveProfiles(this, profiles)
            Engine.reload(this)
            Engine.onStateChanged?.invoke()
        })
    }
}
