// Ponte JNI -> FluidSynth. Suporta driver nativo Oboe/OpenSL ES (baixa latência) e fallback AudioTrack.
#include <jni.h>
#include <fluidsynth.h>
#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <condition_variable>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <mutex>
#include <shared_mutex>
#include <string>
#include <thread>
#include <vector>

static std::shared_mutex synthMtx;
static std::mutex audioMtx;
static fluid_settings_t* settings = nullptr;
static fluid_synth_t* synth = nullptr;
static fluid_audio_driver_t* adriver = nullptr;

static std::atomic<int> canalFonte[16];
static std::atomic<int> canalBanco[16];
static std::atomic<int> canalVolume[16];
static std::atomic<int> canalReverb[16];
static std::atomic<bool> reverbGlobalPermitido{true};
static std::atomic<int> canalCc29[16] = {-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1};
static std::atomic<int> canalCc30[16] = {-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1};
static std::atomic<int> canalCc31[16] = {-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1};
static std::mutex midiParserMtx;
static uint8_t midiRunningStatus = 0;
static uint8_t midiData[2] = {0, 0};
static int midiDataCount = 0;
static bool midiInSysEx = false;
static bool midiDiscardSysEx = false;
static std::vector<uint8_t> midiSysEx;

// Estatística de mensagens MIDI recebidas (tela "Exibir estatísticas"). Só conta com a flag ligada: com a tela
// de estatísticas oculta o custo por mensagem é uma leitura atômica relaxada.
// Índices: 0 notas, 1 pitch bend, 2 pressão (aftertouch), 3 controles (CC), 4 outras (program change, SysEx)
static std::atomic<bool> estatMidiAtiva{false};
static std::atomic<uint64_t> estatMidi[5];
static inline void contarMidi(int tipo) {
    if (estatMidiAtiva.load(std::memory_order_relaxed)) estatMidi[tipo].fetch_add(1, std::memory_order_relaxed);
}

// FluidSynth expõe o reverb como efeito compartilhado. CC 91 controla o envio de cada canal,
// mas a unidade global permanece ativa enquanto o toggle estiver ligado (inclusive para efeitos
// internos do SoundFont e caudas de reverb), mesmo quando todos os CC 91 forem zero.
static void atualizarReverbGlobal(fluid_synth_t* s) {
    fluid_synth_reverb_on(s, -1, reverbGlobalPermitido.load(std::memory_order_relaxed) ? 1 : 0);
}

// HPF por canal controlado pelo CC 31 (IIR customizado do FluidSynth).
// Histórico/decisão: aplicar Q=0 diretamente enquanto uma nota já soa causou estalo e deixou o timbre
// diferente até a nota ser tocada novamente. O bypass por Q_ZERO_OFF é correto para vozes novas, mas o
// desligamento abrupto das vozes existentes não foi transparente na prática. Por isso CC31=0 inicia uma
// descida gradual do cutoff e o bypass final espera o canal não ter vozes, incluindo caudas de release.
// Enquanto uma voz continua ativa, CC31=0 ainda deixa o HPF no menor cutoff disponível; não é bypass seco
// imediato. FluidSynth 2.6.3 limita o filtro a FRES_MIN=1500 cents (~19,45 Hz), então pads sustentados podem
// permanecer com esse corte até liberarem todas as vozes. Esse compromisso evitou o estalo no teste do usuário.
// CC31>0 durante a descida cancela o desligamento. Canais nunca filtrados não recebem alterações no gerador.
// O trabalho ocorre numa thread de fundo, fora do caminho MIDI de notas e do caminho de renderização.
//
// Latência/estabilidade: não há novo buffer nem processamento contínuo por amostra. O desligamento envolve
// apenas alguns eventos no worker. A consulta de vozes tem a ressalva documentada em hpfCanalTemVozes().
//
// O IIR embutido limita o cutoff a 1500 cents absolutos: ~19,45 Hz usando 8,176 Hz como referência.
// Começar o mapeamento aí evita CCs diferentes caírem no mesmo limite interno do FluidSynth.
static constexpr double HPF_HZ_MAX = 1000.0;
static constexpr double HPF_CENTS_MIN = 1500.0;
static constexpr float HPF_Q_BUTTERWORTH = 0.70710678f;
static constexpr int HPF_PASSOS_DESCIDA = 5;           // passos de cutoff até o mínimo
static constexpr int HPF_PASSO_MS = 5;                 // intervalo entre os passos (descida total ~25 ms)
static constexpr int HPF_ESPERA_FINAL_MS = 40;         // espera antes do Q = 0 (interpolação interna do FluidSynth)
// O Q = 0 troca "sinal filtrado" por "sinal cru" de uma vez; numa voz que ainda soa isso é um degrau (estalo),
// mesmo com o cutoff no mínimo. Com esta chave ligada, o Q = 0 só é aplicado quando o canal não tem NENHUMA voz
// tocando (nem cauda de release). Até lá o canal fica com o filtro em ~19,45 Hz; não é bypass seco. Desligando a
// chave, o Q = 0 é aplicado HPF_ESPERA_FINAL_MS após a descida, como antes.
static constexpr bool HPF_BYPASS_SOMENTE_COM_CANAL_VAZIO = true;
static constexpr int HPF_SONDAGEM_MS = 30;             // intervalo entre verificações de "canal vazio"

