package com.fluidsynth_personalizado

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.ServiceCompat
import kotlin.math.abs

class ServicoGravacaoFlutuante : Service() {

    companion object {
        @Volatile
        private var instancia: ServicoGravacaoFlutuante? = null

        fun mostrarAviso(msg: String, audioUri: Uri? = null): Boolean {
            val s = instancia ?: return false
            s.exibirAvisoOverlay(msg, audioUri)
            return true
        }

        fun atualizarEstadoGravacao(ativo: Boolean) {
            val s = instancia ?: return
            s.handler.post {
                if (!s::root.isInitialized) return@post
                s.gravandoLocal = ativo
                s.descartando = false
                s.atualizarVisual()
            }
        }
    }

    private lateinit var wm: WindowManager
    private lateinit var params: WindowManager.LayoutParams
    private lateinit var root: LinearLayout
    private lateinit var btnPrincipal: TextView
    private lateinit var iconeStop: View
    private lateinit var btnFechar: TextView
    private var avisoView: TextView? = null

    private val handler = Handler(Looper.getMainLooper())
    private val removerAvisoRunnable = Runnable { removerAviso() }
    private var gravandoLocal = false
    private var descartando = false
    private var arrastou = false

    private var downRawX = 0f
    private var downRawY = 0f
    private var startX = 0
    private var startY = 0
    private var posNormalX = 0
    private var posNormalY = 0
    private var tamanhoNormal = 0
    private var tamanhoDobrado = 0
    private var touchSlop = 12

    private val descarteRunnable = Runnable {
        if (gravandoLocal && !arrastou) {
            descartando = true
            vibrarCurto(70L)
            atualizarVisual()
        }
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        // Serviço iniciado com startForegroundService precisa chamar startForeground logo, mesmo que vá se
        // encerrar em seguida; senão o Android derruba o app ("did not then call startForeground").
        try {
            iniciarPrimeiroPlano()
        } catch (_: Throwable) {
        }

        if (!Settings.canDrawOverlays(this)) {
            Gravador.botaoFlutuanteVisivel.value = false
            stopSelf()
            return
        }

        wm = getSystemService(WindowManager::class.java)
        touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        gravandoLocal = Gravador.gravando.value

        criarInterface()
        instancia = this
        Gravador.botaoFlutuanteVisivel.value = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!Settings.canDrawOverlays(this)) {
            Gravador.botaoFlutuanteVisivel.value = false
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    private fun iniciarPrimeiroPlano() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel("sf", "Sintetizador", NotificationManager.IMPORTANCE_LOW)
        )
        val n = Notification.Builder(this, "sf")
            .setContentTitle("FluidSynth Personalizado")
            .setContentText("Botão flutuante de gravação ativo")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .build()
        ServiceCompat.startForeground(this, 2, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun criarInterface() {
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }

        tamanhoNormal = dp(64)
        tamanhoDobrado = tamanhoNormal * 2
        val framePrincipal = FrameLayout(this)

        btnPrincipal = TextView(this).apply {
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            elevation = dp(6).toFloat()
        }
        framePrincipal.addView(btnPrincipal, FrameLayout.LayoutParams(tamanhoNormal, tamanhoNormal))

        val tamanhoQuadrado = dp(22)
        iconeStop = View(this).apply {
            elevation = dp(7).toFloat()
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(3).toFloat()
                setColor(Color.WHITE)
            }
            visibility = View.GONE
        }
        framePrincipal.addView(
            iconeStop,
            FrameLayout.LayoutParams(tamanhoQuadrado, tamanhoQuadrado, Gravity.CENTER)
        )

