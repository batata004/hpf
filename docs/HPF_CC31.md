# HPF por canal — CC31

## Por que o desligamento é gradual

O HPF é o filtro IIR customizado do FluidSynth, aplicado por voz. Durante os testes, mudar o CC31 de um valor
positivo diretamente para zero enquanto uma nota longa tocava produzia um estalo e deixava o timbre mais brilhante,
com menos grave. A mesma nota iniciada depois, já com CC31 em zero, soava corretamente. Isso mostrou que o problema
estava na mudança do filtro de vozes que já estavam tocando, não no estado inicial do canal.

Um `Q=0` imediato com `FLUID_IIR_Q_ZERO_OFF` pede bypass, mas essa mudança abrupta não foi transparente para as
vozes ativas no teste real. A solução validada pelo usuário é baixar o cutoff em cinco passos de 5 ms, esperar
40 ms e só aplicar `Q=0` quando o canal não tiver vozes em execução. A consulta inclui vozes em release. Se um CC31
positivo chegar durante a descida, o desligamento pendente é cancelado. CC121 também zera o estado acompanhado pelo
app e inicia o mesmo desligamento gradual.

## O que CC31=0 significa durante uma nota longa

CC31=0 inicia o desligamento, mas não significa bypass seco imediato enquanto ainda houver vozes no canal. Durante
esse período, o HPF fica no cutoff mínimo disponível; depois que todas as vozes terminam, o filtro passa a bypass.
Uma nota sustentada ou um pad contínuo pode, portanto, manter o filtro no mínimo até receber note-off e terminar sua
cauda. Esse compromisso foi escolhido para evitar o estalo observado no bypass imediato.

Embora a fórmula original do controle começasse em aproximadamente 8,176 Hz, o IIR do FluidSynth 2.6.3 limita o
cutoff a `FRES_MIN = 1500` cents absolutos, aproximadamente 19,45 Hz. O código mapeia CC31=1 a esse limite real e
CC31=127 a 1000 Hz. Não documentar 8 Hz como cutoff efetivamente realizável: o FluidSynth o eleva ao limite.

## Desempenho e ressalvas

- A mudança não cria buffers de áudio nem acrescenta processamento de transição por amostra. A descida e a
  sondagem ocorrem numa thread de fundo criada sob demanda; o caminho de renderização não foi alterado. Quando o
  HPF está ativo, o IIR do próprio FluidSynth processa as vozes filtradas como parte do DSP normal.
- Canais que nunca ativaram o HPF não recebem alterações de cutoff/Q.
- CC31 continua sendo encaminhado ao FluidSynth para preservar moduladores personalizados do SoundFont. Se algum
  SoundFont usar CC31 para outro destino, esse efeito também poderá ocorrer; o CC não é filtrado pelo app.
- `fluid_synth_get_voicelist` é usado para detectar vozes e caudas. A documentação do FluidSynth diz que essa função
  deve ser chamada na thread de síntese e que os ponteiros de voz só são garantidos até a próxima iteração de áudio.
  O worker mantém o lock do app contra destruição/recriação do synth, mas esse lock não para o renderizador. Esta é
  uma ressalva de concorrência a reavaliar se a arquitetura de áudio mudar; para garantia estrita, a consulta deve
  ser executada no contexto de síntese (ou substituída por um mecanismo seguro equivalente).
- Se a criação da thread falhar, o código deixa o HPF no cutoff mínimo em vez de aplicar um bypass abrupto. Nesse
  caso raro, o canal pode permanecer levemente filtrado até um CC31 positivo ou a recriação do synth.
- Bypass seco instantâneo, sem estalo em áudio já filtrado, exige uma transição suave do sinal ou acesso seguro ao
  estado das vozes. Não remover a espera de vozes sem testar novamente pads longos e caudas de release.

## Constantes relevantes

Os tempos e o comportamento de espera estão no bloco HPF de `app/src/main/cpp/native.cpp`:

- `HPF_PASSOS_DESCIDA`: quantidade de passos do cutoff.
- `HPF_PASSO_MS`: intervalo entre passos.
- `HPF_ESPERA_FINAL_MS`: tempo para a interpolação do FluidSynth após a descida.
- `HPF_SONDAGEM_MS`: intervalo entre consultas de vozes durante a espera.
- `HPF_BYPASS_SOMENTE_COM_CANAL_VAZIO`: mantém o filtro mínimo até o canal esvaziar quando verdadeiro.

Não diminuir a sondagem sem necessidade: o worker só acorda durante desligamentos pendentes; uma sondagem mais
rápida não reduz latência de nota nem de renderização.