struct HpfCanal {
    bool ativo = false;        // Q > 0 aplicado no canal (filtro engajado)
    bool desligando = false;   // descida/espera em andamento
    float cents = 0.0f;        // cutoff aplicado agora
    float centsInicio = 0.0f;  // cutoff no início da descida
    int passo = 0;
    bool sondando = false;     // descida terminada: esperando o canal esvaziar
    int64_t proximoMs = 0;
};
static HpfCanal hpf[16];                  // protegido por hpfMtx
static std::mutex hpfMtx;                 // ordem de travas: synthMtx (compartilhado) -> hpfMtx
static std::atomic<uint32_t> hpfPendentes{0};   // bitmask dos canais com desligamento em andamento
static std::mutex* const hpfWakeMtx = new std::mutex();               // nunca destruídos: a thread de fundo
static std::condition_variable* const hpfWakeCv = new std::condition_variable();   // pode viver até o fim do processo
static bool hpfThreadIniciada = false;    // só lido/escrito com hpfMtx travado

static inline int64_t hpfAgoraMs() {
    return std::chrono::duration_cast<std::chrono::milliseconds>(
        std::chrono::steady_clock::now().time_since_epoch()).count();
}

// CC 1..127 -> cents absolutos, logarítmico em Hz (CC 1 = ~19,45 Hz, CC 127 = 1000 Hz).
static inline float hpfCentsDoCc(int cc) {
    static const double centsMax = 1200.0 * std::log2(HPF_HZ_MAX / 8.176);
    const double t = (double)(std::clamp(cc, 1, 127) - 1) / 126.0;
    return (float)(HPF_CENTS_MIN + (centsMax - HPF_CENTS_MIN) * t);
}

// Há voz tocando (inclusive em release) neste canal? Só chamada pela thread de fundo.
// FluidSynth documenta get_voicelist como chamada da thread de síntese; a lista devolvida só é estável até
// a próxima iteração de renderização. synthMtx protege contra destruição/recriação do synth, mas não serializa
// o renderizador. Mantemos a leitura curta e só consultamos durante o desligamento. Se o caminho de áudio mudar,
// reavaliar esta consulta e preferir executá-la no contexto de síntese.
static bool hpfCanalTemVozes(fluid_synth_t* s, int ch) {
    static fluid_voice_t* lista[4097];   // polifonia máxima do app = 4096; só esta thread usa
    lista[0] = nullptr;
    fluid_synth_get_voicelist(s, lista, 4096, -1);
    for (int i = 0; i < 4096 && lista[i]; i++)
        // get_voicelist já devolve apenas vozes em execução; não repetir a leitura do estado da voz.
        if (fluid_voice_get_channel(lista[i]) == ch) return true;
    return false;
}

// Um passo do desligamento. Chamar com synthMtx (compartilhado) e hpfMtx travados.
static void hpfAvancarLocked(fluid_synth_t* s, int ch, int64_t agora) {
    HpfCanal& h = hpf[ch];
    if (!h.desligando) {
        hpfPendentes.fetch_and(~(1u << ch));
        return;
    }
    if (agora < h.proximoMs) return;
    if (h.passo < HPF_PASSOS_DESCIDA) {
        if (h.passo == 0) fluid_synth_set_gen(s, ch, GEN_CUSTOM_FILTERQ, HPF_Q_BUTTERWORTH);   // garante filtro bem-comportado
        h.passo++;
        h.cents = h.centsInicio * (1.0f - (float)h.passo / (float)HPF_PASSOS_DESCIDA);
        fluid_synth_set_gen(s, ch, GEN_CUSTOM_FILTERFC, h.cents);
        h.proximoMs = agora + (h.passo < HPF_PASSOS_DESCIDA ? HPF_PASSO_MS : HPF_ESPERA_FINAL_MS);
    } else {
        if (HPF_BYPASS_SOMENTE_COM_CANAL_VAZIO && hpfCanalTemVozes(s, ch)) {
            h.sondando = true;
            h.proximoMs = agora + HPF_SONDAGEM_MS;
            return;
        }
        fluid_synth_set_gen(s, ch, GEN_CUSTOM_FILTERQ, 0.0f);   // bypass real
        h.ativo = false;
        h.desligando = false;
        h.sondando = false;
        h.cents = 0.0f;
        hpfPendentes.fetch_and(~(1u << ch));
    }
}

