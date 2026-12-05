package com.fluidsynth_personalizado

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

@Composable
fun CartaoMidi() {
    val conectado = Estado.conectado.value
    val escuta = Estado.escutaAtiva.value
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Porta MIDI IN", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                Text(
                    if (escuta) "Escutando" else "Desligada",
                    style = MaterialTheme.typography.bodySmall,
                    color = if (escuta) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.width(8.dp))
                Switch(escuta, { Estado.definirEscuta(it) })
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                val corPonto = when {
                    !escuta -> Color(0xFF9E9E9E)
                    conectado -> Color(0xFF81C784)
                    else -> Color(0xFFE57373)
                }
                Box(
                    Modifier
                        .size(14.dp)
                        .clip(CircleShape)
                        .background(corPonto)
                )
                Text(
                    when {
                        !escuta -> "Escuta desligada — tudo que chegar na porta é ignorado e o áudio fica parado"
                        conectado -> "App MIDI conectado — recebendo comandos"
                        else -> "Porta MIDI IN \"FluidSynth Personalizado\" ativa — aguardando um app se conectar"
                    },
                    Modifier.weight(1f)
                )
            }
            if (Estado.erroSynth.value) {
                Text(
                    "Falha ao iniciar o sintetizador — sem som até uma nova tentativa.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
                Button(onClick = { Estado.tentarNovamenteSynth() }) { Text("Tentar novamente") }
            }
            if (Estado.statusAudio.value.isNotEmpty()) {
                Text(
                    "Áudio ativo: ${Estado.statusAudio.value}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary
                )
            }
        }
    }
}


@Composable
fun CartaoEstatisticas() {
    val estatisticas = Estado.estatisticasVisiveis.value
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Exibir estatísticas", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                Switch(estatisticas, { Estado.estatisticasVisiveis.value = it })
            }
            if (estatisticas) {
                Text(Estado.diagnostico.value.ifEmpty { "CPU: medindo…" }, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                Text(Estado.estatisticaMidi.value.ifEmpty { "MIDI: medindo…" }, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
            }
        }
    }
}


@Composable
fun CartaoVolume() {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp)) {
            Text("Volume geral: %.2f".format(Estado.ganho.value), style = MaterialTheme.typography.titleSmall)
            Slider(
                Estado.ganho.value,
                { Estado.definirGanho(it) },
                valueRange = 0f..1f
            )
        }
    }
}


@Composable
fun CartaoReverb() {
    var expandido by rememberSaveable { mutableStateOf(false) }   // inicia recolhido
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "Reverb global",
                    Modifier.weight(1f).padding(vertical = 8.dp),
                    style = MaterialTheme.typography.titleSmall
                )
                TextButton(onClick = { expandido = !expandido }) {
                    Text(if (expandido) "Ocultar" else "Configurar")
                }
                Switch(Estado.reverbLigado.value, { Estado.reverbLigado.value = it; Estado.aplicarReverbGlobal() })
            }
            if (expandido) {
                Ajuste("Tamanho da sala", Estado.reverbSala, 0f..1.2f) { Estado.aplicarReverbGlobal() }
                Ajuste("Amortecimento", Estado.reverbAmort, 0f..1f) { Estado.aplicarReverbGlobal() }
                Ajuste("Intensidade de estéreo", Estado.reverbLarg, 0f..100f, 1) { Estado.aplicarReverbGlobal() }
                Ajuste("Nível", Estado.reverbNivel, 0f..1f) { Estado.aplicarReverbGlobal() }
                Ajuste("Enviar CC 91 para todos os canais", Estado.reverbEnvio, 0f..127f, 0) { Estado.aplicarReverbEnvio() }
                TextButton(onClick = { Estado.reverbPadrao() }) { Text("Restaurar padrão") }
            }
        }
    }
}


@Composable
fun Ajuste(
    nome: String,
    estado: MutableState<Float>,
    faixa: ClosedFloatingPointRange<Float>,
    casas: Int = 2,
    aoAlterar: () -> Unit
) {
    Text("$nome: " + "%.${casas}f".format(estado.value))
    Slider(
        estado.value, { estado.value = it; aoAlterar() },
        valueRange = faixa, enabled = Estado.reverbLigado.value   // reverb não é gravado em disco: volta ao padrão a cada abertura
    )
}
