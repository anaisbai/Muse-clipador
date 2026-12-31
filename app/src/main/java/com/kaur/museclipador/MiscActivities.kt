package com.kaur.museclipador

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.EditText
import android.widget.Toast
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.random.Random

/**
 * Ativação sem ROOT, três formas:
 * 1) Com fio (OTG/cabo): PC ou outro aparelho roda os comandos ADB.
 * 2) Sem fio: depuração USB sem fio (Android 11+) pareia e roda os mesmos comandos.
 * 3) Transferência: exportar/importar keymaps entre dispositivos.
 * O servidor roda como usuário shell (app_process) — sem ROOT —, lê
 * teclado/mouse do /dev/input e injeta toques multitouch reais.
 */
class ActivationActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val (scroll, column) = Ui.screen(this)
        setContentView(scroll)
        val serverPath = extractServerDex()

        column.addView(Ui.title(this, "🔌 Ativação sem ROOT"))
        column.addView(Ui.subtitle(this,
            "Sem ativação, o app já funciona pela Acessibilidade (teclado → toques). " +
            "Com ativação ADB, o mouse controla a câmera com multitouch real e menor latência, " +
            "igual aos mapeadores comerciais. Nenhum método precisa de ROOT."))

        column.addView(Ui.section(this, "⚡ Ativação pelo Shizuku (recomendada)"))
        column.addView(Ui.body(this,
            "Se você já usa o Shizuku, é o jeito mais fácil: sem cabo, sem PC e sem ROOT " +
            "(quando o Shizuku roda como shell). Abra o Shizuku, inicie o serviço dele e " +
            "toque no botão abaixo — ele pede sua autorização e sobe o servidor do mapeador.\n\n" +
            "Status: " + when {
                ServerLink.connected -> "🟢 servidor conectado"
                ShizukuActivator.hasPermission() ->
                    "🟡 Shizuku autorizado (${ShizukuActivator.uidLabel()}), servidor parado"
                ShizukuActivator.isAvailable() -> "🟡 Shizuku rodando, falta autorizar"
                else -> "🔴 Shizuku não está rodando"
            }))
        column.addView(Ui.button(this, "⚡ Ativar pelo Shizuku", primary = true) {
            toast(ShizukuActivator.activate(this))
            column.postDelayed({ recreate() }, 2500)
        })
        column.addView(Ui.button(this, "Abrir app Shizuku") {
            val launch = packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
            if (launch != null) startActivity(launch)
            else toast("Shizuku não instalado — baixe na Play Store")
        })

        column.addView(Ui.section(this, "1) Ativação com fio (OTG / cabo)"))
        column.addView(Ui.body(this,
            "1. Ative Opções do desenvolvedor → Depuração USB.\n" +
            "2. Conecte o celular no PC (ou outro aparelho via OTG).\n" +
            "3. Rode os comandos abaixo no PC.\n" +
            "4. Volte aqui e toque em “Testar conexão”."))
        column.addView(Ui.body(this, activationCommands(serverPath)))
        column.addView(Ui.button(this, "Copiar comandos") { copy(activationCommands(serverPath)) })

        column.addView(Ui.section(this, "2) Ativação sem fio (depuração sem fio)"))
        column.addView(Ui.body(this,
            "Android 11+: Opções do desenvolvedor → Depuração sem fio → Parear dispositivo " +
            "com código. No PC (mesma rede Wi-Fi):\n\n" +
            "adb pair IP:PORTA_DE_PAREAMENTO\n" +
            "adb connect IP:PORTA_DE_CONEXAO\n\n" +
            "Depois rode os mesmos comandos do método com fio. " +
            "A ativação dura até reiniciar o aparelho."))
        column.addView(Ui.button(this, "Abrir opções do desenvolvedor") {
            runCatching {
                startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
            }.onFailure { toast("Abra Configurações → Sistema → Opções do desenvolvedor") }
        })

        column.addView(Ui.section(this, "3) Transferência entre dispositivos"))
        column.addView(Ui.body(this,
            "Exporte o keymap do perfil atual e importe no outro aparelho " +
            "(também dá pra compartilhar o arquivo)."))
        column.addView(Ui.button(this, "Exportar keymap (compartilhar)") {
            val profile = Store.activeProfile(this)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "application/json"
                putExtra(Intent.EXTRA_SUBJECT, "Keymap ${profile.name}")
                putExtra(Intent.EXTRA_TEXT, Store.exportProfile(profile))
            }
            startActivity(Intent.createChooser(intent, "Compartilhar keymap"))
        })
        column.addView(Ui.button(this, "Importar keymap do editor") {
            startActivity(Intent(this, EditorActivity::class.java))
            toast("No editor: Importar / Exportar")
        })

        column.addView(Ui.section(this, "Status"))
        column.addView(Ui.body(this,
            if (ServerLink.connected) "🟢 Servidor ADB conectado."
            else "🔴 Servidor ADB não conectado (opcional)."))
        column.addView(Ui.button(this, "Testar conexão com o servidor", primary = true) {
            ServerLink.tryConnect(this)
            toast("Tentando conectar em 127.0.0.1:${ServerLink.PORT}…")
            column.postDelayed({ recreate() }, 1200)
        })
    }

    private fun activationCommands(serverPath: String): String =
        "adb push \"$serverPath\" /data/local/tmp/muse-server.dex\n" +
        "adb shell \"CLASSPATH=/data/local/tmp/muse-server.dex app_process /system/bin " +
        "com.kaur.museclipador.server.ServerMain\""

    /** Extrai o server.dex dos assets para um caminho acessível ao adb push. */
    private fun extractServerDex(): String {
        val dir = getExternalFilesDir(null) ?: filesDir
        val out = File(dir, "muse-server.dex")
        runCatching {
            assets.open("server.dex").use { input ->
                out.outputStream().use { input.copyTo(it) }
            }
        }
        return out.absolutePath
    }

    private fun copy(text: String) {
        val clipboard = getSystemService(ClipboardManager::class.java)
        clipboard.setPrimaryClip(ClipData.newPlainText("ativacao", text))
        toast("Comandos copiados")
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
}

