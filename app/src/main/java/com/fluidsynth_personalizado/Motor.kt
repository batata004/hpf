package com.fluidsynth_personalizado

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder

object Motor {
    @Volatile var desejado = false
        private set
    @Volatile private var rodando = false
    @Volatile private var usandoDriverNativo = false
    @Volatile private var audioTrack: AudioTrack? = null
    @Volatile private var framesBuffer = 128
    private var thread: Thread? = null
    // Cada execução do AudioTrack tem um número de sessão: uma thread antiga que demore a sair nunca continua
    // tocando por cima de uma sessão nova (a thread só roda enquanto a sessão dela é a atual).
    @Volatile private var sessao = 0
    @Volatile private var threadPendente: Thread? = null
    private var esperaThreadDesde = 0L
    private var tentativasRecuperacao = 0
    private val handler = Handler(Looper.getMainLooper())

    fun iniciar() {
        desejado = true
        Estado.agendarNoMotor {
            if (desejado) iniciarInterno()
        }
    }

    fun parar() {
        desejado = false
        Estado.agendarNoMotor {
            if (!desejado) pararInterno()
        }
    }

    fun reiniciarSeAtivo() {
        Estado.agendarNoMotor {
            if (desejado) {
                pararInterno()
                iniciarInterno()
            }
        }
    }

    fun atualizarBufferAudioTrackSeAtivo() {
        if (!rodando || usandoDriverNativo) return
        try {
            audioTrack?.setBufferSizeInFrames((framesBuffer * Estado.qtdBuffers.value).coerceAtLeast(framesBuffer))
        } catch (t: Throwable) {
            Log.e("Motor", "falha ao ajustar buffer do AudioTrack", t)
        }
    }

    fun iniciarInterno() {
        if (rodando) return
        if (Estado.erroSynth.value) return   // sem sintetizador não há o que tocar (a tela oferece "Tentar novamente")
        val driver = Estado.driverAudio.value
        val periodSize = Estado.tamanhoBufferEfetivo()
        val periods = Estado.qtdBuffers.value
        val perf = Estado.oboeModoPerf.value
        val share = Estado.oboeCompartilhamento.value
        val taxa = Estado.taxaEfetiva()

        if (driver != "audiotrack") {
            val modo = Native.iniciarAudio(driver, periodSize, periods, perf, share)
            if (modo.isNotEmpty()) {
                usandoDriverNativo = true
                rodando = true
                Estado.definirStatusAudio(modo)
                return
            }
        }

        // Fallback Kotlin AudioTrack (ou quando selecionado explicitamente)
        // Se a thread da sessão anterior ainda não saiu (driver preso numa escrita), espera um pouco antes de abrir
        // outro track. Passados 3 s segue em frente: a thread velha já está invalidada pelo número de sessão.
        val pendente = threadPendente
        if (pendente != null && pendente.isAlive) {
            val agora = System.currentTimeMillis()
            if (esperaThreadDesde == 0L) esperaThreadDesde = agora
            if (agora - esperaThreadDesde < 3_000L) {
                handler.postDelayed({
                    Estado.agendarNoMotor {
                        if (desejado && !rodando) iniciarInterno()
                    }
                }, 250L)
                return
            }
        }
        threadPendente = null
        esperaThreadDesde = 0L

        val frames = maxOf(64, periodSize)
        framesBuffer = frames
        val bytesBloco = frames * 2 * 4
        val minimo = AudioTrack.getMinBufferSize(
            taxa,
            AudioFormat.CHANNEL_OUT_STEREO,
            AudioFormat.ENCODING_PCM_FLOAT
        ).coerceAtLeast(bytesBloco)
        val bufferBytes = maxOf(minimo, bytesBloco * maxOf(2, periods))

        val track = try {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                        .setSampleRate(taxa)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .build()
                )
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .setBufferSizeInBytes(bufferBytes)
                .build()
                .also { it.setBufferSizeInFrames((frames * periods).coerceAtLeast(frames)) }
        } catch (t: Throwable) {
            Log.e("Motor", "falha ao criar AudioTrack", t)
            Estado.definirStatusAudio("")
            return
        }
        audioTrack = track

        usandoDriverNativo = false
        rodando = true
        Estado.definirStatusAudio("audiotrack")

        val minhaSessao = ++sessao
        thread = Thread {
            val inicioMs = System.currentTimeMillis()
            fun sessaoAtiva() = rodando && sessao == minhaSessao
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
                val buf = ByteBuffer.allocateDirect(bytesBloco).order(ByteOrder.nativeOrder())
                track.play()
                while (sessaoAtiva()) {
                    Native.renderizar(buf, frames)
                    buf.position(0)
                    while (buf.hasRemaining() && sessaoAtiva()) {
                        val escrito = track.write(buf, buf.remaining(), AudioTrack.WRITE_BLOCKING)
                        if (escrito < 0) {
                            Log.e("Motor", "AudioTrack.write falhou: $escrito")
                            break
                        }
                        if (escrito == 0) Thread.yield()
                    }
                    if (buf.hasRemaining()) break
                }
            } catch (t: Throwable) {
                Log.e("Motor", "thread de áudio falhou", t)
            } finally {
                try {
                    track.stop()
                } catch (_: Exception) {
                }
                track.release()
                if (audioTrack === track) {
                    val falhaInesperada = rodando
                    audioTrack = null
                    rodando = false
                    Estado.definirStatusAudio("")
                    if (falhaInesperada && desejado) {
                        if (System.currentTimeMillis() - inicioMs >= 30_000L) tentativasRecuperacao = 0
                        tentativasRecuperacao = (tentativasRecuperacao + 1).coerceAtMost(5)
                        val atrasoMs = (250L shl (tentativasRecuperacao - 1)).coerceAtMost(5_000L)
                        handler.postDelayed({
                            Estado.agendarNoMotor {
                                if (desejado && !rodando) iniciarInterno()
                            }
                        }, atrasoMs)
                    } else if (!falhaInesperada) {
                        tentativasRecuperacao = 0
                    }
                }
            }
        }.also { it.start() }
    }

    fun pararInterno() {
        if (!rodando) {
            Estado.definirStatusAudio("")
            return
        }
        rodando = false
        sessao++   // invalida já a thread do AudioTrack em execução (se houver)
        if (usandoDriverNativo) {
            Native.pararAudio()
            usandoDriverNativo = false
        } else {
            // Desbloqueia uma escrita bloqueante antes de aguardar a thread terminar.
            audioTrack?.let { track ->
                try {
                    track.pause()
                    track.flush()
                } catch (t: Throwable) {
                    Log.w("Motor", "falha ao interromper AudioTrack", t)
                }
            }
            // Com limite: se o driver travar numa escrita, o executor do motor não pode ficar preso para sempre
            val antiga = thread
            try {
                antiga?.join(1500)
            } catch (_: InterruptedException) {
            }
            if (antiga != null && antiga.isAlive) {
                Log.w("Motor", "a thread do AudioTrack não encerrou em 1,5 s; a próxima sessão espera por ela")
                threadPendente = antiga
                esperaThreadDesde = 0L
            }
            thread = null
            // fora do parser MIDI: não corrompe uma mensagem do teclado que esteja chegando dividida
            Native.silenciar()
        }
        Estado.definirStatusAudio("")
    }
}