        root.addView(
            framePrincipal,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        val tamanhoFechar = dp(26)
        btnFechar = TextView(this).apply {
            text = "✕"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            elevation = dp(4).toFloat()
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.argb(220, 40, 40, 40))
                setStroke(dp(1), Color.WHITE)
            }
            setOnClickListener {
                Gravador.botaoFlutuanteVisivel.value = false
                stopSelf()
            }
        }
        val lpFechar = LinearLayout.LayoutParams(tamanhoFechar, tamanhoFechar).apply {
            topMargin = dp(6)
        }
        root.addView(btnFechar, lpFechar)

        val touchListener = View.OnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = ev.rawX
                    downRawY = ev.rawY
                    startX = params.x
                    startY = params.y
                    posNormalX = params.x
                    posNormalY = params.y
                    arrastou = false
                    descartando = false
                    handler.removeCallbacks(descarteRunnable)
                    if (gravandoLocal) {
                        handler.postDelayed(descarteRunnable, 1000L)
                    }
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (descartando) return@OnTouchListener true
                    val dx = (ev.rawX - downRawX).toInt()
                    val dy = (ev.rawY - downRawY).toInt()
                    if (!arrastou && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        arrastou = true
                        handler.removeCallbacks(descarteRunnable)
                    }
                    if (arrastou) {
                        params.x = startX + dx
                        params.y = startY + dy
                        posNormalX = params.x
                        posNormalY = params.y
                        try {
                            wm.updateViewLayout(root, params)
                        } catch (_: Throwable) {
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    handler.removeCallbacks(descarteRunnable)
                    if (!Gravador.ocupado.value) {
                        if (gravandoLocal) {
                            if (descartando) {
                                val soltouDentro = pontoDentroDoBotao(ev.rawX, ev.rawY)
                                descartando = false
                                if (soltouDentro) {
                                    gravandoLocal = false
                                    atualizarVisual()
                                    Gravador.parar(this@ServicoGravacaoFlutuante, descartar = true)
                                } else {
                                    // Soltou fora do botão: desfaz o cancelamento e continua gravando normalmente
                                    atualizarVisual()
                                }
                            } else if (!arrastou) {
                                gravandoLocal = false
                                atualizarVisual()
                                Gravador.parar(this@ServicoGravacaoFlutuante, descartar = false)
                            }
                        } else if (!arrastou) {
                            gravandoLocal = true
                            atualizarVisual()
                            Gravador.iniciar(this@ServicoGravacaoFlutuante)
                        }
                    } else {
                        descartando = false
                        atualizarVisual()
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    handler.removeCallbacks(descarteRunnable)
                    descartando = false
                    atualizarVisual()
                    true
                }
                else -> false
            }
        }

        btnPrincipal.setOnTouchListener(touchListener)

        params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(16)
            y = dp(120)
        }
        posNormalX = params.x
        posNormalY = params.y

        atualizarVisual()
        try {
            wm.addView(root, params)
        } catch (_: Throwable) {
            Gravador.botaoFlutuanteVisivel.value = false
            stopSelf()
        }
    }

    private fun pontoDentroDoBotao(rawX: Float, rawY: Float): Boolean {
        if (!::btnPrincipal.isInitialized) return false
        val loc = IntArray(2)
        btnPrincipal.getLocationOnScreen(loc)
        val w = btnPrincipal.width.toFloat()
        val h = btnPrincipal.height.toFloat()
        if (w <= 0f || h <= 0f) return false
        val cx = loc[0] + w / 2f
        val cy = loc[1] + h / 2f
        val r = minOf(w, h) / 2f
        val dx = rawX - cx
        val dy = rawY - cy
        return (dx * dx + dy * dy) <= (r * r)
    }

    private fun atualizarVisual() {
        if (!::btnPrincipal.isInitialized) return
        val tamanhoDesejado = if (gravandoLocal && descartando) tamanhoDobrado else tamanhoNormal
        val lp = btnPrincipal.layoutParams
        if (lp != null && (lp.width != tamanhoDesejado || lp.height != tamanhoDesejado)) {
            lp.width = tamanhoDesejado
            lp.height = tamanhoDesejado
            btnPrincipal.layoutParams = lp
            if (::params.isInitialized) {
                val offset = (tamanhoDobrado - tamanhoNormal) / 2
                if (gravandoLocal && descartando) {
                    params.x = posNormalX - offset
                    params.y = posNormalY - offset
                } else {
                    params.x = posNormalX
                    params.y = posNormalY
                }
                if (root.isAttachedToWindow) {
                    try {
                        wm.updateViewLayout(root, params)
                    } catch (_: Throwable) {
                    }
                }
            }
        }
        if (!gravandoLocal) {
            btnPrincipal.text = "REC"
            btnPrincipal.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            btnPrincipal.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.rgb(211, 47, 47))
                setStroke(dp(2), Color.WHITE)
            }
            if (::iconeStop.isInitialized) iconeStop.visibility = View.GONE
            if (::btnFechar.isInitialized) btnFechar.visibility = View.VISIBLE
        } else if (descartando) {
            btnPrincipal.text = "✕"
            btnPrincipal.setTextSize(TypedValue.COMPLEX_UNIT_SP, 44f)
            btnPrincipal.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.rgb(230, 81, 0))
                setStroke(dp(3), Color.WHITE)
            }
            if (::iconeStop.isInitialized) iconeStop.visibility = View.GONE
            if (::btnFechar.isInitialized) btnFechar.visibility = View.GONE
        } else {
            btnPrincipal.text = ""
            btnPrincipal.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.rgb(33, 33, 33))
                setStroke(dp(2), Color.rgb(229, 57, 53))
            }
            if (::iconeStop.isInitialized) iconeStop.visibility = View.VISIBLE
            if (::btnFechar.isInitialized) btnFechar.visibility = View.GONE
        }
    }

    private fun vibrarCurto(duracaoMs: Long) {
        try {
            val vib = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                getSystemService(VibratorManager::class.java)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Vibrator::class.java)
            }
            if (vib != null && vib.hasVibrator()) {
                vib.vibrate(VibrationEffect.createOneShot(duracaoMs, VibrationEffect.DEFAULT_AMPLITUDE))
            }
        } catch (_: Throwable) {
        }
    }

    private fun exibirAvisoOverlay(msg: String, audioUri: Uri?) {
        handler.post {
            if (!::wm.isInitialized) return@post
            removerAviso()
            val tv = TextView(this).apply {
                text = msg
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setPadding(dp(18), dp(10), dp(18), dp(10))
                elevation = dp(6).toFloat()
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(24).toFloat()
                    setColor(Color.argb(235, 30, 30, 30))
                    setStroke(dp(1), Color.argb(120, 255, 255, 255))
                }
                if (audioUri != null) {
                    isClickable = true
                    setOnClickListener {
                        try {
                            val intent = Intent(Intent.ACTION_VIEW).apply {
                                setDataAndType(audioUri, "audio/wav")
                                clipData = ClipData.newRawUri("Gravação", audioUri)
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }
                            startActivity(Intent.createChooser(intent, "Abrir gravação").apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            })
                            removerAviso()
                        } catch (t: Throwable) {
                            Log.e("Gravacao", "Não foi possível abrir o arquivo WAV", t)
                            Toast.makeText(this@ServicoGravacaoFlutuante, "Não foi possível abrir o WAV. Verifique se há um player instalado.", Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
            val avisoParams = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                y = dp(72)
            }
            try {
                wm.addView(tv, avisoParams)
                avisoView = tv
                handler.postDelayed(removerAvisoRunnable, if (audioUri != null) 5000L else 2600L)
            } catch (_: Throwable) {
            }
        }
    }

    private fun removerAviso() {
        handler.removeCallbacks(removerAvisoRunnable)
        val v = avisoView ?: return
        avisoView = null
        try {
            if (::wm.isInitialized) wm.removeViewImmediate(v)
        } catch (_: Throwable) {
        }
    }

    override fun onDestroy() {
        instancia = null
        handler.removeCallbacks(descarteRunnable)
        removerAviso()
        if (gravandoLocal || Gravador.gravando.value) {
            Gravador.parar(this, descartar = false)
        }
        if (::wm.isInitialized && ::root.isInitialized) {
            try {
                wm.removeViewImmediate(root)
            } catch (_: Throwable) {
            }
        }
        Gravador.botaoFlutuanteVisivel.value = false
        try {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        } catch (_: Throwable) {
        }
        super.onDestroy()
    }
}