/** Conta local (nome salvo no aparelho; sem servidor de contas próprio). */
class AccountActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val (scroll, column) = Ui.screen(this)
        setContentView(scroll)
        column.addView(Ui.title(this, "👤 Conta"))
        val name = Store.accountName(this)
        column.addView(Ui.subtitle(this,
            if (name.isBlank()) "Você ainda não definiu um nome de conta."
            else "Olá, $name! Pontos: ${Store.points(this)}"))
        val input = EditText(this).apply {
            hint = "Nome de usuário"
            setText(name)
            setTextColor(Ui.TEXT)
            setHintTextColor(Ui.MUTED)
        }
        column.addView(input)
        column.addView(Ui.button(this, "Salvar conta", primary = true) {
            Store.setAccountName(this, input.text.toString().trim())
            toast("Conta salva neste aparelho")
            recreate()
        })
        column.addView(Ui.body(this,
            "Obs.: diferente do app comercial, aqui não existe servidor de contas — " +
            "nome e pontos ficam salvos localmente, sem cadastro nem senha."))
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}

/** Sorteio/loteria local diária de pontos. */
class LotteryActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val (scroll, column) = Ui.screen(this)
        setContentView(scroll)
        column.addView(Ui.title(this, "🎁 Sorteio / Loteria"))
        column.addView(Ui.subtitle(this, "Um giro grátis por dia. Pontos atuais: ${Store.points(this)}"))
        val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        val already = Store.lastLotteryDay(this) == today
        column.addView(Ui.button(
            this,
            if (already) "Você já girou hoje — volte amanhã" else "🎰 Girar agora",
            primary = !already
        ) {
            if (already) return@button
            val prizes = listOf(0, 5, 10, 10, 20, 20, 50, 100, 200, 500)
            val prize = prizes[Random.nextInt(prizes.size)]
            Store.setLastLotteryDay(this, today)
            val total = Store.addPoints(this, prize)
            toast(if (prize > 0) "🎉 Você ganhou $prize pontos! Total: $total" else "Não foi dessa vez 😅")
            recreate()
        })
        column.addView(Ui.body(this,
            "Prêmios possíveis: 5, 10, 20, 50, 100, 200 ou 500 pontos. " +
            "É um sorteio local, só por diversão — sem dinheiro real."))
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
}

/** Tutorial passo a passo para iniciantes. */
class TutorialActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val (scroll, column) = Ui.screen(this)
        setContentView(scroll)
        column.addView(Ui.title(this, "📖 Tutorial"))
        column.addView(Ui.subtitle(this, "Do zero até jogar com teclado e mouse, sem ROOT."))

        val steps = listOf(
            "1. Permissões" to
                "Na tela inicial, permita a sobreposição (bolinha flutuante) e ative o " +
                "serviço de acessibilidade “Muse Clipador — mapeador”. É isso que lê o " +
                "teclado e transforma em toques, sem ROOT.",
            "2. Conecte teclado e mouse" to
                "Use hub OTG com fio ou Bluetooth. O Android reconhece os dois como " +
                "dispositivos de entrada normais.",
            "3. Ativação (recomendada pro mouse)" to
                "Para a câmera seguir o mouse com multitouch real e sem lag, faça a " +
                "ativação com fio ou sem fio na tela Ativação. Dura até reiniciar o aparelho.",
            "4. Escolha ou crie o jogo" to
                "Selecione um perfil (Free Fire, PUBG…) ou toque em Adicionar Jogo. " +
                "Cada jogo tem seu próprio keymap.",
            "5. Edite o keymap" to
                "No editor, arraste cada componente pra cima do botão correspondente do " +
                "jogo: analógico no joystick, tiro no botão de atirar, câmera numa área " +
                "livre da direita. Toque num componente para trocar a tecla.",
            "6. Inicie o jogo" to
                "Toque em Iniciar Jogo. A bolinha laranja aparece dentro do jogo; " +
                "toque nela para suspender, editar ou ajustar sem sair da partida.",
            "7. Digitar no chat" to
                "Aperte a tecla de Suspender/Digitar (padrão F9) ou use o menu da " +
                "bolinha: o mapeamento pausa e o teclado volta ao normal. Aperte de novo pra voltar.",
            "8. Ajuste fino" to
                "Câmera rápida/lenta demais? Mexa na sensibilidade normal e com mira (ADS). " +
                "Mira subindo ao atirar? Aumente a compensação de recuo aos poucos. " +
                "Sensação de atraso? Suba o polling rate para 120–240 Hz.",
            "9. Macros" to
                "No editor, adicione um componente Macro e configure: Key Down dispara ao " +
                "pressionar, Key Up ao soltar, Loop repete enquanto segurar e Down/Up faz " +
                "uma ação ao pressionar e outra ao soltar, com tempos ajustáveis."
        )
        for ((title, text) in steps) {
            column.addView(Ui.section(this, title))
            column.addView(Ui.body(this, text))
        }
    }
}
