package com.fluidsynth_personalizado

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import android.widget.Toast
import android.media.projection.MediaProjection
import androidx.compose.runtime.mutableStateOf
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

object Gravador {
    private const val TAG = "Gravador"
    private const val PREF_SEQ = "gravacao_seq"

    val botaoFlutuanteVisivel = mutableStateOf(false)
    val gravando = mutableStateOf(false)
    val ocupado = mutableStateOf(false)

    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var capturaPronta = false
    @Volatile private var inicioPendente: Context? = null

    private fun noPrincipal(bloco: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) bloco()
        else mainHandler.post(bloco)
    }

    private fun avisar(ctx: Context, msg: String, audioUri: Uri? = null) {
        val app = ctx.applicationContext
        noPrincipal {
            try {
                if (!ServicoGravacaoFlutuante.mostrarAviso(msg, audioUri)) {
                    Toast.makeText(app, msg, Toast.LENGTH_SHORT).show()
                }
            } catch (_: Throwable) {
            }
        }
    }

    private fun arquivoTemp(ctx: Context): File =
        File(ctx.applicationContext.cacheDir, "gravacao_temp.wav")

    fun iniciar(ctx: Context) {
        val app = ctx.applicationContext
        Estado.iniciar(app)
        if (gravando.value || ocupado.value) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            autorizacaoFalhou(app, "Captura de áudio do Android exige Android 10 ou superior")
            return
        }
        inicioPendente = app
        noPrincipal {
            gravando.value = true
            ocupado.value = true
        }
        if (capturaPronta) {
            executor.execute { iniciarArquivo(app) }
        } else {
            try {
                ctx.startActivity(Intent(ctx, CaptureConsentActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (t: Throwable) {
                Log.e(TAG, "falha ao abrir autorização de captura", t)
                autorizacaoFalhou(app, "Não foi possível solicitar autorização de captura")
            }
        }
    }

    fun configurarCaptura(ctx: Context, projection: MediaProjection) {
        val app = ctx.applicationContext
        executor.execute {
            try {
                capturaPronta = AudioPlaybackCaptureEngine.configurar(app, projection)
                if (!capturaPronta) {
                    autorizacaoFalhou(app, "O Android não disponibilizou o áudio do app para captura")
                    solicitarEncerramentoDaSessao(app)
                    return@execute
                }
                inicioPendente?.let { iniciarArquivo(it) }
            } catch (t: Throwable) {
                Log.e(TAG, "falha ao preparar a captura de áudio", t)
                capturaPronta = false
                autorizacaoFalhou(app, "Não foi possível preparar a captura de áudio")
                solicitarEncerramentoDaSessao(app)
            }
        }
    }

    private fun solicitarEncerramentoDaSessao(ctx: Context) {
        try {
            ctx.startService(
                Intent(ctx, ServicoCapturaAudio::class.java)
                    .setAction(ServicoCapturaAudio.ACTION_PARAR)
            )
        } catch (t: Throwable) {
            Log.w(TAG, "não foi possível encerrar a sessão de captura", t)
        }
    }

    private fun iniciarArquivo(ctx: Context) {
        if (inicioPendente == null || !capturaPronta) return
        try {
            val temp = arquivoTemp(ctx)
            if (temp.exists()) temp.delete()
            if (!AudioPlaybackCaptureEngine.iniciar(temp)) {
                inicioPendente = null
                noPrincipal {
                    gravando.value = false
                    ocupado.value = false
                    ServicoGravacaoFlutuante.atualizarEstadoGravacao(false)
                }
                avisar(ctx, "O Android não iniciou a captura. Verifique se o app está reproduzindo áudio.")
                return
            }
            inicioPendente = null
            noPrincipal {
                gravando.value = true
                ocupado.value = false
                ServicoGravacaoFlutuante.atualizarEstadoGravacao(true)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "falha ao iniciar gravação", t)
            inicioPendente = null
            noPrincipal {
                gravando.value = false
                ocupado.value = false
                ServicoGravacaoFlutuante.atualizarEstadoGravacao(false)
            }
            avisar(ctx, "Não foi possível iniciar a gravação")
        }
    }

    fun autorizacaoFalhou(ctx: Context, mensagem: String) {
        inicioPendente = null
        noPrincipal {
            gravando.value = false
            ocupado.value = false
            ServicoGravacaoFlutuante.atualizarEstadoGravacao(false)
        }
        avisar(ctx, mensagem)
    }

    fun projecaoEncerrada(ctx: Context, mensagem: String) {
        val app = ctx.applicationContext
        var informar = true
        when {
            inicioPendente != null -> {
                autorizacaoFalhou(app, mensagem)
                informar = false
            }
            gravando.value && !ocupado.value -> {
                parar(app, descartar = false)
                informar = false
            }
        }
        executor.execute {
            try {
                AudioPlaybackCaptureEngine.encerrarSessao()
            } catch (t: Throwable) {
                Log.w(TAG, "falha ao liberar a sessão de captura", t)
            } finally {
                capturaPronta = false
            }
        }
        if (informar) avisar(app, mensagem)
    }

    fun parar(ctx: Context, descartar: Boolean) {
        val app = ctx.applicationContext
        if (!gravando.value && !ocupado.value) return
        inicioPendente = null
        noPrincipal {
            gravando.value = false
            ocupado.value = true
            ServicoGravacaoFlutuante.atualizarEstadoGravacao(false)
        }
        executor.execute {
            val temp = arquivoTemp(app)
            try {
                val temDados = AudioPlaybackCaptureEngine.parar()
                if (descartar) {
                    if (temp.exists()) temp.delete()
                    avisar(app, "Gravação descartada")
                } else if (temDados && temp.exists() && temp.length() > 44L) {
                    val prefs = app.getSharedPreferences("sfmixer", Context.MODE_PRIVATE)
                    val seq = prefs.getInt(PREF_SEQ, 1).coerceAtLeast(1)
                    val hora = SimpleDateFormat("HH-mm-ss", Locale.getDefault()).format(Date())
                    val nome = "%03d - %s.wav".format(Locale.US, seq, hora)
                    val audioUri = salvarEmDownloads(app, temp, nome)
                    if (audioUri != null) {
                        prefs.edit().putInt(PREF_SEQ, seq + 1).apply()
                        avisar(app, "Salvo em Downloads: $nome", audioUri)
                    } else {
                        avisar(app, "Erro ao salvar arquivo WAV em Downloads")
                    }
                    if (temp.exists()) temp.delete()
                } else {
                    if (temp.exists()) temp.delete()
                    avisar(app, "Nenhum áudio capturado (verifique se há app MIDI conectado)")
                }
            } catch (t: Throwable) {
                Log.e(TAG, "falha ao finalizar gravação", t)
                try {
                    if (temp.exists()) temp.delete()
                } catch (_: Throwable) {
                }
            } finally {
                noPrincipal {
                    gravando.value = false
                    ocupado.value = false
                    ServicoGravacaoFlutuante.atualizarEstadoGravacao(false)
                }
            }
        }
    }

    private fun salvarEmDownloads(ctx: Context, origem: File, nome: String): Uri? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = ctx.contentResolver
            val valores = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, nome)
                put(MediaStore.Downloads.MIME_TYPE, "audio/wav")
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, valores) ?: return null
            return try {
                resolver.openOutputStream(uri)?.use { out ->
                    FileInputStream(origem).use { input ->
                        input.copyTo(out, 65536)
                    }
                } ?: run {
                    resolver.delete(uri, null, null)
                    return null
                }
                valores.clear()
                valores.put(MediaStore.Downloads.IS_PENDING, 0)
                resolver.update(uri, valores, null, null)
                uri
            } catch (t: Throwable) {
                Log.e(TAG, "erro ao gravar no MediaStore.Downloads", t)
                try {
                    resolver.delete(uri, null, null)
                } catch (_: Throwable) {
                }
                null
            }
        } else {
            return try {
                @Suppress("DEPRECATION")
                val pasta = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                if (!pasta.exists()) pasta.mkdirs()
                val destino = File(pasta, nome)
                FileInputStream(origem).use { input ->
                    FileOutputStream(destino).use { out ->
                        input.copyTo(out, 65536)
                    }
                }
                MediaScannerConnection.scanFile(ctx, arrayOf(destino.absolutePath), arrayOf("audio/wav"), null)
                FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", destino)
            } catch (t: Throwable) {
                Log.e(TAG, "erro ao gravar em Downloads (legado)", t)
                null
            }
        }
    }
}
