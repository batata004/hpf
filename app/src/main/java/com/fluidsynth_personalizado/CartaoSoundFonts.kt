package com.fluidsynth_personalizado

import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex

@Composable
fun CartaoSoundFonts(onSolicitarRemocao: (String) -> Unit, onImportar: () -> Unit) {
    var arrastandoNome by remember { mutableStateOf<String?>(null) }
    var deslocamentoY by remember { mutableStateOf(0f) }
    val alturas = remember { mutableStateMapOf<String, Float>() }

    fun aoMover(nome: String, deltaY: Float) {
        deslocamentoY += deltaY
        var atual = Estado.fontes.indexOf(nome)
        while (atual >= 0) {
            if (deslocamentoY > 0f && atual < Estado.fontes.lastIndex) {
                val prox = Estado.fontes[atual + 1]
                val altProx = alturas[prox] ?: 120f
                if (deslocamentoY > altProx * 0.5f) {
                    Estado.moverFonte(atual, atual + 1)
                    deslocamentoY -= altProx
                    atual++
                } else break
            } else if (deslocamentoY < 0f && atual > 0) {
                val ant = Estado.fontes[atual - 1]
                val altAnt = alturas[ant] ?: 120f
                if (-deslocamentoY > altAnt * 0.5f) {
                    Estado.moverFonte(atual, atual - 1)
                    deslocamentoY += altAnt
                    atual--
                } else break
            } else break
        }
    }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "SoundFonts importados (${Estado.fontes.size})",
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.titleSmall
                )
                if (Estado.fontes.size > 1) {
                    Text(
                        "Arraste ⋮⋮ para ordenar",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            if (Estado.fontes.isEmpty()) {
                Text(
                    "Nenhum SoundFont carregado.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                Estado.fontes.forEach { nome ->
                    key(nome) {
                        val qtdPresets = Estado.presets[nome]?.size ?: 0
                        val arrastando = arrastandoNome == nome
                        Surface(
                            color = if (arrastando) MaterialTheme.colorScheme.surfaceVariant
                            else MaterialTheme.colorScheme.surface,
                            tonalElevation = if (arrastando) 6.dp else 0.dp,
                            shadowElevation = if (arrastando) 6.dp else 0.dp,
                            shape = MaterialTheme.shapes.small,
                            modifier = Modifier
                                .fillMaxWidth()
                                .onSizeChanged { alturas[nome] = it.height.toFloat() }
                                .zIndex(if (arrastando) 1f else 0f)
                                .graphicsLayer { translationY = if (arrastando) deslocamentoY else 0f }
                                .pointerInput(nome) {
                                    detectDragGesturesAfterLongPress(
                                        onDragStart = {
                                            arrastandoNome = nome
                                            deslocamentoY = 0f
                                        },
                                        onDrag = { change, dragAmount ->
                                            change.consume()
                                            aoMover(nome, dragAmount.y)
                                        },
                                        onDragEnd = {
                                            arrastandoNome = null
                                            deslocamentoY = 0f
                                        },
                                        onDragCancel = {
                                            arrastandoNome = null
                                            deslocamentoY = 0f
                                        }
                                    )
                                }
                        ) {
                            Row(
                                Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Box(
                                    Modifier
                                        .size(width = 32.dp, height = 40.dp)
                                        .pointerInput(nome) {
                                            detectDragGestures(
                                                onDragStart = {
                                                    arrastandoNome = nome
                                                    deslocamentoY = 0f
                                                },
                                                onDrag = { change, dragAmount ->
                                                    change.consume()
                                                    aoMover(nome, dragAmount.y)
                                                },
                                                onDragEnd = {
                                                    arrastandoNome = null
                                                    deslocamentoY = 0f
                                                },
                                                onDragCancel = {
                                                    arrastandoNome = null
                                                    deslocamentoY = 0f
                                                }
                                            )
                                        },
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        "⋮⋮",
                                        style = MaterialTheme.typography.titleMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        nome,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        style = MaterialTheme.typography.bodyMedium
                                    )
                                    Text(
                                        "$qtdPresets instrumentos",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                TextButton(onClick = { onSolicitarRemocao(nome) }) {
                                    Text("Remover", color = MaterialTheme.colorScheme.error)
                                }
                            }
                        }
                    }
                }
            }
            if (Estado.avisoFontes.value.isNotEmpty()) {
                Text(
                    Estado.avisoFontes.value,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }
            if (Estado.ocupado.value) LinearProgressIndicator(Modifier.fillMaxWidth())
            Button(onClick = onImportar) { Text("Importar SoundFont") }
        }
    }
}
