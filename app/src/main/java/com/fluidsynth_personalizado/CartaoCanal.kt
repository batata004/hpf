package com.fluidsynth_personalizado

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

@Composable
fun CartaoCanal(i: Int, c: CfgCanal) {
    var abrirSeletor by remember { mutableStateOf(false) }
    val volume = Estado.canalVolumes[i].intValue
    val reverb = Estado.canalReverbs[i].intValue
    val cc29 = Estado.canalCc29[i].intValue
    val cc30 = Estado.canalCc30[i].intValue
    val cc31 = Estado.canalCc31[i].intValue
    val cc29Texto = if (cc29 >= 0) cc29.toString() else "-"
    val cc30Texto = if (cc30 >= 0) cc30.toString() else "-"
    val cc31Texto = if (cc31 >= 0) cc31.toString() else "-"

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                "Canal ${i + 1}: Vol $volume / Rev $reverb / CC 29 $cc29Texto / CC30 $cc30Texto / CC31 $cc31Texto",
                style = MaterialTheme.typography.titleSmall
            )
            val temNome = c.fonte != null && c.nome.isNotEmpty()
            val ausente = temNome && Estado.canalAusente(c)
            // Carregado: cores invertidas. Ausente (⚠): fundo vermelho pastel e letra branca. Vazio: padrão.
            val texto = when {
                !temNome ->
                    if (Estado.fontes.isEmpty()) "Importe um SoundFont primeiro" else "Escolher instrumento"
                ausente -> "⚠ %03d:%03d  %s  •  %s".format(c.banco, c.prog, c.nome, c.fonte)
                else -> "%03d:%03d  %s  •  %s".format(c.banco, c.prog, c.nome, c.fonte)
            }
            // permite abrir o seletor mesmo sem SoundFonts se houver um canal com alerta (para poder limpá-lo)
            val habilitado = Estado.fontes.isNotEmpty() || temNome
            if (temNome) {
                Button(
                    onClick = { abrirSeletor = true },
                    enabled = habilitado,
                    colors = if (ausente) {
                        ButtonDefaults.buttonColors(containerColor = Color(0xFFB94E4E), contentColor = Color.White)
                    } else {
                        ButtonDefaults.buttonColors()   // primary / onPrimary: cores invertidas
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        texto,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            } else {
                OutlinedButton(
                    onClick = { abrirSeletor = true },
                    enabled = habilitado,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        texto,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }
    }

    if (abrirSeletor) {
        SeletorInstrumentoDialog(
            canalIndex = i,
            atual = c,
            onSelecionar = { fonte, preset ->
                Estado.escolher(i, fonte, preset)
                abrirSeletor = false
            },
            onLimpar = {
                Estado.limparCanal(i)
                abrirSeletor = false
            },
            onFechar = { abrirSeletor = false }
        )
    }
}


private sealed class ItemInstrumento {
    data class CabecalhoFonte(val fonte: String, val quantidade: Int) : ItemInstrumento()
    data class OpcaoPreset(val fonte: String, val preset: Preset) : ItemInstrumento()
}


@Composable
fun SeletorInstrumentoDialog(
    canalIndex: Int,
    atual: CfgCanal,
    onSelecionar: (String, Preset) -> Unit,
    onLimpar: () -> Unit,
    onFechar: () -> Unit
) {
    val itens = remember(Estado.fontes.size, Estado.presets.size) {
        val lista = ArrayList<ItemInstrumento>()
        for (fonte in Estado.fontes) {
            val todos = Estado.presets[fonte].orEmpty()
            if (todos.isNotEmpty()) {
                lista.add(ItemInstrumento.CabecalhoFonte(fonte, todos.size))
                for (p in todos) {
                    lista.add(ItemInstrumento.OpcaoPreset(fonte, p))
                }
            }
        }
        lista
    }

    // Só rola se o instrumento atual existe de fato em um SoundFont importado; senão abre no topo
    val indiceAtual = remember(itens) {
        try {
            if (atual.fonte == null || Estado.canalAusente(atual)) -1
            else itens.indexOfFirst {
                it is ItemInstrumento.OpcaoPreset && it.fonte == atual.fonte &&
                    it.preset.banco == atual.banco && it.preset.prog == atual.prog
            }
        } catch (t: Throwable) {
            -1
        }
    }
    // 2 itens antes do selecionado para dar contexto; o selecionado fica visível sem rolar
    val estadoLista = rememberLazyListState(
        initialFirstVisibleItemIndex = if (indiceAtual > 0) maxOf(0, indiceAtual - 2) else 0
    )

    Dialog(
        onDismissRequest = onFechar,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            shape = MaterialTheme.shapes.large,
            tonalElevation = 6.dp,
            modifier = Modifier.fillMaxWidth(0.92f).fillMaxHeight(0.90f)
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "Canal ${canalIndex + 1} — Instrumentos",
                    style = MaterialTheme.typography.titleMedium
                )
                if (itens.isEmpty()) {
                    Text(
                        "Nenhum instrumento encontrado.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f).padding(vertical = 16.dp)
                    )
                } else {
                    LazyColumn(
                        Modifier.weight(1f),
                        state = estadoLista,
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        items(itens, contentType = { it::class.java }) { item ->
                            when (item) {
                                is ItemInstrumento.CabecalhoFonte -> {
                                    Surface(
                                        color = MaterialTheme.colorScheme.secondaryContainer,
                                        shape = MaterialTheme.shapes.small,
                                        modifier = Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 2.dp)
                                    ) {
                                        Text(
                                            "${item.fonte} (${item.quantidade})",
                                            style = MaterialTheme.typography.labelLarge,
                                            fontWeight = FontWeight.Bold,
                                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                                        )
                                    }
                                }
                                is ItemInstrumento.OpcaoPreset -> {
                                    val p = item.preset
                                    val selecionado = atual.fonte == item.fonte &&
                                        atual.banco == p.banco &&
                                        atual.prog == p.prog
                                    Surface(
                                        color = if (selecionado) MaterialTheme.colorScheme.primaryContainer
                                        else MaterialTheme.colorScheme.surface,
                                        shape = MaterialTheme.shapes.small,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable { onSelecionar(item.fonte, p) }
                                    ) {
                                        Text(
                                            "%03d:%03d  %s".format(p.banco, p.prog, p.nome),
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = if (selecionado) FontWeight.SemiBold else FontWeight.Normal,
                                            color = if (selecionado) MaterialTheme.colorScheme.onPrimaryContainer
                                            else MaterialTheme.colorScheme.onSurface,
                                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    if (atual.fonte != null) {
                        TextButton(onClick = onLimpar) { Text("Limpar canal", color = MaterialTheme.colorScheme.error) }
                    } else {
                        Spacer(Modifier.width(1.dp))
                    }
                    TextButton(onClick = onFechar) { Text("Fechar") }
                }
            }
        }
    }
}
