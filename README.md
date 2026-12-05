# FluidSynth Personalizado

Sintetizador SoundFont (FluidSynth 2.6.3) para Android, controlado por outro app via MIDI.

- **Porta MIDI IN "FluidSynth Personalizado"**: o Android anuncia a porta para todos os apps desde que este app
  está instalado (não precisa abrir nem "ligar" nada). Quando um app MIDI abre a porta, o sistema inicia o
  serviço, o áudio liga sozinho e a tela mostra "App MIDI conectado".
- Importa vários `.sf2` / `.sf3`; escolhe SoundFont + instrumento para cada um dos 16 canais MIDI
- Reverb global: liga/desliga, sala, amortecimento, intensidade de estéreo, nível e envio (CC 91) nos 16 canais
- Tudo (SoundFonts, canais, reverb, volume) fica salvo

## Gerar o APK
Suba o projeto (com a pasta `.github`) para um repositório **privado** no GitHub; a aba Actions gera o APK
(artifact `INSTALADOR`). A assinatura usa `app/chave.keystore`, então cada APK novo instala por cima do anterior.

## Notas
- Canal 10 (índice 9): escolha um preset de banco 128 (kit de bateria).
- Program Change recebido troca o programa dentro do SoundFont escolhido no canal.
- Mudou o que o app anuncia (nome/porta)? Alguns apps só releem a lista de dispositivos MIDI ao reabrir.

## Otimizações (v0.3)
- Build **release** com R8 (o workflow agora roda `assembleRelease`; mesma keystore, instala por cima).
  Se algum dia o release der problema, volte para debug: `assembleDebug` e `apk/debug/*.apk` no `build.yml`.
- SoundFonts: a lista de instrumentos fica em cache (`presets_cache.json`); só os SoundFonts usados por algum canal
  são carregados na RAM. Os outros carregam na hora em que você escolhe um instrumento deles.
- Sliders de volume/reverb não gravam mais no disco a cada movimento (só ao soltar) e não chamam o synth na thread principal.
- A tela mostra "CPU x% • n vozes" (se a CPU ficar perto de 100% quando trava, o gargalo é o DSP; aumente os buffers/reduza polifonia).

## Comportamento dos canais e reverb (v0.4)
- Remover um SoundFont **não** limpa os canais: ficam com `⚠ banco:preset nome • arquivo` no estilo de canal vazio.
  Ao importar um SoundFont, os canais com ⚠ são religados automaticamente se ele tiver um instrumento com
  exatamente o mesmo nome, banco e preset.
- Canal com instrumento carregado aparece com cores invertidas.
- Reverb sempre abre com: sala 0.8, amortecimento 0, intensidade de estéreo 0, nível 0.2 (o reverb sempre abre ligado e recolhido).

## Estabilidade e build (v0.4.1)
- O fallback AudioTrack agora completa escritas parciais e interrompe a escrita bloqueante antes de encerrar sua thread.
- Se o AudioTrack falhar durante a execução, o motor tenta recuperá-lo com intervalo crescente entre tentativas.
- O parser MIDI preserva mensagens divididas entre pacotes e running status, inclusive bytes de tempo real intercalados.
- Dependências de build atualizadas; FluidSynth 2.6.3 permanece como a versão nativa incluída no app.
- Build para Android SDK 37.1 e NDK 28.2. O `targetSdk` permanece em 35 e o `minSdk` em 26, mantendo instalação no Android 14 (API 34) sem adotar automaticamente mudanças de execução do Android 17.

## Revisão de estabilidade e latência (v0.5.0)
Correções (nenhuma muda o caminho de áudio/MIDI em tempo real):
- Remover/substituir um SoundFont não reatribui mais os presets de todos os canais (`reset_presets=0`). Antes, um canal
  marcado com ⚠ podia soar com o instrumento de OUTRO SoundFont, e os demais canais trocavam por instantes.
