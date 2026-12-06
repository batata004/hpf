package com.fluidsynth_personalizado

import java.nio.ByteBuffer

object Native {
    init { System.loadLibrary("sfmixer") }
    external fun init(taxa: Int, polifonia: Int, nucleosCpu: Int, interpolacao: Int): Boolean
    external fun reiniciarSynth(taxa: Int, polifonia: Int, nucleosCpu: Int, interpolacao: Int): Boolean
    external fun iniciarAudio(
        driver: String,
        periodSize: Int,
        periods: Int,
        oboePerfMode: String,
        oboeSharingMode: String
    ): String
    external fun pararAudio()
    external fun carregar(caminho: String): Int
    external fun descarregar(id: Int)
    external fun presets(id: Int): Array<String>?         // "banco:prog:nome"; null só se a JNI falhar
    external fun definirCanal(canal: Int, fonte: Int, banco: Int, prog: Int)
    external fun limparCanal(canal: Int)
    external fun ganho(g: Float)
    external fun definirPolifonia(polifonia: Int)
    external fun definirInterpolacao(metodo: Int)
    external fun reverb(ligado: Boolean, sala: Float, amort: Float, larg: Float, nivel: Float)
    external fun cpuLoad(): Double
    external fun vozesAtivas(): Int
    external fun lerCcCanais(volOut: IntArray, revOut: IntArray, cc29Out: IntArray, cc30Out: IntArray, cc31Out: IntArray)
    external fun midi(dados: ByteArray, offset: Int, tamanho: Int): Int
    external fun enviarCc(canal: Int, cc: Int, valor: Int)   // direto no synth, sem passar pelo parser MIDI
    external fun silenciar()                                  // all sounds off nos 16 canais
    external fun definirEstatisticasMidi(ativo: Boolean)      // liga/desliga a contagem de mensagens MIDI
    external fun lerEstatisticasMidi(saida: LongArray)        // [notas, bend, pressão, CC, outras] acumulados
    external fun renderizar(buf: ByteBuffer, frames: Int)
}
