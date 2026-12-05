package com.fluidsynth_personalizado

import android.Manifest
import android.app.Activity
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.content.Intent
import android.content.pm.PackageManager
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat

/** Inicia o diálogo obrigatório do Android sem acrescentar uma tela própria ao fluxo. */
class CaptureConsentActivity : ComponentActivity() {
    private val permissionAudio = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) pedirConsentimentoProjecao() else falhar("Permissão de áudio negada")
    }

    private val consentimentoProjecao = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val data = result.data
        if (result.resultCode != Activity.RESULT_OK || data == null) {
            falhar("Permissão para capturar o áudio negada")
            return@registerForActivityResult
        }

        try {
            val serviceIntent = Intent(this, ServicoCapturaAudio::class.java)
                .setAction(ServicoCapturaAudio.ACTION_INICIAR)
                .putExtra(ServicoCapturaAudio.EXTRA_RESULTADO, result.resultCode)
                .putExtra(ServicoCapturaAudio.EXTRA_DADOS, data)
            ContextCompat.startForegroundService(this, serviceIntent)
            finish()
        } catch (t: Throwable) {
            android.util.Log.e("CaptureConsent", "não foi possível iniciar a sessão de captura", t)
            falhar("Não foi possível iniciar a captura de áudio")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            falhar("Captura de áudio do Android exige Android 10 ou superior")
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            pedirConsentimentoProjecao()
        } else {
            permissionAudio.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    private fun pedirConsentimentoProjecao() {
        try {
            val manager = getSystemService(MediaProjectionManager::class.java)
            consentimentoProjecao.launch(manager.createScreenCaptureIntent())
        } catch (t: Throwable) {
            android.util.Log.e("CaptureConsent", "falha ao abrir consentimento de captura", t)
            falhar("Não foi possível abrir a autorização de captura do Android")
        }
    }

    private fun falhar(mensagem: String) {
        Gravador.autorizacaoFalhou(this, mensagem)
        finish()
    }
}
