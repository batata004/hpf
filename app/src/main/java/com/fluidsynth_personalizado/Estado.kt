package com.fluidsynth_personalizado

import android.content.Context
import android.media.AudioManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.OpenableColumns
import android.util.Log
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

data class Preset(val banco: Int, val prog: Int, val nome: String)

data class CfgCanal(val fonte: String? = null, val banco: Int = 0, val prog: Int = 0, val nome: String = "")

// Lista de presets de um SoundFont guardada em disco: dispensa carregar o .sf2 só para listar instrumentos
private class EntradaCache(val tamanho: Long, val modificado: Long, val presets: List<Preset>)

object Estado {
    private const val TAG = "Estado"

    val fontes = mutableStateListOf<String>()
    val canais = mutableStateListOf<CfgCanal>().apply { repeat(16) { add(CfgCanal()) } }

    // Um estado por canal: mudar o volume do canal 3 não recompõe os cartões dos outros 15
    val canalVolumes = Array(16) { mutableIntStateOf(127) }
    val canalReverbs = Array(16) { mutableIntStateOf(0) }
    val canalCc29 = Array(16) { mutableIntStateOf(-1) }
    val canalCc30 = Array(16) { mutableIntStateOf(-1) }
    val canalCc31 = Array(16) { mutableIntStateOf(-1) }

    val presets = mutableStateMapOf<String, List<Preset>>()
    val conectado = mutableStateOf(false)   // algum app está com a porta MIDI aberta
    val ocupado = mutableStateOf(false)
    val ganho = mutableStateOf(0.3f)
    val statusAudio = mutableStateOf("")
    val diagnostico = mutableStateOf("")     // "CPU x% • n vozes", atualizado 1x/s só com a tela visível
    val telaVisivel = mutableStateOf(false)
    val erroSynth = mutableStateOf(false)    // true se o sintetizador não pôde ser criado (a tela oferece "Tentar novamente")
    val avisoFontes = mutableStateOf("")     // último problema ao importar um SoundFont (vazio = nenhum)
    val estatisticasVisiveis = mutableStateOf(false)   // botão "Exibir estatísticas" (sempre começa desligado)
    val estatisticaMidi = mutableStateOf("")           // "MIDI: x msg/s (...)", só enquanto as estatísticas estão ligadas

    // Escuta da porta MIDI IN: sempre começa ligada (não é gravada). Desligada, a porta continua anunciada para os
    // outros apps, mas tudo que chega é ignorado e o áudio fica parado (libera CPU e o dispositivo de áudio).
    val escutaAtiva = mutableStateOf(true)
    @Volatile var escutaPermitida = true   // lida pela thread MIDI sem tocar no estado do Compose
        private set
    val listaPronta = mutableStateOf(false)  // true depois da primeira leitura da lista de SoundFonts (evita alerta falso ao abrir)

    /**
     * Canal com instrumento atribuído cujo SoundFont não existe mais (ou não tem mais aquele banco/preset).
     * O nome continua guardado para ser religado automaticamente quando um SoundFont compatível for importado.
     */
    fun canalAusente(c: CfgCanal): Boolean {
        val f = c.fonte ?: return false
        if (c.nome.isEmpty() || !listaPronta.value) return false
        val l = presets[f] ?: return true
        return l.none { it.banco == c.banco && it.prog == c.prog }
    }

    // Reverb global (padrões do FluidSynth). Envio = CC 91 aplicado nos 16 canais.
    val reverbLigado = mutableStateOf(true)
    // Valores iniciais: o app sempre abre com eles (os sliders do reverb não são restaurados do disco)
    const val REVERB_SALA_PADRAO = 0.8f
    const val REVERB_AMORT_PADRAO = 0f
    const val REVERB_LARG_PADRAO = 0f
    const val REVERB_NIVEL_PADRAO = 0.2f
    val reverbSala = mutableStateOf(REVERB_SALA_PADRAO)      // 0.0 .. 1.2
    val reverbAmort = mutableStateOf(REVERB_AMORT_PADRAO)    // 0.0 .. 1.0
    val reverbLarg = mutableStateOf(REVERB_LARG_PADRAO)      // 0.0 .. 100.0 (intensidade de estéreo)
    val reverbNivel = mutableStateOf(REVERB_NIVEL_PADRAO)    // 0.0 .. 1.0
    val reverbEnvio = mutableStateOf(0f)       // 0 .. 127 (sempre inicia em 0 ao abrir o app)