static void hpfThreadCorpo() {
    for (;;) {
        if (hpfPendentes.load(std::memory_order_acquire) == 0) {
            std::unique_lock<std::mutex> lk(*hpfWakeMtx);
            hpfWakeCv->wait(lk, [] { return hpfPendentes.load(std::memory_order_acquire) != 0; });
        }
        int dormirMs = HPF_SONDAGEM_MS;
        {
            std::shared_lock<std::shared_mutex> sl(synthMtx);
            if (synth) {
                std::lock_guard<std::mutex> g(hpfMtx);
                const int64_t agora = hpfAgoraMs();
                const uint32_t m = hpfPendentes.load(std::memory_order_acquire);
                for (int ch = 0; ch < 16; ch++) {
                    if (!(m & (1u << ch))) continue;
                    hpfAvancarLocked(synth, ch, agora);
                    if (hpf[ch].desligando && !hpf[ch].sondando) dormirMs = HPF_PASSO_MS;   // descida/espera: passo curto
                }
            } else {
                hpfPendentes.store(0);   // synth sendo recriado: o estado do filtro também foi zerado
            }
        }
        std::this_thread::sleep_for(std::chrono::milliseconds(dormirMs));
    }
}

// Chamar com hpfMtx travado. Falha (sem thread) = manter o cutoff mínimo, sem bypass abrupto.
static bool hpfGarantirThread() {
    if (hpfThreadIniciada) return true;
    try {
        std::thread(hpfThreadCorpo).detach();
        hpfThreadIniciada = true;
    } catch (...) {
    }
    return hpfThreadIniciada;
}

// Aplica o valor de CC 31 ao canal. Chamar com synthMtx (compartilhado) travado.
static void atualizarHpfCanal(fluid_synth_t* s, int ch, int valor) {
    if (!s || ch < 0 || ch > 15) return;
    std::lock_guard<std::mutex> g(hpfMtx);
    HpfCanal& h = hpf[ch];
    if (valor > 0) {
        const float cents = hpfCentsDoCc(valor);
        h.desligando = false;                          // cancela desligamento pendente
        h.sondando = false;
        hpfPendentes.fetch_and(~(1u << ch));
        if (!h.ativo) {
            fluid_synth_set_gen(s, ch, GEN_CUSTOM_FILTERFC, cents);   // cutoff antes do Q
            fluid_synth_set_gen(s, ch, GEN_CUSTOM_FILTERQ, HPF_Q_BUTTERWORTH);
            h.ativo = true;
            h.cents = cents;
        } else if (cents != h.cents) {
            fluid_synth_set_gen(s, ch, GEN_CUSTOM_FILTERFC, cents);
            h.cents = cents;
        }
        return;
    }
    if (!h.ativo || h.desligando) return;              // sem filtro (nada a fazer) ou já desligando
    if (!hpfGarantirThread()) {                        // sem thread: prioriza evitar degrau/estalo
        // Mantém Q ativo no menor cutoff; Q=0 abrupto reproduziria o defeito que esta rotina evita.
        fluid_synth_set_gen(s, ch, GEN_CUSTOM_FILTERFC, 0.0f);
        h.cents = 0.0f;
        h.ativo = true;
        return;
    }
    h.desligando = true;
    h.sondando = false;
    h.centsInicio = h.cents;
    h.passo = (h.cents <= HPF_CENTS_MIN + 0.5f) ? HPF_PASSOS_DESCIDA : 0; // já no mínimo: só espera
    h.proximoMs = hpfAgoraMs() + (h.passo == 0 ? HPF_PASSO_MS : HPF_ESPERA_FINAL_MS);
    hpfPendentes.fetch_or(1u << ch);
    { std::lock_guard<std::mutex> wk(*hpfWakeMtx); }   // evita perder o aviso se a thread estiver prestes a dormir
    hpfWakeCv->notify_one();
}
static inline int tipoMidi(int status) {
    switch (status & 0xF0) {
        case 0x80: case 0x90: return 0;
        case 0xE0: return 1;
        case 0xA0: case 0xD0: return 2;
        case 0xB0: return 3;
        default: return 4;
    }
}

#define JNI(ret, nome) extern "C" JNIEXPORT ret JNICALL Java_com_fluidsynth_1personalizado_Native_##nome

static void syncCcCanal(fluid_synth_t* s, int ch) {
    if (!s || ch < 0 || ch > 15) return;
    int v = 100, r = 0;
    fluid_synth_get_cc(s, ch, 7, &v);
    fluid_synth_get_cc(s, ch, 91, &r);
    canalVolume[ch].store(v, std::memory_order_relaxed);
    canalReverb[ch].store(r, std::memory_order_relaxed);
}

static void syncTodosCc(fluid_synth_t* s) {
    for (int i = 0; i < 16; i++) syncCcCanal(s, i);
}

// SysEx que reinicia o sintetizador inteiro (GM/GM2 On, GS Reset, XG System On). O FluidSynth responderia
// zerando o instrumento e os controles de TODOS os canais, apagando o que foi escolhido na tela; um app de MIDI
// que mande isso no início de uma música deixaria o show mudo. Essas mensagens são ignoradas; as demais seguem.
static bool sysexDeReset(const std::vector<uint8_t>& d) {
    const size_t n = d.size();
    // Universal Non-Real Time: 7E <dev> 09 01|02|03 (GM On, GM Off, GM2 On)
    if (n >= 4 && d[0] == 0x7E && d[2] == 0x09 && d[3] >= 0x01 && d[3] <= 0x03) return true;
    // Roland GS Reset: 41 <dev> 42 12 40 00 7F 00 <checksum>
    if (n >= 8 && d[0] == 0x41 && d[2] == 0x42 && d[3] == 0x12 && d[4] == 0x40 &&
        d[5] == 0x00 && d[6] == 0x7F && d[7] == 0x00) return true;
    // Yamaha XG System On: 43 1n 4C 00 00 7E 00
    if (n >= 7 && d[0] == 0x43 && (d[1] & 0xF0) == 0x10 && d[2] == 0x4C && d[3] == 0x00 &&
        d[4] == 0x00 && d[5] == 0x7E && d[6] == 0x00) return true;
    return false;
}

