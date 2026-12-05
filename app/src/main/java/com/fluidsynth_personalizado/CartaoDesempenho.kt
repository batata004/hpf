package com.fluidsynth_personalizado

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
fun CartaoDesempenho() {
    var expandido by rememberSaveable { mutableStateOf(false) }
    val bufferEfetivo = Estado.tamanhoBufferEfetivo()
    val latenciaMs = (bufferEfetivo * Estado.qtdBuffers.value * 1000.0) / Estado.taxaEfetiva()

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Desempenho e latência", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                TextButton(onClick = { expandido = !expandido }) {
                    Text(if (expandido) "Ocultar" else "Configurar")
                }
            }

            if (expandido) {
                Text(
                    "Algumas configurações abaixo só tem efeito prático dependendo do driver de áudio selecionado. " +
                        "Por exemplo, quando se utiliza o driver \"Oboe\" o FluidSynth 2.6.3 ignora as configurações " +
                        "\"Tamanho do buffer (period-size)\" e \"Quantidade de buffers (periods)\".",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary
                )

                SeletorOpcoes(
                    titulo = "Polifonia (menor reduz carga da CPU)",
                    opcoes = listOf(32 to "32", 64 to "64", 128 to "128", 256 to "256", 512 to "512", 1024 to "1024"),
                    selecionado = Estado.polifonia.value,
                    aoSelecionar = { Estado.definirPolifonia(it) }
                )

                SeletorOpcoes(
                    titulo = "Driver de áudio",
                    opcoes = listOf("oboe" to "Oboe (AAudio)", "opensles" to "OpenSL ES", "audiotrack" to "AudioTrack"),
                    selecionado = Estado.driverAudio.value,
                    aoSelecionar = { Estado.definirDriverAudio(it) }
                )

                if (Estado.driverAudio.value == "oboe") {
                    SeletorOpcoes(
                        titulo = "Modo Oboe",
                        opcoes = listOf("LowLatency" to "Baixa latência", "None" to "Normal", "PowerSaving" to "Economia"),
                        selecionado = Estado.oboeModoPerf.value,
                        aoSelecionar = { Estado.definirOboeModoPerf(it) }
                    )
                    SeletorOpcoes(
                        titulo = "Compartilhamento Oboe",
                        opcoes = listOf("Exclusive" to "Exclusivo", "Shared" to "Compartilhado"),
                        selecionado = Estado.oboeCompartilhamento.value,
                        aoSelecionar = { Estado.definirOboeCompartilhamento(it) }
                    )
                }

                SeletorOpcoes(
                    titulo = "Interpolação (afeta a qualidade do áudio)",
                    opcoes = listOf(0 to "Nenhuma", 1 to "Linear", 4 to "4ª ordem", 5 to "Sinc médio"),
                    selecionado = Estado.interpolacao.value,
                    aoSelecionar = { Estado.definirInterpolacao(it) }
                )

                SeletorOpcoes(
                    titulo = "Núcleos de CPU (FluidSynth) (maior reduz carga da CPU)",
                    opcoes = listOf(1 to "1", 2 to "2", 4 to "4"),
                    selecionado = Estado.nucleosCpu.value,
                    aoSelecionar = { Estado.definirNucleosCpu(it) }
                )

                SeletorOpcoes(
                    titulo = "Tamanho do buffer (period-size) (menor reduz latência)*",
                    opcoes = listOf(0 to "Auto (${Estado.burstNativo})", 64 to "64", 128 to "128", 192 to "192", 256 to "256", 512 to "512"),
                    selecionado = Estado.tamanhoBuffer.value,
                    aoSelecionar = { Estado.definirTamanhoBuffer(it) }
                )

                SeletorOpcoes(
                    titulo = "Quantidade de buffers (periods) (menor reduz latência)*",
                    opcoes = listOf(2 to "2", 3 to "3", 4 to "4", 8 to "8"),
                    selecionado = Estado.qtdBuffers.value,
                    aoSelecionar = { Estado.definirQtdBuffers(it) }
                )

                SeletorOpcoes(
                    titulo = "Taxa de amostragem (Hz) (maior reduz latência)*",
                    opcoes = listOf(0 to "Auto (${Estado.taxaNativa})", 44100 to "44100", 48000 to "48000"),
                    selecionado = Estado.taxaConfigurada.value,
                    aoSelecionar = { Estado.definirTaxaConfigurada(it) }
                )

                Text(
                    "Buffer teórico: %.1f ms (%d frames × %d buffers @ %d Hz)".format(
                        latenciaMs,
                        bufferEfetivo,
                        Estado.qtdBuffers.value,
                        Estado.taxaEfetiva()
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary
                )

                TextButton(onClick = { Estado.latenciaPadrao() }) {
                    Text("Restaurar padrão baixa latência")
                }
            }
        }
    }
}


@Composable
fun <T> SeletorOpcoes(
    titulo: String,
    opcoes: List<Pair<T, String>>,
    selecionado: T,
    aoSelecionar: (T) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(titulo, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            opcoes.forEach { (valor, rotulo) ->
                val ativo = valor == selecionado
                if (ativo) {
                    Button(
                        onClick = { aoSelecionar(valor) },
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                        modifier = Modifier.heightIn(min = 34.dp)
                    ) {
                        Text(rotulo, style = MaterialTheme.typography.labelMedium)
                    }
                } else {
                    OutlinedButton(
                        onClick = { aoSelecionar(valor) },
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                        modifier = Modifier.heightIn(min = 34.dp)
                    ) {
                        Text(rotulo, style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
        }
    }
}
