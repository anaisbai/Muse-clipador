package com.kaur.museclipador

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import com.kaur.museclipador.server.ServerMain
import rikka.shizuku.Shizuku

/**
 * Serviço que roda dentro do processo do Shizuku (usuário shell ou root,
 * conforme o Shizuku foi iniciado). É ele que lê teclado/mouse e injeta
 * os toques multitouch — mesmo servidor da ativação ADB, sem cabo.
 */
class ServerUserService(@Suppress("UNUSED_PARAMETER") context: Context) : IServerService.Stub() {
    override fun start() {
        ServerMain.startInThread()
    }

    override fun destroy() {
        System.exit(0)
    }
}

/** Ativação pelo Shizuku: pedir permissão e subir o servidor. */
object ShizukuActivator {
    private const val REQUEST_CODE = 2718
    @Volatile var serviceRunning = false
        private set
    var onStatusChanged: (() -> Unit)? = null
    private var listenerRegistered = false
    private var appContext: Context? = null

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            runCatching {
                IServerService.Stub.asInterface(binder)?.start()
                serviceRunning = true
            }
            onStatusChanged?.invoke()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            serviceRunning = false
            onStatusChanged?.invoke()
        }
    }

    /** Shizuku instalado e rodando (binder vivo). */
    fun isAvailable(): Boolean = runCatching { Shizuku.pingBinder() }.getOrDefault(false)

    fun hasPermission(): Boolean =
        isAvailable() && runCatching {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)

    fun uidLabel(): String = when (runCatching { Shizuku.getUid() }.getOrDefault(-1)) {
        0 -> "root"
        2000 -> "shell (sem ROOT)"
        else -> "desconhecido"
    }

    /**
     * Ativa: se falta permissão, pede (o Shizuku mostra a tela dele);
     * com permissão, sobe o servidor e conecta o app nele.
     * Retorna uma mensagem para mostrar ao usuário.
     */
    fun activate(ctx: Context): String {
        if (!isAvailable()) {
            return "Shizuku não está rodando. Abra o app Shizuku, inicie o serviço " +
                "(via depuração sem fio ou cabo) e tente de novo."
        }
        if (!hasPermission()) {
            if (!listenerRegistered) {
                listenerRegistered = true
                Shizuku.addRequestPermissionResultListener { requestCode, grantResult ->
                    if (requestCode == REQUEST_CODE &&
                        grantResult == PackageManager.PERMISSION_GRANTED
                    ) {
                        appContext?.let { bind(it) }
                    }
                    onStatusChanged?.invoke()
                }
            }
            appContext = ctx.applicationContext
            Shizuku.requestPermission(REQUEST_CODE)
            return "Autorize o Muse Clipador na tela do Shizuku…"
        }
        bind(ctx)
        return "Subindo servidor pelo Shizuku (${uidLabel()})…"
    }

    private fun bind(ctx: Context) {
        // Reinicia o servidor: mata o antigo (sem trava do mouse) e sobe o novo.
        runCatching {
            val oldArgs = Shizuku.UserServiceArgs(
                ComponentName(ctx.packageName, ServerUserService::class.java.name)
            ).daemon(false).processNameSuffix("server")
            Shizuku.unbindUserService(oldArgs, connection, true)
        }
        Thread.sleep(600)
        val args = Shizuku.UserServiceArgs(
            ComponentName(ctx.packageName, ServerUserService::class.java.name)
        )
            .daemon(false)
            .processNameSuffix("server")
            .version(runCatching {
                ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionCode
            }.getOrDefault(1))
        val bound = runCatching { Shizuku.bindUserService(args, connection) }
        if (bound.isFailure) {
            onStatusChanged?.invoke()
            return
        }
        // O servidor escuta em localhost:27183; conecta o motor nele.
        Thread {
            repeat(10) {
                Thread.sleep(500)
                ServerLink.tryConnect(ctx)
                if (ServerLink.connected) return@Thread
            }
        }.apply { isDaemon = true }.start()
    }
}