static void criarSynthLocked(jint taxa, jint polifonia, jint nucleosCpu, jint interpolacao) {
    midiRunningStatus = 0;
    midiDataCount = 0;
    midiInSysEx = false;
    midiDiscardSysEx = false;
    midiSysEx.clear();
    {   // synthMtx exclusivo: nenhuma thread usa o estado do HPF agora
        std::lock_guard<std::mutex> g(hpfMtx);
        for (int i = 0; i < 16; i++) hpf[i] = HpfCanal();
        hpfPendentes.store(0);
    }
    if (settings) {   // tentativa anterior que falhou deixou o objeto para trás
        delete_fluid_settings(settings);
        settings = nullptr;
    }
    settings = new_fluid_settings();
    if (!settings) return;
    fluid_settings_setnum(settings, "synth.sample-rate", (double)taxa);
    fluid_settings_setint(settings, "synth.polyphony", std::clamp((int)polifonia, 16, 4096));
    fluid_settings_setint(settings, "synth.cpu-cores", std::clamp((int)nucleosCpu, 1, 16));
    fluid_settings_setint(settings, "synth.threadsafe-api", 1);
    fluid_settings_setint(settings, "synth.lock-memory", 0);   // mlock não ajuda no Android
    fluid_settings_setint(settings, "synth.dynamic-sample-loading", 0);
    fluid_settings_setint(settings, "synth.chorus.active", 0);   // chorus removido do app: sempre desligado
    fluid_settings_setnum(settings, "synth.gain", 0.8);

    synth = new_fluid_synth(settings);
    if (synth) {
        // Filtro customizado = passa-altas do CC 31. Q linear; Q = 0 desliga o estágio; sem a correção de ganho
        // do SoundFont (feita para a ressonância do passa-baixas), para a banda passante ter ganho unitário.
        fluid_synth_set_custom_filter(synth, FLUID_IIR_HIGHPASS,
                                      FLUID_IIR_Q_LINEAR | FLUID_IIR_Q_ZERO_OFF | FLUID_IIR_NO_GAIN_AMP);
        fluid_synth_set_interp_method(synth, -1, (int)interpolacao);
        fluid_synth_chorus_on(synth, -1, 0);
        for (int i = 0; i < 16; i++) {
            canalFonte[i].store(-1, std::memory_order_relaxed);
            canalBanco[i].store(0, std::memory_order_relaxed);
            canalCc29[i].store(-1, std::memory_order_relaxed);
            canalCc30[i].store(-1, std::memory_order_relaxed);
            canalCc31[i].store(-1, std::memory_order_relaxed);
            fluid_synth_cc(synth, i, 7, 127);
            fluid_synth_cc(synth, i, 91, 0);
        }
        syncTodosCc(synth);
        atualizarReverbGlobal(synth);
    } else {
        delete_fluid_settings(settings);
        settings = nullptr;
    }
}

JNI(jboolean, init)(JNIEnv*, jobject, jint taxa, jint polifonia, jint nucleosCpu, jint interpolacao) {
    std::unique_lock<std::shared_mutex> l(synthMtx);
    if (synth) return JNI_TRUE;
    criarSynthLocked(taxa, polifonia, nucleosCpu, interpolacao);
    return synth ? JNI_TRUE : JNI_FALSE;
}

JNI(jboolean, reiniciarSynth)(JNIEnv*, jobject, jint taxa, jint polifonia, jint nucleosCpu, jint interpolacao) {
    std::lock_guard<std::mutex> al(audioMtx);
    std::unique_lock<std::shared_mutex> l(synthMtx);
    if (adriver) {
        delete_fluid_audio_driver(adriver);
        adriver = nullptr;
    }
    if (synth) {
        delete_fluid_synth(synth);
        synth = nullptr;
    }
    if (settings) {
        delete_fluid_settings(settings);
        settings = nullptr;
    }
    criarSynthLocked(taxa, polifonia, nucleosCpu, interpolacao);
    return synth ? JNI_TRUE : JNI_FALSE;
}