    // Parâmetros de desempenho e latência. O app SEMPRE abre com os padrões abaixo (os mesmos do botão
    // "Restaurar padrão baixa latência"): nada disto é gravado em disco.
    private const val POLIFONIA_PADRAO = 256
    private const val DRIVER_PADRAO = "oboe"
    private const val OBOE_PERF_PADRAO = "LowLatency"
    private const val OBOE_COMPART_PADRAO = "Exclusive"
    private const val BUFFER_PADRAO = 0
    private const val PERIODOS_PADRAO = 2
    private const val INTERPOLACAO_PADRAO = 4
    private const val NUCLEOS_PADRAO = 1
    private const val TAXA_PADRAO = 0

    val polifonia = mutableStateOf(POLIFONIA_PADRAO)
    val driverAudio = mutableStateOf(DRIVER_PADRAO)                  // "oboe", "opensles", "audiotrack"
    val oboeModoPerf = mutableStateOf(OBOE_PERF_PADRAO)              // "LowLatency", "None", "PowerSaving"
    val oboeCompartilhamento = mutableStateOf(OBOE_COMPART_PADRAO)   // "Exclusive", "Shared"
    val tamanhoBuffer = mutableStateOf(BUFFER_PADRAO)                // 0=Auto (burst nativo), ou 64, 128, 192, 256, 512
    val qtdBuffers = mutableStateOf(PERIODOS_PADRAO)                 // períodos: 2, 3, 4, 8
    val interpolacao = mutableStateOf(INTERPOLACAO_PADRAO)           // 0=Nenhuma, 1=Linear, 4=4ª ordem, 5=Sinc médio
    val nucleosCpu = mutableStateOf(NUCLEOS_PADRAO)                  // 1, 2, 4
    val taxaConfigurada = mutableStateOf(TAXA_PADRAO)                // 0=Auto (nativa), 44100, 48000

    private val ids = ConcurrentHashMap<String, Int>()     // só dos SoundFonts realmente carregados na RAM
    private val executor = Executors.newSingleThreadExecutor()      // motor de áudio + carga de arquivos
    private val executorCtl = Executors.newSingleThreadExecutor()   // controles leves (volume, reverb), nunca fica preso atrás de carga
    private val mainHandler = Handler(Looper.getMainLooper())
    private val tarefasOcupadas = AtomicInteger(0)
    private val ccPendente = AtomicBoolean(false)
    private val reverbPendente = AtomicBoolean(false)
    private val envioPendente = AtomicBoolean(false)

    // Só é acessado pela thread do `executor`
    private var cacheMem: HashMap<String, EntradaCache>? = null

    private lateinit var ctx: Context
    @Volatile private var iniciado = false
    var taxaNativa = 48000
        private set
    var burstNativo = 128
        private set

    fun taxaEfetiva(): Int = if (taxaConfigurada.value > 0) taxaConfigurada.value else taxaNativa
    fun tamanhoBufferEfetivo(): Int = if (tamanhoBuffer.value > 0) tamanhoBuffer.value else burstNativo

    private val prefs get() = ctx.getSharedPreferences("sfmixer", Context.MODE_PRIVATE)
    private fun pastaReal(): File = File(ctx.filesDir, "soundfonts").apply { mkdirs() }