- Serviço do botão flutuante chama `startForeground` antes de qualquer `stopSelf` (evita o crash
  "did not then call startForeground" quando a permissão de sobreposição some).
- `MainActivity` não é mais recriada ao girar a tela/mudar teclado ou tema (fechava diálogos e podia interromper uma importação).
- Atualização dos CC mostrados na tela: só com a tela visível e agrupada (~30x/s) — um knob girando não ocupa a thread principal.
- Polifonia e interpolação deixaram de chamar o sintetizador na thread principal.
- Ao recriar o sintetizador, os últimos CC 29/30 mostrados voltam para "-".
- Proteções no nativo: nome de preset nulo e buffer inválido no fallback AudioTrack não derrubam mais o app.
- Chorus removido por completo do código (nativo, Kotlin e preferências).

Build:
- AGP 9.5.3, Gradle 9.8.2 (9.8.1 corrigiu falhas de segurança; AGP 9.5 exige Gradle ≥ 9.6), Kotlin 2.4.21, Compose BOM 2026.11.01,
  FluidSynth 2.6.3 (já eram as versões mais recentes verificadas em 01/12/2026, exceto AGP/Gradle).
- Workflow: `actions/checkout@v7`, `actions/upload-artifact@v7`, `gradle/actions/setup-gradle@v6` (cache `basic`, open source),
  build cancelado se um push novo chegar, e falha se o APK não for gerado.

Gravação: o botão REC usa AudioPlaybackCapture do Android filtrado pelo UID deste app. A saída continua no driver
selecionado em Desempenho e latência. A primeira gravação pede permissão de microfone e autorização de captura do Android;
a sessão autorizada fica ativa para reutilização entre clipes até ser encerrada pelo usuário/sistema ou o processo terminar.
O Android 10 ou superior é necessário.

## Revisão de estabilidade e latência (v0.6.0)
Nenhuma alteração mexe nas configurações de áudio (Oboe/buffers/polifonia continuam iguais).
- **Parser MIDI**: o envio de reverb (CC 91) e o "silenciar" ao parar o AudioTrack passavam pelo mesmo parser MIDI
  que recebe o teclado. Se uma mensagem do teclado chegasse dividida em dois pacotes, a injeção corrompia o running
  status e a nota se perdia (ou virava CC no canal 16). Agora usam `Native.enviarCc` / `Native.silenciar`, que falam
  direto com o sintetizador.
- **SysEx de reset ignorado**: GM On/Off, GM2 On, GS Reset e XG System On fazem o FluidSynth zerar instrumento e
  controles de todos os canais. Um app MIDI que os envie no começo de uma música apagaria os instrumentos escolhidos
  na tela. Os demais SysEx (ex.: volume master) continuam passando. Para voltar ao comportamento antigo, faça
  `sysexDeReset` retornar `false` em `native.cpp`.
- **SysEx sem F7**: antes, se o byte final se perdesse, o parser ficava preso e engolia as notas seguintes. Agora
  qualquer status MIDI encerra o SysEx incompleto (como manda a especificação).
- **Latência da entrada MIDI**: a thread do sistema que entrega cada nota (`onSend`) passa a rodar com prioridade de áudio.
- **Proteções JNI**: entradas nulas/índices inválidos e exceções C++ (falta de memória, falha ao criar thread) não
  derrubam mais o app; `cpuLoad`/`vozesAtivas` (chamadas pela tela) usam `try_lock` e nunca esperam o sintetizador.
- **Inicialização**: preferência corrompida ou propriedade de áudio ausente não impedem mais o sintetizador de iniciar.
- **AudioTrack**: `pararInterno` espera a thread por no máximo 1,5 s (antes podia travar o motor para sempre).
- **Gravação**: agora usa `AudioPlaybackCapture`/`AudioRecord` para capturar somente o UID do app. A rota REC não força
  AudioTrack e não reinicia o driver selecionado. Os arquivos WAV são PCM estéreo de 16 bits.
- O estado "conectado" do Compose passa a ser alterado sempre na thread principal.