JNI(jstring, iniciarAudio)(
    JNIEnv* e, jobject,
    jstring driver, jint periodSize, jint periods,
    jstring oboePerfMode, jstring oboeSharingMode
) {
    std::lock_guard<std::mutex> al(audioMtx);
    std::shared_lock<std::shared_mutex> sl(synthMtx);
    if (!synth || !settings || !driver || !oboePerfMode || !oboeSharingMode) return e->NewStringUTF("");

    if (adriver) {
        delete_fluid_audio_driver(adriver);
        adriver = nullptr;
    }

    const char* drvC = e->GetStringUTFChars(driver, nullptr);
    const char* perfC = e->GetStringUTFChars(oboePerfMode, nullptr);
    const char* shareC = e->GetStringUTFChars(oboeSharingMode, nullptr);
    std::string drv = drvC ? drvC : "oboe";
    std::string perf = perfC ? perfC : "LowLatency";
    std::string share = shareC ? shareC : "Exclusive";
    if (drvC) e->ReleaseStringUTFChars(driver, drvC);
    if (perfC) e->ReleaseStringUTFChars(oboePerfMode, perfC);
    if (shareC) e->ReleaseStringUTFChars(oboeSharingMode, shareC);

    int pSize = std::clamp((int)periodSize, 64, 4096);
    int pCount = std::clamp((int)periods, 2, 16);
    fluid_settings_setint(settings, "audio.period-size", pSize);
    fluid_settings_setint(settings, "audio.periods", pCount);
    fluid_settings_setint(settings, "audio.realtime-prio", 99);

    std::string resultado;
    try {
        if (drv == "oboe") {
            fluid_settings_setstr(settings, "audio.driver", "oboe");
            fluid_settings_setstr(settings, "audio.oboe.performance-mode", perf.c_str());
            fluid_settings_setstr(settings, "audio.oboe.sharing-mode", share.c_str());
            fluid_settings_setstr(settings, "audio.oboe.sample-rate-conversion-quality", "Fastest");
            fluid_settings_setstr(settings, "audio.oboe.error-recovery-mode", "Reconnect");
            adriver = new_fluid_audio_driver(settings, synth);
            if (adriver) {
                resultado = "oboe:" + perf + ":" + share;
            } else if (share == "Exclusive") {
                fluid_settings_setstr(settings, "audio.oboe.sharing-mode", "Shared");
                adriver = new_fluid_audio_driver(settings, synth);
                if (adriver) resultado = "oboe:" + perf + ":Shared";
            }
            if (!adriver) {
                fluid_settings_setstr(settings, "audio.driver", "opensles");
                adriver = new_fluid_audio_driver(settings, synth);
                if (adriver) resultado = "opensles";
            }
        } else if (drv == "opensles") {
            fluid_settings_setstr(settings, "audio.driver", "opensles");
            adriver = new_fluid_audio_driver(settings, synth);
            if (adriver) resultado = "opensles";
        }
    } catch (...) {
        // exceção C++ não pode atravessar a fronteira JNI (derrubaria o app): devolve vazio e o Kotlin usa o AudioTrack
        if (adriver) {
            delete_fluid_audio_driver(adriver);
            adriver = nullptr;
        }
        resultado.clear();
    }

    return e->NewStringUTF(resultado.c_str());
}

JNI(void, pararAudio)(JNIEnv*, jobject) {
    std::lock_guard<std::mutex> al(audioMtx);
    std::shared_lock<std::shared_mutex> sl(synthMtx);
    if (adriver) {
        delete_fluid_audio_driver(adriver);
        adriver = nullptr;
    }
    if (synth) {
        fluid_synth_all_sounds_off(synth, -1);
    }
}

JNI(jint, carregar)(JNIEnv* e, jobject, jstring caminho) {
    if (!caminho) return -1;
    const char* p = e->GetStringUTFChars(caminho, nullptr);
    if (!p) return -1;
    int id = -1;
    {
        std::shared_lock<std::shared_mutex> l(synthMtx);
        if (synth) id = fluid_synth_sfload(synth, p, 0);   // 0 = não resetar presets dos canais
    }
    e->ReleaseStringUTFChars(caminho, p);
    return id;
}

JNI(void, descarregar)(JNIEnv*, jobject, jint id) {
    std::shared_lock<std::shared_mutex> l(synthMtx);
    if (!synth) return;
    for (int i = 0; i < 16; i++) {
        if (canalFonte[i].load(std::memory_order_relaxed) == id) {
            canalFonte[i].store(-1, std::memory_order_relaxed);
            canalBanco[i].store(0, std::memory_order_relaxed);
        }
    }
    // reset_presets = 0: não reatribui os presets de todos os canais por banco/programa (isso fazia um canal
    // "ausente" soar com o instrumento de OUTRO SoundFont e trocava, por instantes, os demais canais).
    fluid_synth_sfunload(synth, id, 0);
}