    private fun noPrincipal(bloco: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) bloco()
        else mainHandler.post(bloco)
    }

    // Exceção solta em thread de executor derruba o processo inteiro (e o áudio junto): sempre protegido
    private fun seguro(bloco: () -> Unit) {
        try {
            bloco()
        } catch (t: Throwable) {
            Log.e(TAG, "falha em tarefa em segundo plano", t)
        }
    }

    private fun comOcupado(bloco: () -> Unit) {
        if (tarefasOcupadas.incrementAndGet() == 1) noPrincipal { ocupado.value = true }
        executor.execute {
            try {
                seguro(bloco)
            } finally {
                if (tarefasOcupadas.decrementAndGet() == 0) noPrincipal { ocupado.value = false }
            }
        }
    }

    fun agendarNoMotor(bloco: () -> Unit) {
        executor.execute { seguro(bloco) }
    }

    private fun agendarControle(bloco: () -> Unit) {
        executorCtl.execute { seguro(bloco) }
    }

    fun definirStatusAudio(s: String) {
        noPrincipal { statusAudio.value = s }
    }

    // O callback do serviço MIDI pode chegar numa thread do Binder: o estado do Compose só muda na principal
    fun definirConectado(v: Boolean) {
        noPrincipal { if (conectado.value != v) conectado.value = v }
    }

    // ---------- Escuta da porta MIDI IN ----------

    fun definirEscuta(ativa: Boolean) {
        if (escutaPermitida == ativa) return
        escutaPermitida = ativa
        noPrincipal { escutaAtiva.value = ativa }
        if (ativa) {
            // Só liga o áudio se algum app está com a porta aberta (o serviço MIDI existe);
            // senão ele liga quando o serviço nascer.
            if (ServicoMidiVirtual.ativo) Motor.iniciar()
        } else {
            Motor.parar()   // silencia as notas e libera o dispositivo de áudio
        }
    }

    // ---------- Estatísticas (CPU, vozes, mensagens MIDI por segundo) ----------
    // Só rodam com a tela visível E o botão "Exibir estatísticas" ligado. Desligado, não há polling e a contagem
    // no nativo fica parada.

    private class AmostraMidi(val instante: Long, val contagem: LongArray)
    private val amostrasMidi = ArrayDeque<AmostraMidi>()   // só a thread principal mexe

    fun iniciarEstatisticas() {
        amostrasMidi.clear()
        try {
            Native.definirEstatisticasMidi(true)
        } catch (t: Throwable) {
            Log.w(TAG, "não foi possível ligar a contagem de mensagens MIDI", t)
        }
    }

    fun pararEstatisticas() {
        try {
            Native.definirEstatisticasMidi(false)
        } catch (t: Throwable) {
            Log.w(TAG, "não foi possível desligar a contagem de mensagens MIDI", t)
        }
        amostrasMidi.clear()
        diagnostico.value = ""
        estatisticaMidi.value = ""
    }

    // Chamada 1x por segundo pela tela (thread principal). Média móvel das mensagens dos últimos ~3 s.
    fun atualizarEstatisticas() {
        try {
            diagnostico.value =
                if (statusAudio.value.isNotEmpty())
                    "CPU %.0f%% • %d vozes".format(Native.cpuLoad(), Native.vozesAtivas())
                else "Áudio parado"

            val agora = SystemClock.elapsedRealtime()
            val atual = LongArray(5)
            Native.lerEstatisticasMidi(atual)
            amostrasMidi.addLast(AmostraMidi(agora, atual))
            while (amostrasMidi.size > 1 && agora - amostrasMidi.first().instante > 3500L) amostrasMidi.removeFirst()
            val base = amostrasMidi.first()
            val dt = agora - base.instante
            if (dt < 900L) {
                estatisticaMidi.value = ""
                return
            }
            val taxas = DoubleArray(5) { (atual[it] - base.contagem[it]) * 1000.0 / dt }
            val total = taxas.sum()
            var texto = "MIDI: %.0f msg/s (notas %.0f • bend %.0f • pressão %.0f • CC %.0f".format(
                total, taxas[0], taxas[1], taxas[2], taxas[3]
            )
            if (taxas[4] >= 0.5) texto += " • outras %.0f".format(taxas[4])
            estatisticaMidi.value = "$texto) — média dos últimos 3 s"
        } catch (t: Throwable) {
            Log.w(TAG, "falha ao atualizar as estatísticas", t)
        }
    }

    fun iniciar(c: Context) {
        synchronized(this) {
            if (iniciado) return
            iniciado = true
            ctx = c.applicationContext
            try {
                val am = ctx.getSystemService(AudioManager::class.java)
                taxaNativa = am?.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)?.toIntOrNull()
                    ?.takeIf { it in 8000..192000 } ?: 48000
                burstNativo = (am?.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)?.toIntOrNull() ?: 128)
                    .coerceIn(64, 512)
            } catch (t: Throwable) {
                Log.e(TAG, "falha ao ler as propriedades de áudio do aparelho, usando padrões", t)
            }
            // Sem isso, uma preferência corrompida impediria o sintetizador de iniciar (silêncio até reiniciar o app)
            try {
                restaurar()
            } catch (t: Throwable) {
                Log.e(TAG, "falha ao restaurar configurações, usando padrões", t)
            }
        }
        comOcupado {
            if (criarSynthComRecuperacao(reiniciar = false)) configurarSynth()
        }
    }

    private fun chamarNativo(bloco: () -> Boolean): Boolean =
        try {
            bloco()
        } catch (t: Throwable) {
            Log.e(TAG, "falha em chamada nativa", t)
            false
        }

    /**
     * Cria o sintetizador. Se falhar, tenta de novo com valores conservadores (taxa nativa, polifonia 128,
     * 1 núcleo, interpolação linear; as preferências gravadas não mudam). Se falhar de novo, `erroSynth` fica
     * ligado e a tela mostra o erro com o botão "Tentar novamente". Roda na thread do `executor`.
     */
    private fun criarSynthComRecuperacao(reiniciar: Boolean): Boolean {
        var ok = chamarNativo {
            if (reiniciar) Native.reiniciarSynth(taxaEfetiva(), polifonia.value, nucleosCpu.value, interpolacao.value)
            else Native.init(taxaEfetiva(), polifonia.value, nucleosCpu.value, interpolacao.value)
        }
        if (!ok) {
            Log.e(TAG, "falha ao criar o sintetizador; tentando com valores conservadores")
            ok = chamarNativo { Native.reiniciarSynth(taxaNativa, 128, 1, 1) }
            if (ok) {
                // a tela passa a mostrar o que realmente está em uso
                taxaConfigurada.value = 0
                polifonia.value = 128
                nucleosCpu.value = 1
                interpolacao.value = 1
            }
        }
        erroSynth.value = !ok
        return ok
    }

    // Ganho, reverb, CCs e SoundFonts, logo depois que o sintetizador existe. Roda na thread do `executor`.
    private fun configurarSynth() {
        Native.ganho(ganho.value)
        Native.reverb(
            reverbLigado.value,
            reverbSala.value,
            reverbAmort.value,
            reverbLarg.value,
            reverbNivel.value
        )
        enviarCcReverbTodos()
        lerCcCanaisAgora()
        carregarFontes()
    }

    fun tentarNovamenteSynth() {
        reconstruirSynth()
    }

    // ---------- Cache da lista de presets ----------

    private fun arquivoCache(): File = File(ctx.filesDir, "presets_cache.json")

    private fun cache(): HashMap<String, EntradaCache> {
        cacheMem?.let { return it }
        val m = HashMap<String, EntradaCache>()
        try {
            val f = arquivoCache()
            if (f.exists()) {
                val o = JSONObject(f.readText())
                for (nome in o.keys()) {
                    val e = o.getJSONObject(nome)
                    val arr = e.getJSONArray("p")
                    val lista = ArrayList<Preset>(arr.length())
                    for (i in 0 until arr.length()) {
                        val p = arr.getJSONArray(i)
                        lista.add(Preset(p.getInt(0), p.getInt(1), p.getString(2)))
                    }
                    m[nome] = EntradaCache(e.getLong("s"), e.getLong("m"), lista)
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "cache de presets inválido, será refeito", t)
            m.clear()
        }
        cacheMem = m
        return m
    }

    private fun salvarCache() {
        try {
            val o = JSONObject()
            for ((nome, e) in cache()) {
                val arr = JSONArray()
                for (p in e.presets) arr.put(JSONArray().put(p.banco).put(p.prog).put(p.nome))
                o.put(nome, JSONObject().put("s", e.tamanho).put("m", e.modificado).put("p", arr))
            }
            val tmp = File(ctx.filesDir, "presets_cache.json.tmp")
            tmp.writeText(o.toString())
            val destino = arquivoCache()
            if (!tmp.renameTo(destino)) {
                destino.delete()
                tmp.renameTo(destino)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "não foi possível salvar o cache de presets", t)
        }
    }

    /**
     * Carrega na RAM apenas os SoundFonts que algum canal usa (ou que ainda não têm cache de presets,
     * só para listar e então descarregar). Os demais aparecem na lista usando o cache e só carregam
     * quando você escolher um instrumento deles. Roda na thread do `executor`.
     */
    private fun carregarFontes() {
        val arquivos = listarArquivosOrdenados()
        val cacheAnterior = cache()
        val novoCache = HashMap<String, EntradaCache>()
        val usados = canais.toList().mapNotNull { it.fonte }.toSet()
        val carregados = ArrayList<String>(arquivos.size)
        val novosPresets = HashMap<String, List<Preset>>()

        for (arq in arquivos) {
            val nome = arq.name
            val tam = arq.length()
            val mod = arq.lastModified()
            val emCache = cacheAnterior[nome]?.takeIf { it.tamanho == tam && it.modificado == mod }
            val precisaCarregar = nome in usados || emCache == null

            if (precisaCarregar) {
                val id = Native.carregar(arq.absolutePath)
                if (id >= 0) {
                    val lista = emCache?.presets ?: parsePresets(id)
                    if (nome in usados) ids[nome] = id else Native.descarregar(id)
                    novosPresets[nome] = lista
                    carregados.add(nome)
                    novoCache[nome] = EntradaCache(tam, mod, lista)
                }
            } else if (emCache != null) {
                novosPresets[nome] = emCache.presets
                carregados.add(nome)
                novoCache[nome] = emCache
            }
        }

        cacheMem = novoCache
        salvarCache()

        noPrincipal {
            presets.clear()
            presets.putAll(novosPresets)
            fontes.clear()
            fontes.addAll(carregados)
            listaPronta.value = true
        }
        canais.toList().forEachIndexed { i, cfg -> aplicar(i, cfg) }
    }

    /** Garante que o SoundFont está na RAM e devolve seu id (ou -1). Roda na thread do `executor`. */
    private fun garantirCarregada(nome: String): Int {
        ids[nome]?.let { return it }
        val arq = File(pastaReal(), nome)
        if (!arq.exists()) return -1
        val id = Native.carregar(arq.absolutePath)
        if (id >= 0) ids[nome] = id
        return id
    }

    private fun parsePresets(id: Int): List<Preset> =
        (Native.presets(id) ?: return emptyList()).mapNotNull { s ->
            val p = s.split(":", limit = 3)
            if (p.size == 3) {
                val b = p[0].toIntOrNull()
                val prog = p[1].toIntOrNull()
                if (b != null && prog != null) Preset(b, prog, p[2]) else null
            } else null
        }

    fun importar(uri: Uri) {
        comOcupado {
            noPrincipal { avisoFontes.value = "" }
            val dir = pastaReal()
            val nomeOriginal = try {
                ctx.contentResolver.query(uri, null, null, null, null)?.use {
                    if (it.moveToFirst()) {
                        val idx = it.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (idx >= 0) it.getString(idx) else null
                    } else null
                }
            } catch (t: Throwable) {
                null
            }
            val nome = nomeOriginal ?: "fonte_${System.currentTimeMillis()}.sf2"
            val limpoBruto = nome.replace('/', '_').replace('\\', '_').replace('\u0000', '_')
            // a lista de arquivos só enxerga .sf2/.sf3: sem extensão válida o SoundFont sumiria ao reabrir o app
            val limpo = if (limpoBruto.substringAfterLast('.', "").lowercase() in setOf("sf2", "sf3")) limpoBruto
            else "$limpoBruto.sf2"
            val destino = File(dir, limpo)
            val temp = File(dir, ".$limpo.tmp")
            val backup = File(dir, ".$limpo.bak")   // SoundFont anterior, guardado até o novo carregar com sucesso
            var afetados: List<Int> = emptyList()
            var backupCriado = false
            var trocaConcluida = false

            try {
                val input = ctx.contentResolver.openInputStream(uri) ?: return@comOcupado
                input.use { i -> temp.outputStream().use { o -> i.copyTo(o, 256 * 1024) } }

                // Canais cujo SoundFont sumiu (removido antes): são religados abaixo se o novo tiver o mesmo instrumento
                val faltantes = (0 until 16).filter { ausenteNoMotor(canais[it]) }
                // Canais com o SoundFont de mesmo nome ainda presente (arquivo sendo substituído)
                afetados = (0 until 16).filter { canais[it].fonte == limpo && it !in faltantes }

                // Substituição transacional: o SoundFont anterior vira .bak e só é apagado depois que o novo carregar.
                // Se o novo for inválido (ou algo falhar no meio), o anterior volta ao lugar.
                val tinhaAntigo = destino.exists()
                val idAntigo = ids.remove(limpo)
                if (idAntigo != null) {
                    Native.descarregar(idAntigo)
                }
                if (tinhaAntigo) {
                    backup.delete()
                    if (!destino.renameTo(backup)) {
                        destino.copyTo(backup, overwrite = true)
                        destino.delete()
                    }
                    backupCriado = true
                }
                if (!temp.renameTo(destino)) {
                    temp.copyTo(destino, overwrite = true)
                    temp.delete()
                }

                val novoId = Native.carregar(destino.absolutePath)
                if (novoId >= 0) {
                    trocaConcluida = true
                    val lista = parsePresets(novoId)
                    val novosCfg = HashMap<Int, CfgCanal>()
                    for (i in afetados) {
                        val atual = canais[i]
                        val mesmo = lista.firstOrNull { it.banco == atual.banco && it.prog == atual.prog }
                        val escolhido = mesmo ?: lista.firstOrNull()
                        novosCfg[i] = if (escolhido != null) {
                            CfgCanal(limpo, escolhido.banco, escolhido.prog, escolhido.nome)
                        } else {
                            CfgCanal()
                        }
                    }
                    // Religa canais com SoundFont faltando: só se houver instrumento com nome, banco e preset idênticos
                    for (i in faltantes) {
                        val antigo = canais[i]
                        val achado = lista.firstOrNull {
                            it.banco == antigo.banco && it.prog == antigo.prog && it.nome == antigo.nome
                        } ?: continue
                        novosCfg[i] = CfgCanal(limpo, achado.banco, achado.prog, achado.nome)
                    }

                    // Só fica na RAM se algum canal usa; senão libera (a lista de presets vai para o cache)
                    if (novosCfg.values.any { it.fonte != null }) ids[limpo] = novoId else Native.descarregar(novoId)
                    cache()[limpo] = EntradaCache(destino.length(), destino.lastModified(), lista)
                    salvarCache()
                    backup.delete()   // o anterior não é mais necessário

                    for ((i, c) in novosCfg) {
                        if (c.fonte != null) Native.definirCanal(i, novoId, c.banco, c.prog)
                        else Native.limparCanal(i)
                    }
                    // descarregar mexe nos presets dos canais: reaplica os demais
                    canais.toList().forEachIndexed { i, cfg -> if (i !in novosCfg) aplicar(i, cfg) }

                    noPrincipal {
                        presets[limpo] = lista
                        if (limpo !in fontes) {
                            fontes.add(limpo)
                            salvarOrdemFontes()
                        }
                        for ((i, c) in novosCfg) canais[i] = c
                        if (novosCfg.isNotEmpty()) salvar()
                    }
                } else {
                    // arquivo novo inválido: nunca fica no lugar do anterior
                    destino.delete()
                    var restaurado = false
                    if (tinhaAntigo) {
                        // devolve o SoundFont anterior (guardado em .bak) e religa os canais como estavam
                        try {
                            if (!backup.renameTo(destino)) {
                                backup.copyTo(destino, overwrite = true)
                                backup.delete()
                            }
                            val idRestaurado = Native.carregar(destino.absolutePath)
                            if (idRestaurado >= 0) {
                                restaurado = true
                                if (afetados.isNotEmpty()) ids[limpo] = idRestaurado else Native.descarregar(idRestaurado)
                                for (i in afetados) {
                                    val c = canais[i]
                                    Native.definirCanal(i, idRestaurado, c.banco, c.prog)
                                }
                                val listaAntiga = cache()[limpo]?.presets
                                if (listaAntiga != null) {
                                    cache()[limpo] = EntradaCache(destino.length(), destino.lastModified(), listaAntiga)
                                    salvarCache()
                                }
                            }
                        } catch (t: Throwable) {
                            Log.e(TAG, "falha ao restaurar o SoundFont anterior", t)
                        }
                    }
                    canais.toList().forEachIndexed { i, cfg -> if (i !in afetados || restaurado) aplicar(i, cfg) }
                    if (restaurado) {
                        noPrincipal {
                            avisoFontes.value = "\"$limpo\" é inválido ou está corrompido. O SoundFont anterior foi mantido."
                        }
                    } else {
                        // sem arquivo anterior (ou ele também falhou): remove da lista e deixa os canais com ⚠
                        cache().remove(limpo)
                        salvarCache()
                        for (i in afetados) Native.limparCanal(i)
                        noPrincipal {
                            fontes.remove(limpo)
                            presets.remove(limpo)
                            salvarOrdemFontes()
                            avisoFontes.value = "\"$limpo\" é inválido ou está corrompido e não foi importado."
                        }
                    }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "falha ao importar SoundFont", t)
                noPrincipal { avisoFontes.value = "Não foi possível importar \"$limpo\"." }
                if (backupCriado && !trocaConcluida) {
                    // a troca parou no meio: devolve o SoundFont anterior
                    try {
                        destino.delete()
                        if (!backup.renameTo(destino)) {
                            backup.copyTo(destino, overwrite = true)
                            backup.delete()
                        }
                        if (afetados.isNotEmpty() && garantirCarregada(limpo) >= 0) {
                            for (i in afetados) aplicar(i, canais[i])
                        }
                    } catch (t2: Throwable) {
                        Log.e(TAG, "não foi possível restaurar o SoundFont anterior", t2)
                    }
                }
            } finally {
                if (temp.exists()) temp.delete()
            }
        }
    }

    fun removerFonte(nome: String) {
        comOcupado {
            val afetados = (0 until 16).filter { canais[it].fonte == nome }
            // silencia os canais, mas mantém banco/preset/nome na configuração (aparecem com alerta na tela)
            for (i in afetados) Native.limparCanal(i)
            val id = ids.remove(nome)
            if (id != null) {
                Native.descarregar(id)
            }
            val arq = File(pastaReal(), nome)
            if (arq.exists()) arq.delete()
            cache().remove(nome)
            salvarCache()
            canais.toList().forEachIndexed { i, cfg -> if (i !in afetados) aplicar(i, cfg) }

            noPrincipal {
                fontes.remove(nome)
                presets.remove(nome)
                salvarOrdemFontes()
            }
        }
    }

    // Roda na thread do `executor` (usa o cache de presets)
    private fun ausenteNoMotor(c: CfgCanal): Boolean {
        val f = c.fonte ?: return false
        if (c.nome.isEmpty()) return false
        val l = cache()[f]?.presets ?: return true
        return l.none { it.banco == c.banco && it.prog == c.prog }
    }

    private fun aplicar(i: Int, c: CfgCanal) {
        if (ausenteNoMotor(c)) return
        val id = c.fonte?.let { ids[it] } ?: return
        Native.definirCanal(i, id, c.banco, c.prog)
    }

    fun escolher(i: Int, fonte: String, p: Preset) {
        val cfg = CfgCanal(fonte, p.banco, p.prog, p.nome)
        canais[i] = cfg
        salvar()
        // A chamada nativa (e a carga do SoundFont, se ainda não estiver na RAM) sai da thread principal
        if (ids.containsKey(fonte)) {
            agendarNoMotor { aplicar(i, cfg) }
        } else {
            comOcupado {
                if (garantirCarregada(fonte) >= 0) aplicar(i, cfg)
            }
        }
    }

    fun limparCanal(i: Int) {
        canais[i] = CfgCanal()
        salvar()
        agendarNoMotor { Native.limparCanal(i) }
    }

    // ---------- Volume e reverb ----------
    // O arraste do slider só atualiza o motor, fora da thread principal. Nada disto é gravado em disco.

    fun definirGanho(g: Float) {
        val v = g.coerceIn(0f, 1f)
        ganho.value = v
        agendarControle { Native.ganho(v) }
    }

    private fun enviarCcReverbTodos(v: Int = reverbEnvio.value.toInt().coerceIn(0, 127)) {
        for (c in 0 until 16) Native.enviarCc(c, 91, v)   // direto no synth: não passa pelo parser MIDI
    }

    fun aplicarReverbGlobal() {
        if (reverbPendente.compareAndSet(false, true)) {
            mainHandler.postDelayed({
                reverbPendente.set(false)
                val lig = reverbLigado.value
                val sala = reverbSala.value
                val amort = reverbAmort.value
                val larg = reverbLarg.value
                val nivel = reverbNivel.value
                agendarControle { Native.reverb(lig, sala, amort, larg, nivel) }
            }, 30)
        }
    }

    fun aplicarReverbEnvio() {
        if (envioPendente.compareAndSet(false, true)) {
            mainHandler.postDelayed({
                envioPendente.set(false)
                val v = reverbEnvio.value.toInt().coerceIn(0, 127)
                agendarControle {
                    enviarCcReverbTodos(v)
                    atualizarCcCanaisAsync()
                }
            }, 30)
        }
    }

    fun reverbPadrao() {
        reverbLigado.value = true
        reverbSala.value = REVERB_SALA_PADRAO; reverbAmort.value = REVERB_AMORT_PADRAO
        reverbLarg.value = REVERB_LARG_PADRAO; reverbNivel.value = REVERB_NIVEL_PADRAO
        reverbEnvio.value = 0f
        aplicarReverbGlobal()
        aplicarReverbEnvio()
    }

    // Só atualiza a tela quando ela está visível e agrupa as mudanças (~30x/s): um knob girando manda
    // centenas de CCs por segundo e não deve ocupar a thread principal à toa.
    fun atualizarCcCanaisAsync() {
        if (!telaVisivel.value) return
        if (ccPendente.compareAndSet(false, true)) {
            mainHandler.postDelayed({
                ccPendente.set(false)
                lerCcCanaisAgora()
            }, 33)
        }
    }

    fun lerCcCanaisAgora() {
        val v = IntArray(16)
        val r = IntArray(16)
        val c29 = IntArray(16)
        val c30 = IntArray(16)
        val c31 = IntArray(16)
        Native.lerCcCanais(v, r, c29, c30, c31)   // lê só variáveis atômicas: não toca no synth nem disputa lock com o áudio
        noPrincipal {
            for (i in 0 until 16) {
                if (canalVolumes[i].intValue != v[i]) canalVolumes[i].intValue = v[i]
                if (canalReverbs[i].intValue != r[i]) canalReverbs[i].intValue = r[i]
                if (canalCc29[i].intValue != c29[i]) canalCc29[i].intValue = c29[i]
                if (canalCc30[i].intValue != c30[i]) canalCc30[i].intValue = c30[i]
                if (canalCc31[i].intValue != c31[i]) canalCc31[i].intValue = c31[i]
            }
        }
    }

    // --- Configurações de desempenho e latência ---

    fun definirPolifonia(v: Int) {
        polifonia.value = v
        agendarControle { Native.definirPolifonia(v) }
    }

    fun definirInterpolacao(v: Int) {
        interpolacao.value = v
        agendarControle { Native.definirInterpolacao(v) }
    }

    fun definirDriverAudio(v: String) {
        if (driverAudio.value == v) return
        driverAudio.value = v
        Motor.reiniciarSeAtivo()
    }

    fun definirOboeModoPerf(v: String) {
        if (oboeModoPerf.value == v) return
        oboeModoPerf.value = v
        if (driverAudio.value == "oboe") Motor.reiniciarSeAtivo()
    }

    fun definirOboeCompartilhamento(v: String) {
        if (oboeCompartilhamento.value == v) return
        oboeCompartilhamento.value = v
        if (driverAudio.value == "oboe") Motor.reiniciarSeAtivo()
    }

    fun definirTamanhoBuffer(v: Int) {
        if (tamanhoBuffer.value == v) return
        tamanhoBuffer.value = v
        Motor.reiniciarSeAtivo()
    }

    fun definirQtdBuffers(v: Int) {
        if (qtdBuffers.value == v) return
        qtdBuffers.value = v
        if (driverAudio.value == "audiotrack") Motor.atualizarBufferAudioTrackSeAtivo()
        else Motor.reiniciarSeAtivo()
    }

    fun definirNucleosCpu(v: Int) {
        if (nucleosCpu.value == v) return
        nucleosCpu.value = v
        reconstruirSynth()
    }

    fun definirTaxaConfigurada(v: Int) {
        if (taxaConfigurada.value == v) return
        taxaConfigurada.value = v
        reconstruirSynth()
    }

    fun latenciaPadrao() {
        val precisaReconstruir = nucleosCpu.value != NUCLEOS_PADRAO || taxaConfigurada.value != TAXA_PADRAO
        polifonia.value = POLIFONIA_PADRAO
        driverAudio.value = DRIVER_PADRAO
        oboeModoPerf.value = OBOE_PERF_PADRAO
        oboeCompartilhamento.value = OBOE_COMPART_PADRAO
        tamanhoBuffer.value = BUFFER_PADRAO
        qtdBuffers.value = PERIODOS_PADRAO
        interpolacao.value = INTERPOLACAO_PADRAO
        nucleosCpu.value = NUCLEOS_PADRAO
        taxaConfigurada.value = TAXA_PADRAO

        if (precisaReconstruir) {
            reconstruirSynth()
        } else {
            agendarControle {
                Native.definirPolifonia(POLIFONIA_PADRAO)
                Native.definirInterpolacao(INTERPOLACAO_PADRAO)
            }
            Motor.reiniciarSeAtivo()
        }
    }

    private fun reconstruirSynth() {
        comOcupado {
            val reativar = Motor.desejado
            if (reativar) Motor.pararInterno()
            try {
                ids.clear()
                if (criarSynthComRecuperacao(reiniciar = true)) configurarSynth()
            } finally {
                // mesmo que algo falhe na carga, o áudio volta
                if (reativar && Motor.desejado) Motor.iniciarInterno()
            }
        }
    }

    fun moverFonte(de: Int, para: Int) {
        if (de == para || de !in fontes.indices || para !in fontes.indices) return
        val item = fontes.removeAt(de)
        fontes.add(para, item)
        salvarOrdemFontes()
    }

    fun salvarOrdemFontes() {
        val arr = JSONArray()
        fontes.forEach { arr.put(it) }
        prefs.edit().putString("ordem_fontes", arr.toString()).apply()
    }

    private fun listarArquivosOrdenados(): List<File> {
        val arquivos = pastaReal().listFiles { f -> f.extension.lowercase() in setOf("sf2", "sf3") }
            ?.sortedBy { it.name }
            .orEmpty()
        val s = prefs.getString("ordem_fontes", null) ?: return arquivos
        val ordem = HashMap<String, Int>()
        try {
            val arr = JSONArray(s)
            for (i in 0 until arr.length()) {
                val nome = arr.optString(i)
                if (nome.isNotEmpty() && nome !in ordem) ordem[nome] = i
            }
        } catch (_: Exception) {
            return arquivos
        }
        return arquivos.sortedWith(compareBy({ ordem[it.name] ?: Int.MAX_VALUE }, { it.name }))
    }

    private fun salvar() {
        val arr = JSONArray()
        canais.forEach {
            arr.put(JSONObject().put("f", it.fonte ?: "").put("b", it.banco).put("p", it.prog).put("n", it.nome))
        }
        prefs.edit().putString("canais", arr.toString()).apply()
    }

    // Só os canais vêm do disco. Ganho, reverb e desempenho sempre abrem com os valores padrão declarados acima.
    private fun restaurar() {
        removerPreferenciasAntigas()
        val s = prefs.getString("canais", null) ?: return
        // prefs corrompido não pode causar crash a cada abertura do app
        try {
            val arr = JSONArray(s)
            for (i in 0 until minOf(16, arr.length())) {
                val o = arr.getJSONObject(i)
                val f = o.getString("f")
                canais[i] = CfgCanal(f.ifEmpty { null }, o.getInt("b"), o.getInt("p"), o.getString("n"))
            }
        } catch (t: Throwable) {
            Log.w(TAG, "configuração de canais inválida, ignorada", t)
        }
    }

    // Versões anteriores gravavam ganho e ajustes de desempenho que nunca eram lidos de volta: limpa o que sobrou.
    private fun removerPreferenciasAntigas() {
        if (!prefs.contains("perf_poli") && !prefs.contains("ganho")) return
        prefs.edit()
            .remove("ganho")
            .remove("perf_poli").remove("perf_driver").remove("perf_oboe_mode").remove("perf_oboe_share")
            .remove("perf_buf_size").remove("perf_buf_count").remove("perf_interp").remove("perf_cpu").remove("perf_taxa")
            .apply()
    }
}
