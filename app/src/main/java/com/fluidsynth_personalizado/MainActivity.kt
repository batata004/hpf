package com.fluidsynth_personalizado

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.delay

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Estado.iniciar(this)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface(Modifier.fillMaxSize()) { Tela() }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        Estado.telaVisivel.value = true
        Estado.atualizarCcCanaisAsync()   // mostra os valores recebidos enquanto a tela estava oculta
    }

    override fun onStop() {
        Estado.telaVisivel.value = false
        super.onStop()
    }
}


@Composable
fun Tela() {
    val ctx = LocalContext.current
    val seletor = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        uris.forEach { Estado.importar(it) }
    }
    val iniciarOverlay = {
        try {
            ContextCompat.startForegroundService(ctx, Intent(ctx, ServicoGravacaoFlutuante::class.java))
        } catch (t: Throwable) {
            Log.e("Tela", "falha ao iniciar botão flutuante", t)
        }
    }
    val storageLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { concedido ->
        if (concedido && Settings.canDrawOverlays(ctx)) {
            iniciarOverlay()
        } else if (!concedido) {
            Toast.makeText(ctx, "Permissão de armazenamento necessária para salvar na pasta Downloads", Toast.LENGTH_SHORT).show()
        }
    }
    val overlayLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (Settings.canDrawOverlays(ctx)) {
            if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P &&
                ContextCompat.checkSelfPermission(ctx, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
            ) {
                storageLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            } else {
                iniciarOverlay()
            }
        }
    }
    fun alternarBotaoFlutuante() {
        if (Gravador.botaoFlutuanteVisivel.value) {
            try {
                ctx.stopService(Intent(ctx, ServicoGravacaoFlutuante::class.java))
            } catch (_: Throwable) {
            }
            return
        }
        if (!Settings.canDrawOverlays(ctx)) {
            Toast.makeText(ctx, "Ative \"Sobrepor a outros apps\" para exibir o botão", Toast.LENGTH_LONG).show()
            try {
                overlayLauncher.launch(
                    Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${ctx.packageName}"))
                )
            } catch (t: Throwable) {
                Log.e("Tela", "falha ao abrir permissão de sobreposição", t)
            }
            return
        }
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) {
            storageLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            return
        }
        iniciarOverlay()
    }
    var fonteParaRemover by remember { mutableStateOf<String?>(null) }

    // O serviço MIDI já avisa quando um CC muda (atualizarCcCanaisAsync): não precisa de polling.
    LaunchedEffect(Unit) { Estado.atualizarCcCanaisAsync() }

    // Estatísticas (CPU, vozes, mensagens MIDI/s): só com a tela visível E o botão "Exibir estatísticas" ligado.
    // Desligado, não há polling nem contagem no nativo.
    val visivel = Estado.telaVisivel.value
    val estatisticas = Estado.estatisticasVisiveis.value
    LaunchedEffect(visivel, estatisticas) {
        if (!visivel || !estatisticas) return@LaunchedEffect
        Estado.iniciarEstatisticas()
        try {
            while (true) {
                Estado.atualizarEstatisticas()
                delay(1000)
            }
        } finally {
            Estado.pararEstatisticas()
        }
    }

    LazyColumn(
        Modifier.statusBarsPadding().navigationBarsPadding().padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        item {
            Text("FluidSynth Personalizado", style = MaterialTheme.typography.headlineSmall)
        }

        item { CartaoMidi() }

        item { CartaoVolume() }

        item {
            CartaoSoundFonts(
                onSolicitarRemocao = { fonteParaRemover = it },
                onImportar = { try { seletor.launch(arrayOf("*/*")) } catch (t: Throwable) { Log.e("Tela", "falha ao abrir seletor de arquivos", t) } }
            )
        }

        item { CartaoEstatisticas() }
        item { CartaoDesempenho() }
        item { CartaoReverb() }
        item {
            Button(
                onClick = { alternarBotaoFlutuante() },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    if (Gravador.botaoFlutuanteVisivel.value) "Ocultar botão de gravação"
                    else "Exibir botão de gravação"
                )
            }
        }
        itemsIndexed(Estado.canais) { i, c ->
            CartaoCanal(i, c)
        }
    }

    fonteParaRemover?.let { nome ->
        AlertDialog(
            onDismissRequest = { fonteParaRemover = null },
            title = { Text("Remover SoundFont") },
            text = { Text("Deseja remover \"$nome\"? Os canais que usam este SoundFont manterão o nome do instrumento com um alerta (⚠) até você importar um SoundFont que tenha o mesmo instrumento.") },
            confirmButton = {
                TextButton(onClick = {
                    Estado.removerFonte(nome)
                    fonteParaRemover = null
                }) { Text("Remover", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { fonteParaRemover = null }) { Text("Cancelar") }
            }
        )
    }
}