JNI(jobjectArray, presets)(JNIEnv* e, jobject, jint id) {
    std::vector<std::string> v;
    try {
        std::shared_lock<std::shared_mutex> l(synthMtx);
        fluid_sfont_t* sf = synth ? fluid_synth_get_sfont_by_id(synth, id) : nullptr;
        if (sf) {
            fluid_sfont_iteration_start(sf);
            while (fluid_preset_t* p = fluid_sfont_iteration_next(sf)) {
                char nome[128];
                const char* nomeOriginal = fluid_preset_get_name(p);
                snprintf(nome, sizeof nome, "%s", nomeOriginal ? nomeOriginal : "");
                for (char* c = nome; *c; ++c) if ((unsigned char)*c >= 0x80 || *c == ':') *c = '?';  // JNI exige UTF-8 válido
                char buf[200];
                snprintf(buf, sizeof buf, "%d:%d:%s", fluid_preset_get_banknum(p), fluid_preset_get_num(p), nome);
                v.push_back(buf);
            }
        }
    } catch (...) {
        v.clear();
    }
    jclass clsString = e->FindClass("java/lang/String");
    if (!clsString) {
        e->ExceptionClear();
        return nullptr;   // o Kotlin trata como lista vazia
    }
    jobjectArray arr = e->NewObjectArray((jsize)v.size(), clsString, nullptr);
    if (!arr) {
        e->ExceptionClear();
        e->DeleteLocalRef(clsString);
        return nullptr;
    }
    for (size_t i = 0; i < v.size(); i++) {
        jstring s = e->NewStringUTF(v[i].c_str());
        if (!s) {
            e->ExceptionClear();
            continue;
        }
        e->SetObjectArrayElement(arr, (jsize)i, s);
        e->DeleteLocalRef(s);   // sem isso, SoundFont com mais de ~500 presets derruba o app (limite de 512 refs locais)
    }
    e->DeleteLocalRef(clsString);
    return arr;
}

JNI(void, definirCanal)(JNIEnv*, jobject, jint canal, jint fonte, jint banco, jint prog) {
    std::shared_lock<std::shared_mutex> l(synthMtx);
    if (!synth || canal < 0 || canal > 15) return;
    canalFonte[canal].store(fonte, std::memory_order_relaxed);
    canalBanco[canal].store(banco, std::memory_order_relaxed);
    fluid_synth_program_select(synth, canal, fonte, banco, prog);
}

JNI(void, limparCanal)(JNIEnv*, jobject, jint canal) {
    std::shared_lock<std::shared_mutex> l(synthMtx);
    if (!synth || canal < 0 || canal > 15) return;
    canalFonte[canal].store(-1, std::memory_order_relaxed);
    canalBanco[canal].store(0, std::memory_order_relaxed);
    fluid_synth_unset_program(synth, canal);
}

JNI(void, ganho)(JNIEnv*, jobject, jfloat g) {
    std::shared_lock<std::shared_mutex> l(synthMtx);
    if (synth) fluid_synth_set_gain(synth, g);
}

JNI(void, definirPolifonia)(JNIEnv*, jobject, jint polifonia) {
    std::shared_lock<std::shared_mutex> l(synthMtx);
    if (synth) fluid_synth_set_polyphony(synth, std::clamp((int)polifonia, 16, 4096));
}

JNI(void, definirInterpolacao)(JNIEnv*, jobject, jint metodo) {
    std::shared_lock<std::shared_mutex> l(synthMtx);
    if (synth) fluid_synth_set_interp_method(synth, -1, (int)metodo);
}

// Reverb é uma unidade de efeito global do FluidSynth (fx_group -1 = todos os grupos).
JNI(void, reverb)(JNIEnv*, jobject, jboolean ligado, jfloat sala, jfloat amort, jfloat larg, jfloat nivel) {
    std::shared_lock<std::shared_mutex> l(synthMtx);
    if (!synth) return;
    reverbGlobalPermitido.store(ligado == JNI_TRUE, std::memory_order_relaxed);
    fluid_synth_set_reverb_group_roomsize(synth, -1, sala);
    fluid_synth_set_reverb_group_damp(synth, -1, amort);
    fluid_synth_set_reverb_group_width(synth, -1, larg);
    fluid_synth_set_reverb_group_level(synth, -1, nivel);
    atualizarReverbGlobal(synth);
}

// Chamadas só de diagnóstico, feitas pela thread principal: try_lock para a tela nunca esperar
// (por exemplo, enquanto o sintetizador está sendo recriado).
JNI(jdouble, cpuLoad)(JNIEnv*, jobject) {
    std::shared_lock<std::shared_mutex> l(synthMtx, std::try_to_lock);
    return (l.owns_lock() && synth) ? fluid_synth_get_cpu_load(synth) : 0.0;
}

JNI(jint, vozesAtivas)(JNIEnv*, jobject) {
    std::shared_lock<std::shared_mutex> l(synthMtx, std::try_to_lock);
    return (l.owns_lock() && synth) ? fluid_synth_get_active_voice_count(synth) : 0;
}

