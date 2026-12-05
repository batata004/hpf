package com.fluidsynth_personalizado

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.ServiceCompat
import java.util.concurrent.atomic.AtomicBoolean

/** Mantém uma autorização do MediaProjection ativa para reutilização entre gravações. */
class ServicoCapturaAudio : Service() {
    companion object {
        const val ACTION_INICIAR = "com.fluidsynth_personalizado.INICIAR_CAPTURA_AUDIO"
        const val ACTION_PARAR = "com.fluidsynth_personalizado.PARAR_CAPTURA_AUDIO"
        const val EXTRA_RESULTADO = "resultado_projecao"
        const val EXTRA_DADOS = "dados_projecao"
        private const val CHANNEL_ID = "captura_audio"
        private const val NOTIFICATION_ID = 3
    }

    private var projection: MediaProjection? = null
    private val finalizacaoIniciada = AtomicBoolean(false)

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            projection = null
            finalizarSessao("A autorização de captura do Android foi encerrada")
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PARAR -> {
                projection?.stop()
                if (projection == null) finalizarSessao("Sessão de captura encerrada")
            }
            ACTION_INICIAR -> iniciarSessao(intent)
            else -> stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    private fun iniciarSessao(intent: Intent) {
        if (projection != null) return
        try {
            iniciarPrimeiroPlano()
            val resultado = intent.getIntExtra(EXTRA_RESULTADO, 0)
            val dados = if (Build.VERSION.SDK_INT >= 33) {
                intent.getParcelableExtra(EXTRA_DADOS, Intent::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(EXTRA_DADOS) as? Intent
            }
            if (dados == null) {
                finalizarSessao("Não foi possível obter a autorização de captura")
                return
            }
            val manager = getSystemService(MediaProjectionManager::class.java)
            val nova = manager.getMediaProjection(resultado, dados)
            if (nova == null) {
                finalizarSessao("O Android não concedeu a sessão de captura")
                return
            }
            projection = nova
            nova.registerCallback(projectionCallback, Handler(Looper.getMainLooper()))
            Gravador.configurarCaptura(applicationContext, nova)
        } catch (t: Throwable) {
            Log.e("ServicoCaptura", "falha ao criar a sessão de captura", t)
            projection?.stop()
            projection = null
            finalizarSessao("Não foi possível preparar a captura de áudio")
        }
    }

    private fun iniciarPrimeiroPlano() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Captura do áudio do app", NotificationManager.IMPORTANCE_LOW)
        )
        val stopIntent = PendingIntent.getService(
            this,
            31,
            Intent(this, ServicoCapturaAudio::class.java).setAction(ACTION_PARAR),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Captura do FluidSynth ativa")
            .setContentText("A autorização será reutilizada nas próximas gravações")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Encerrar sessão", stopIntent).build())
            .build()
        val tipo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        } else 0
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, tipo)
    }

    private fun finalizarSessao(mensagem: String) {
        if (!finalizacaoIniciada.compareAndSet(false, true)) return
        Gravador.projecaoEncerrada(applicationContext, mensagem)
        stopSelf()
    }

    override fun onDestroy() {
        projection?.let {
            projection = null
            try {
                it.unregisterCallback(projectionCallback)
                it.stop()
            } catch (t: Throwable) {
                Log.w("ServicoCaptura", "falha ao fechar a projeção", t)
            }
            finalizarSessao("Sessão de captura encerrada")
        }
        try {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        } catch (_: Throwable) {
        }
        super.onDestroy()
    }
}
