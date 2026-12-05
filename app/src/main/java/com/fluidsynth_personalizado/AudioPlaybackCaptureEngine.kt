package com.fluidsynth_personalizado

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.AudioPlaybackCaptureConfiguration
import android.os.Process
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean

/** Captura apenas o UID deste aplicativo e conserva o AudioRecord para os próximos clipes. */
@RequiresApi(29)
internal object AudioPlaybackCaptureEngine {
    private const val TAG = "AudioPlaybackCapture"
    private var projection: MediaProjection? = null
    private var record: AudioRecord? = null
    private var sampleRate = 48000
    @Volatile private var reading = false
    @Volatile private var bytesWritten = 0L
    private var readThread: Thread? = null
    private var output: BufferedOutputStream? = null
    private var outputFile: File? = null
    private val active = AtomicBoolean(false)

    @Synchronized
    fun configurar(context: Context, mediaProjection: MediaProjection): Boolean {
        if (record?.state == AudioRecord.STATE_INITIALIZED && projection != null) return true
        liberarAudioRecord()
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return false
        }

        val captureConfig = AudioPlaybackCaptureConfiguration.Builder(mediaProjection)
            .addMatchingUid(Process.myUid())
            .build()
        val taxas = listOf(Estado.taxaEfetiva(), Estado.taxaNativa, 48000, 44100)
            .filter { it in 8000..192000 }
            .distinct()

        for (taxa in taxas) {
            try {
                val minimo = AudioRecord.getMinBufferSize(
                    taxa,
                    AudioFormat.CHANNEL_IN_STEREO,
                    AudioFormat.ENCODING_PCM_16BIT
                )
                if (minimo <= 0) continue
                val bufferBytes = maxOf(minimo * 2, taxa / 5 * 4)
                val tentativa = AudioRecord.Builder()
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(taxa)
                            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                            .build()
                    )
                    .setBufferSizeInBytes(bufferBytes)
                    .setAudioPlaybackCaptureConfig(captureConfig)
                    .build()
                if (tentativa.state == AudioRecord.STATE_INITIALIZED) {
                    record = tentativa
                    sampleRate = tentativa.sampleRate.coerceIn(8000, 192000)
                    projection = mediaProjection
                    Log.i(TAG, "captura preparada: ${sampleRate} Hz, UID=${Process.myUid()}")
                    return true
                }
                tentativa.release()
            } catch (t: Throwable) {
                Log.w(TAG, "AudioRecord não abriu em $taxa Hz", t)
            }
        }
        return false
    }

    @Synchronized
    fun iniciar(file: File): Boolean {
        val audioRecord = record ?: return false
        if (audioRecord.state != AudioRecord.STATE_INITIALIZED || active.get()) return false
        return try {
            file.parentFile?.mkdirs()
            FileOutputStream(file, false).use { it.write(wavHeader(0)) }
            outputFile = file
            output = BufferedOutputStream(FileOutputStream(file, true), 64 * 1024)
            bytesWritten = 0L
            audioRecord.startRecording()
            if (audioRecord.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                output?.close()
                output = null
                return false
            }
            active.set(true)
            reading = true
            readThread = Thread({ lerAudio(audioRecord) }, "AudioPlaybackCaptureReader").apply { start() }
            true
        } catch (t: Throwable) {
            Log.e(TAG, "falha ao iniciar AudioRecord", t)
            try { output?.close() } catch (_: Throwable) { }
            output = null
            try { audioRecord.stop() } catch (_: Throwable) { }
            false
        }
    }

    private fun lerAudio(audioRecord: AudioRecord) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        val samples = ShortArray(2048)
        val bytes = ByteArray(samples.size * 2)
        try {
            while (reading) {
                val count = audioRecord.read(samples, 0, samples.size, AudioRecord.READ_BLOCKING)
                if (count > 0) {
                    var p = 0
                    for (i in 0 until count) {
                        val value = samples[i].toInt()
                        bytes[p++] = (value and 0xFF).toByte()
                        bytes[p++] = ((value ushr 8) and 0xFF).toByte()
                    }
                    output?.write(bytes, 0, p)
                    bytesWritten += p
                } else if (count < 0) {
                    Log.w(TAG, "AudioRecord.read retornou $count")
                    break
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "falha lendo áudio capturado", t)
        } finally {
            active.set(false)
            try { output?.flush() } catch (t: Throwable) { Log.w(TAG, "falha ao descarregar o WAV", t) }
            try { output?.close() } catch (t: Throwable) { Log.w(TAG, "falha ao fechar o WAV", t) }
            output = null
        }
    }

    @Synchronized
    fun parar(): Boolean {
        val audioRecord = record
        reading = false
        if (active.get() && audioRecord != null) {
            try { audioRecord.stop() } catch (t: Throwable) { Log.w(TAG, "falha ao parar AudioRecord", t) }
        }
        try {
            readThread?.join(3000)
            if (readThread?.isAlive == true) {
                Log.w(TAG, "AudioRecord não parou no prazo; liberando o track")
                liberarAudioRecord()
                readThread?.join(1000)
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        readThread = null

        val file = outputFile
        val dataBytes = bytesWritten.coerceAtMost(0xFFFF_FFFFL - 36L).toInt()
        if (file != null && file.exists()) {
            try {
                RandomAccessFile(file, "rw").use { raf ->
                    raf.seek(0)
                    raf.write(wavHeader(dataBytes))
                    raf.setLength(44L + dataBytes)
                }
            } catch (t: Throwable) {
                Log.e(TAG, "falha ao finalizar cabeçalho WAV", t)
            }
        }
        outputFile = null
        return dataBytes > 0 && file?.exists() == true
    }

    @Synchronized
    fun encerrarSessao() {
        parar()
        liberarAudioRecord()
        projection = null
    }

    private fun liberarAudioRecord() {
        try { record?.release() } catch (t: Throwable) { Log.w(TAG, "falha ao liberar AudioRecord", t) }
        record = null
    }

    private fun wavHeader(dataBytes: Int): ByteArray {
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray(StandardCharsets.US_ASCII))
        header.putInt(36 + dataBytes)
        header.put("WAVE".toByteArray(StandardCharsets.US_ASCII))
        header.put("fmt ".toByteArray(StandardCharsets.US_ASCII))
        header.putInt(16)
        header.putShort(1.toShort()) // PCM
        header.putShort(2.toShort()) // estéreo
        header.putInt(sampleRate)
        header.putInt(sampleRate * 4) // 2 canais × 16 bits
        header.putShort(4.toShort())
        header.putShort(16.toShort())
        header.put("data".toByteArray(StandardCharsets.US_ASCII))
        header.putInt(dataBytes)
        return header.array()
    }
}