// Lê só as variáveis atômicas (mantidas em tratar/syncCcCanal/syncTodosCc): não toca no synth,
// então a thread principal nunca disputa o lock interno do FluidSynth com a thread de áudio.
JNI(void, lerCcCanais)(JNIEnv* e, jobject, jintArray volOut, jintArray revOut, jintArray cc29Out, jintArray cc30Out, jintArray cc31Out) {
    jint v[16], r[16], c29[16], c30[16], c31[16];
    for (int i = 0; i < 16; i++) {
        v[i] = canalVolume[i].load(std::memory_order_relaxed);
        r[i] = canalReverb[i].load(std::memory_order_relaxed);
        c29[i] = canalCc29[i].load(std::memory_order_relaxed);
        c30[i] = canalCc30[i].load(std::memory_order_relaxed);
        c31[i] = canalCc31[i].load(std::memory_order_relaxed);
    }
    e->SetIntArrayRegion(volOut, 0, 16, v);
    e->SetIntArrayRegion(revOut, 0, 16, r);
    e->SetIntArrayRegion(cc29Out, 0, 16, c29);
    e->SetIntArrayRegion(cc30Out, 0, 16, c30);
    e->SetIntArrayRegion(cc31Out, 0, 16, c31);
}

static int tratar(int st, int a, int b) {
    int ch = st & 15;
    int ccMudou = 0;
    switch (st & 0xF0) {
        case 0x80: fluid_synth_noteoff(synth, ch, a); break;
        case 0x90: if (b) fluid_synth_noteon(synth, ch, a, b); else fluid_synth_noteoff(synth, ch, a); break;
        case 0xA0: fluid_synth_key_pressure(synth, ch, a, b); break;
        case 0xB0:
            // CC0 do teclado não pode tirar o canal 10 do banco 128 (kit de bateria escolhido na tela)
            if (a == 0 && !(ch == 9 && canalBanco[9].load(std::memory_order_relaxed) == 128))
                canalBanco[ch].store(b, std::memory_order_relaxed);
            fluid_synth_cc(synth, ch, a, b);
            if (a == 7) {
                canalVolume[ch].store(b & 0x7F, std::memory_order_relaxed);
                ccMudou |= (1 << ch);
            } else if (a == 29) {
                canalCc29[ch].store(b & 0x7F, std::memory_order_relaxed);
                ccMudou |= (1 << ch);
            } else if (a == 30) {
                canalCc30[ch].store(b & 0x7F, std::memory_order_relaxed);
                ccMudou |= (1 << ch);
            } else if (a == 31) {
                const int valor = b & 0x7F;
                // CC 31 também segue para o synth acima (moduladores do SoundFont). Controladores repetem o mesmo
                // valor a cada pacote: só mexe no filtro quando o valor muda.
                if (canalCc31[ch].exchange(valor, std::memory_order_relaxed) != valor)
                    atualizarHpfCanal(synth, ch, valor);
                ccMudou |= (1 << ch);
            } else if (a == 91) {
                const int envio = b & 0x7F;
                canalReverb[ch].store(envio, std::memory_order_relaxed);
                // CC 91 só muda o envio deste canal. O liga/desliga global do efeito depende exclusivamente do
                // toggle da interface (JNI reverb) e é reafirmado no CC 121; repetir a chamada a cada CC 91 só
                // tomaria o lock do sintetizador à toa no caminho da nota.
                ccMudou |= (1 << ch);
            } else if (a == 121) {
                syncCcCanal(synth, ch);
                // Reset All Controllers zera o CC 31 no FluidSynth: o HPF acompanha (desliga em etapas).
                if (canalCc31[ch].load(std::memory_order_relaxed) >= 0) {
                    canalCc31[ch].store(0, std::memory_order_relaxed);
                    atualizarHpfCanal(synth, ch, 0);
                }
                atualizarReverbGlobal(synth);
                ccMudou |= (1 << ch);
            }
            break;
        case 0xC0: { // program change vindo do teclado: mantém o SoundFont escolhido no canal
            int f = canalFonte[ch].load(std::memory_order_relaxed);
            int bk = canalBanco[ch].load(std::memory_order_relaxed);
            if (f >= 0) fluid_synth_program_select(synth, ch, f, bk, a);
            else fluid_synth_program_change(synth, ch, a);
            break;
        }
        case 0xD0: fluid_synth_channel_pressure(synth, ch, a); break;
        case 0xE0: fluid_synth_pitch_bend(synth, ch, (b << 7) | a); break;
    }
    return ccMudou;
}

JNI(void, definirEstatisticasMidi)(JNIEnv*, jobject, jboolean ativo) {
    estatMidiAtiva.store(ativo != JNI_FALSE, std::memory_order_relaxed);
}

// Contadores acumulados desde o início do processo (o Kotlin calcula a média móvel). Só lê atômicas.
JNI(void, lerEstatisticasMidi)(JNIEnv* e, jobject, jlongArray saida) {
    if (!saida || e->GetArrayLength(saida) < 5) return;
    jlong v[5];
    for (int i = 0; i < 5; i++) v[i] = (jlong)estatMidi[i].load(std::memory_order_relaxed);
    e->SetLongArrayRegion(saida, 0, 5, v);
}

// Injeta um CC direto no sintetizador, SEM passar pelo parser MIDI. Usado pelo app (envio de reverb): se
// passasse pelo parser, uma mensagem do teclado que chegou dividida em dois pacotes seria corrompida
// (o status injetado viraria o running status dos bytes restantes).
JNI(void, enviarCc)(JNIEnv*, jobject, jint canal, jint cc, jint valor) {
    std::shared_lock<std::shared_mutex> l(synthMtx);
    if (!synth || canal < 0 || canal > 15 || cc < 0 || cc > 127) return;
    tratar(0xB0 | canal, cc, std::clamp((int)valor, 0, 127));
}

