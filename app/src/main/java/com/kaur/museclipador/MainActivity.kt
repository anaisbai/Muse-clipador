package com.kaur.museclipador

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast

class MainActivity : Activity() {
    private lateinit var column: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val (scroll, col) = Ui.screen(this)
        column = col
        setContentView(scroll)
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    private fun render() {
        column.removeAllViews()
        val profiles = Store.loadProfiles(this)
        val active = Store.activeProfile(this)

        column.addView(Ui.title(this, "🎮 Muse Clipador"))
        column.addView(Ui.subtitle(this, "Teclado e mouse em jogos mobile — sem ROOT"))

        // Status das permissões / ativação
        val card = Ui.card(this)
        card.addView(Ui.statusLine(this, "Sobreposição (bolinha)", canOverlay(), "permitida", "toque abaixo para permitir"))
        card.addView(Ui.statusLine(
            this, "Acessibilidade (teclado + toques)",
            MapperAccessibilityService.instance != null, "ativa", "ative nas configurações"
        ))
        card.addView(Ui.statusLine(
            this, "Servidor ADB/Shizuku (mouse/câmera)",
            ServerLink.connected, "conectado — menor latência", "opcional, veja Ativação"
        ))
        card.addView(Ui.statusLine(
            this, "Shizuku",
            ShizukuActivator.isAvailable(),
            if (ShizukuActivator.hasPermission()) "autorizado" else "rodando, falta autorizar",
            "não está rodando"
        ))
        card.addView(Ui.statusLine(
            this, "Mapeamento", Engine.running && !Engine.suspended,
            "rodando (${Engine.injector?.name ?: "—"})",
            if (Engine.suspended) "suspenso / digitando" else "parado"
        ))
        val now = System.currentTimeMillis()
        card.addView(Ui.statusLine(
            this, "Teclado",
            Engine.lastKeyAt > 0 && now - Engine.lastKeyAt < 10 * 60 * 1000,
            "reconhecido ✔", "aperte uma tecla com o mapeamento ligado"
        ))
        card.addView(Ui.statusLine(
            this, "Mouse",
            Engine.lastMouseAt > 0 && now - Engine.lastMouseAt < 10 * 60 * 1000,
            "reconhecido ✔", "mova o mouse (câmera precisa de Shizuku/ADB ativo)"
        ))
        column.addView(card)

        if (!canOverlay()) {
            column.addView(Ui.button(this, "Permitir sobreposição a outros apps") {
                startActivity(
                    Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
                )
            })
        }
        if (MapperAccessibilityService.instance == null) {
            column.addView(Ui.button(this, "Ativar serviço de acessibilidade") {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                toast("Encontre “Muse Clipador — mapeador” e ative")
            })
        }

        // Pronto pra jogar? + diagnóstico (ordem do CEO/juízes)
        val ready = canOverlay() &&
            (MapperAccessibilityService.instance != null || ServerLink.connected)
        column.addView(Ui.section(this,
            if (ready) "✅ Tudo pronto pra jogar" else "⚠️ Falta ativar — veja os botões acima"))
        if (!ServerLink.connected) {
            column.addView(Ui.body(this,
                "Sem Shizuku/ADB ativo: teclado funciona, mas câmera e tiro do mouse NÃO. " +
                "Ative em Ativação → Shizuku."))
        }
        column.addView(Ui.section(this, "Diagnóstico do toque"))
        column.addView(Ui.body(this,
            "Injetor: ${Engine.injector?.name ?: "NENHUM"}\n" +
            "Tela: ${Engine.screenW}×${Engine.screenH} · Motor: ${if (Engine.running) "ligado" else "parado"}" +
            "${if (Engine.suspended) " (SUSPENSO)" else ""}\n" +
            "Última tecla: ${Engine.lastKeyDiag}\n" +
            "Gestos: ${Engine.gesturesOk} ok / ${Engine.gesturesCancelled} cancelados\n" +
            "Servidor: ${ServerLink.status}"))
        column.addView(Ui.button(this, "👆 Testar toque (centro em 3s)") {
            val injector = Engine.injector
                ?: MapperAccessibilityService.instance?.let { AccessibilityInjector(it) }
            if (injector == null) {
                toast("Nenhum injetor: ative acessibilidade ou Shizuku")
            } else {
                toast("Toque de teste em 3s — abra o jogo e veja o centro")
                val handler = android.os.Handler(android.os.Looper.getMainLooper())
                handler.postDelayed({
                    val cx = Engine.screenW / 2f; val cy = Engine.screenH / 2f
                    injector.frame(listOf(PointerFrame(19, cx, cy, cx, cy, PointerPhase.DOWN)), 16)
                    handler.postDelayed({
                        injector.frame(listOf(PointerFrame(19, cx, cy, cx, cy, PointerPhase.UP)), 16)
                        toast("Toque enviado pelo ${injector.name}")
                    }, 120)
                }, 3000)
            }
        })

        column.addView(Ui.section(this, "Jogo selecionado: ${active.name}"))
        column.addView(Ui.button(this, "▶  Iniciar Jogo", primary = true) { startGame(active) })
        column.addView(Ui.button(this, "🎯  Editar sobre o jogo (ver o HUD)") {
            if (!canOverlay()) {
                toast("Permita a sobreposição primeiro (bolinha flutuante)")
            } else {
                Store.setActiveProfileId(this, active.id)
                OverlayService.startEdit(this)
                val launch = packageManager.getLaunchIntentForPackage(active.packageName)
                if (launch != null) startActivity(launch)
                else toast("Abra o jogo manualmente — o editor já está por cima")
            }
        })
        column.addView(Ui.button(this, "✏  Editar mapeamento (tela do app)") {
            startActivity(Intent(this, EditorActivity::class.java))
        })
        if (Engine.running) {
            column.addView(Ui.button(this, "⏹  Parar mapeamento e bolinha") {
                OverlayService.stop(this)
                render()
            })
        }

        column.addView(Ui.section(this, "Meus jogos / perfis"))
        for (profile in profiles) {
            val selected = profile.id == active.id
            column.addView(Ui.button(
                this,
                "${if (selected) "●" else "○"} ${profile.name}  (${profile.nodes.size} componentes)"
            ) {
                Store.setActiveProfileId(this, profile.id)
                Engine.reload(this)
                render()
            })
        }
        column.addView(Ui.button(this, "➕  Adicionar Jogo") { addGameDialog() })

        column.addView(Ui.section(this, "Menu"))
        column.addView(Ui.button(this, "🔌  Ativação (com fio / sem fio / transferir)") {
            startActivity(Intent(this, ActivationActivity::class.java))
        })
        column.addView(Ui.button(this, "👤  Conta") {
            startActivity(Intent(this, AccountActivity::class.java))
        })
        column.addView(Ui.button(this, "🎁  Sorteio / Loteria") {
            startActivity(Intent(this, LotteryActivity::class.java))
        })
        column.addView(Ui.button(this, "⚙  Configurações") {
            startActivity(Intent(this, SettingsActivity::class.java))
        })
        column.addView(Ui.button(this, "📖  Tutorial passo a passo") {
            startActivity(Intent(this, TutorialActivity::class.java))
        })
    }