Verificação: o parser MIDI nativo foi compilado no PC (ASan/UBSan) com um FluidSynth simulado e 26 casos de teste
(running status, mensagens divididas, tempo real intercalado, SysEx, entradas inválidas). Versões do AGP, Gradle, Kotlin,
Compose, NDK, FluidSynth 2.6.3 e das ações do workflow foram conferidas e permanecem as mais recentes.

## Escuta da porta, estatísticas e correções (v0.6.1)
Novidades no cartão **Porta MIDI IN**:
- **Interruptor de escuta**: o app sempre inicia escutando (o estado não é gravado). Desligado, tudo que chega na porta é
  descartado e o áudio é parado (libera CPU e o dispositivo de áudio); a porta continua anunciada para os outros apps,
  então elas não somem da lista deles. Ao religar, o áudio volta se algum app estiver com a porta aberta.
- **Exibir estatísticas** (começa desligado): CPU, vozes e **mensagens MIDI por segundo** (média dos últimos ~3 s, separada em
  notas, pitch bend, pressão/aftertouch, CC e outras). Com o botão desligado ou a tela oculta não há polling nem contagem no nativo.

Correções:
- **Substituir um SoundFont é transacional**: o arquivo anterior fica guardado (`.bak`) e só é apagado depois que o novo carrega.
  Se o novo for inválido ou algo falhar no meio, o anterior volta e os canais são religados. A tela avisa o que aconteceu.
- **Fallback AudioTrack**: cada execução tem um número de sessão; uma thread antiga que demore a sair não continua tocando por cima
  da nova, e a nova espera até 3 s pela antiga antes de abrir outro track.
- **Falha ao criar o sintetizador**: o resultado de `Native.init` agora é tratado. Tenta de novo com valores conservadores
  (taxa nativa, polifonia 128, 1 núcleo, interpolação linear); se ainda falhar, a tela mostra o erro com "Tentar novamente"
  e o motor de áudio não é iniciado sem sintetizador. Também corrigido um vazamento de memória nesse caminho.


## Limpeza e otimização (v0.6.2)
Sem mudança de comportamento no áudio: o app continua abrindo sempre com os padrões de baixa latência.
- **Código nativo**: removido o contador `ccVersao` (nunca era lido); o CC 91 não chama mais `fluid_synth_reverb_on` a cada mensagem
  (o liga/desliga global só depende do toggle da tela e do CC 121); includes não usados removidos.
- **Disco**: ganho e ajustes de Desempenho eram gravados em `SharedPreferences` mas nunca lidos (o app sempre abre com os padrões).
  Não são mais gravados; as chaves antigas são apagadas uma vez. Só canais, ordem dos SoundFonts e contador de gravações ficam salvos.
- **Bibliotecas**: removidas `libfluidsynth-assetloader.so` e `libvorbisfile.so` (nenhuma biblioteca ou código as usa; confirmado
  pelas dependências `NEEDED` de cada `.so`).
- **Código**: `Preset.nomeLower`/`codigo` (sem uso), checagem de API < 26 (minSdk já é 26) e callbacks vazios removidos;
  padrões de desempenho centralizados em constantes; `MainActivity.kt` dividido em um arquivo por cartão.
- **Tela**: aviso em roxo no topo de "Desempenho e latência" explicando que o driver Oboe ignora tamanho e quantidade de buffers.

## HPF por canal via CC31

O CC31 controla o HPF customizado por canal. O desligamento usa uma rampa e espera o canal ficar sem vozes para
evitar o estalo e a mudança de timbre percebidos ao zerar o controle durante notas sustentadas. Durante essa espera,
o filtro permanece no cutoff mínimo realizável pelo FluidSynth; portanto, CC31=0 não é bypass seco imediato até as
vozes do canal terminarem. Histórico, faixa real de frequência, trade-offs e ressalva de concorrência estão em
[`docs/HPF_CC31.md`](docs/HPF_CC31.md).