// Silencia todas as notas (usado ao parar o driver AudioTrack). Também fora do parser MIDI.
JNI(void, silenciar)(JNIEnv*, jobject) {
    std::shared_lock<std::shared_mutex> l(synthMtx);
    if (synth) fluid_synth_all_sounds_off(synth, -1);
}

// Parser MIDI byte a byte. Chamar com synthMtx (compartilhado) e midiParserMtx já travados.
// Preserva running status e mensagens divididas entre pacotes; ignora tempo real; trata SysEx.
static int processarMidi(const uint8_t* d, int n) {
    int ccMudou = 0;
    for (int i = 0; i < n; i++) {
        const uint8_t b = d[i];
        if (b >= 0xF8) continue; // bytes de tempo real podem aparecer entre os dados de uma mensagem

        if (midiInSysEx) {
            if (b == 0xF7) {
                contarMidi(4);
                if (!midiDiscardSysEx && !midiSysEx.empty() && !sysexDeReset(midiSysEx)) {
                    fluid_synth_sysex(synth, (const char*)midiSysEx.data(), (int)midiSysEx.size(),
                                      nullptr, nullptr, nullptr, 0);
                    syncTodosCc(synth);
                    ccMudou |= 0xFFFF;
                }
                midiSysEx.clear();
                midiInSysEx = false;
                midiDiscardSysEx = false;
            } else if (b & 0x80) {
                // Qualquer outro status no meio de um SysEx o interrompe (o F7 se perdeu): descarta o SysEx
                // incompleto e processa o byte como início de uma mensagem normal (senão ficaria preso).
                midiSysEx.clear();
                midiInSysEx = false;
                midiDiscardSysEx = false;
                midiDataCount = 0;
                if (b == 0xF0) {
                    midiRunningStatus = 0;
                    midiInSysEx = true;
                } else {
                    midiRunningStatus = b < 0xF0 ? b : 0;
                }
            } else if (!midiDiscardSysEx) {
                constexpr size_t MAX_SYSEX_BYTES = 256u * 1024u;
                if (midiSysEx.size() < MAX_SYSEX_BYTES) midiSysEx.push_back(b);
                else {
                    midiSysEx.clear();
                    midiDiscardSysEx = true;
                }
            }
            continue;
        }

        if (b == 0xF0) {
            midiRunningStatus = 0;
            midiDataCount = 0;
            midiSysEx.clear();
            midiInSysEx = true;
            midiDiscardSysEx = false;
            continue;
        }
        if (b & 0x80) {
            midiDataCount = 0;
            midiRunningStatus = b < 0xF0 ? b : 0;
            continue;
        }
        if (!midiRunningStatus) continue;

        const int need = ((midiRunningStatus & 0xF0) == 0xC0 ||
                          (midiRunningStatus & 0xF0) == 0xD0) ? 1 : 2;
        midiData[midiDataCount++] = b;
        if (midiDataCount == need) {
            contarMidi(tipoMidi(midiRunningStatus));
            ccMudou |= tratar(midiRunningStatus, midiData[0], need == 2 ? midiData[1] : 0);
            midiDataCount = 0;
        }
    }
    return ccMudou;
}

JNI(jint, midi)(JNIEnv* e, jobject, jbyteArray arr, jint off, jint n) {
    if (!arr || n <= 0 || off < 0) return 0;
    std::shared_lock<std::shared_mutex> l(synthMtx);
    if (!synth) return 0;
    std::lock_guard<std::mutex> parserLock(midiParserMtx);
    try {
        uint8_t stackBuf[256];
        std::vector<uint8_t> heapBuf;
        uint8_t* d = stackBuf;
        if (n > (jint)sizeof(stackBuf)) {
            heapBuf.resize((size_t)n);
            d = heapBuf.data();
        }
        e->GetByteArrayRegion(arr, off, n, reinterpret_cast<jbyte*>(d));
        if (e->ExceptionCheck()) {
            e->ExceptionClear();   // índices inválidos: descarta o pacote sem propagar exceção
            return 0;
        }
        return processarMidi(d, (int)n);
    } catch (...) {
        // falta de memória etc.: perde este pacote, mas o parser volta ao estado limpo e o app continua vivo
        midiRunningStatus = 0;
        midiDataCount = 0;
        midiInSysEx = false;
        midiDiscardSysEx = false;
        midiSysEx.clear();
        return 0;
    }
}

JNI(void, renderizar)(JNIEnv* e, jobject, jobject buf, jint frames) {
    std::shared_lock<std::shared_mutex> l(synthMtx);
    float* p = (float*)e->GetDirectBufferAddress(buf);
    if (!p || frames <= 0) return;
    if (synth) fluid_synth_write_float(synth, frames, p, 0, 2, p, 1, 2);   // L/R intercalados
    else memset(p, 0, frames * 2 * sizeof(float));
}
