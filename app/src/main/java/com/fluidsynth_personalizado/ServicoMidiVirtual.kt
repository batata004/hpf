package com.fluidsynth_personalizado

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.pm.ServiceInfo
import android.media.midi.MidiDeviceService
import android.media.midi.MidiDeviceStatus
import android.media.midi.MidiReceiver
import android.os.Process
import androidx.core.app.ServiceCompat

/**
 * Porta MIDI IN virtual "FluidSynth Personalizado" (declarada no manifest + res/xml/device_info.xml).
 * O Android anuncia a porta para os outros apps desde a instalação; este serviço é iniciado pelo
 * próprio sistema quando um app abre a porta, e então liga o áudio do sintetizador.
 */
class ServicoMidiVirtual : MidiDeviceService() {

    companion object {
        // true enquanto o serviço existe (um app abriu a porta). A tela usa isso ao religar a escuta.
        @Volatile
        var ativo = false
    }

    private val receptor = object : MidiReceiver() {
        @Volatile private var threadAjustada: Thread? = null

        override fun onSend(msg: ByteArray, offset: Int, count: Int, timestamp: Long) {
            // Escuta desligada na tela: a porta continua anunciada, mas tudo que chega é descartado
            if (!Estado.escutaPermitida) return
            // Latência: esta thread (do sistema) é quem dispara cada nota no sintetizador. Com prioridade de áudio
            // ela não espera atrás de outras tarefas quando a CPU está ocupada. Feito uma vez por thread.
            // (compara o objeto Thread: não faz chamada de sistema a cada mensagem, ao contrário de Process.myTid())
            val atual = Thread.currentThread()
            if (atual !== threadAjustada) {
                threadAjustada = atual
                try {
                    Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
                } catch (_: Throwable) {
                    // sem permissão: segue com a prioridade normal
                }
            }
            try {
                if (Native.midi(msg, offset, count) != 0) {
                    Estado.atualizarCcCanaisAsync()
                }
            } catch (_: Throwable) {
                // uma mensagem ruim não pode derrubar o serviço no meio da execução
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        ativo = true
        Estado.iniciar(applicationContext)   // carrega SoundFonts e canais se o app ainda não estava aberto
        try { primeiroPlano() } catch (_: Exception) { }   // mantém o áudio vivo; se o sistema negar, segue sem
        if (Estado.escutaPermitida) Motor.iniciar()   // com a escuta desligada o áudio só liga quando ela for religada
    }

    override fun onGetInputPortReceivers(): Array<MidiReceiver> = arrayOf(receptor)

    override fun onDeviceStatusChanged(status: MidiDeviceStatus) {
        try {
            Estado.definirConectado(status.isInputPortOpen(0))
        } catch (_: Throwable) {
        }
    }

    override fun onClose() {
        Estado.definirConectado(false)
    }

    override fun onDestroy() {
        ativo = false
        Motor.parar()
        Estado.definirConectado(false)
        try { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) } catch (_: Exception) { }
        super.onDestroy()
    }

    private fun primeiroPlano() {
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel("sf", "Sintetizador", NotificationManager.IMPORTANCE_LOW))
        val n = Notification.Builder(this, "sf")
            .setContentTitle("FluidSynth Personalizado")
            .setContentText("Porta MIDI em uso")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .build()
        ServiceCompat.startForeground(this, 1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
    }
}