    private fun canOverlay(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(this)

    private fun startGame(profile: Profile) {
        if (!canOverlay()) {
            toast("Permita a sobreposição primeiro (bolinha flutuante)")
            return
        }
        if (MapperAccessibilityService.instance == null && !ServerLink.connected) {
            toast("Falta ativar: ligue a acessibilidade ou o Shizuku primeiro")
            startActivity(Intent(this, ActivationActivity::class.java))
            return
        }
        Store.setActiveProfileId(this, profile.id)
        OverlayService.start(this)
        val launch = packageManager.getLaunchIntentForPackage(profile.packageName)
        if (launch != null) {
            startActivity(launch)
        } else {
            toast("Jogo não encontrado (${profile.packageName}). Mapeamento ligado — abra o jogo manualmente.")
        }
    }

    private fun addGameDialog() {
        val nameInput = EditText(this).apply { hint = "Nome do jogo (ex.: Free Fire)" }
        val pkgInput = EditText(this).apply { hint = "Pacote (ex.: com.dts.freefireth) — opcional" }
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(Ui.dp(this@MainActivity, 20), 0, Ui.dp(this@MainActivity, 20), 0)
            addView(nameInput); addView(pkgInput)
        }
        AlertDialog.Builder(this)
            .setTitle("Adicionar jogo")
            .setView(wrap)
            .setPositiveButton("Criar perfil") { _, _ ->
                val name = nameInput.text.toString().ifBlank { "Novo jogo" }
                val profiles = Store.loadProfiles(this)
                val profile = Profile.default(name, pkgInput.text.toString().trim())
                profiles.add(profile)
                Store.saveProfiles(this, profiles)
                Store.setActiveProfileId(this, profile.id)
                render()
                toast("Perfil “$name” criado com mapeamento padrão")
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
}
