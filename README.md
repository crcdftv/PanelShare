# PanelShare

Espelhamento de tela **peer-to-peer** entre dois painéis interativos Samsung WAF (Android 14) na mesma rede local.

- Sem servidor externo, sem internet, sem anúncios, sem Google Play Services.
- Transmissão direta por **socket TCP** na porta **5555** (com fallback automático para 5556… se a porta estiver ocupada).
- Codec **H.264 (AVC)** com `MediaCodec` (codificação/decodificação por hardware).
- **Descoberta automática de receptores** na rede (beacon UDP) — o transmissor lista quem já está esperando.
- **Presets de qualidade** selecionáveis (Alta até 4K / Média 1080p / Baixa 720p).
- Sem áudio, sem login, sem bibliotecas de terceiros.

---

## 1. Requisitos

| Item | Versão |
| --- | --- |
| Android Studio | Koala (2023.1.1) ou superior |
| Gradle | 8.7 (via wrapper) |
| Android Gradle Plugin | 8.5.2 |
| Kotlin | 1.9.24 |
| JDK | 17 (o próprio Android Studio já inclui o JBR 17) |
| compileSdk / targetSdk | 34 |
| minSdk | 26 |

O projeto **não possui nenhuma dependência externa** (nenhum AndroidX, nenhum repositório de terceiros): usa apenas `android.jar` e a biblioteca padrão do Kotlin.

---

## 2. Build

### Android Studio

1. `File > Open` e selecione a pasta raiz do projeto (a que contém `settings.gradle`).
2. Aguarde o Gradle Sync. Se o Android Studio pedir para instalar o SDK, aceite e instale a **API 34** e o **Build-Tools 34.0.0**.
3. `Build > Build Bundle(s) / APK(s) > Build APK(s)`.
4. O APK sai em:
   `app/build/outputs/apk/debug/app-debug.apk`
   (release assinado com a keystore de release, se `keystore.properties` existir: `app/build/outputs/apk/release/app-release.apk`)

### Linha de comando

```bash
cd PanelShare
export JAVA_HOME=/caminho/para/jdk-17
./gradlew assembleDebug        # APK debug
./gradlew assembleRelease      # APK release (assina com keystore.properties, se existir)
./gradlew clean installDebug   # instala no dispositivo conectado via adb
```

A versão é parametrizada (usada pelo CI):

```bash
./gradlew assembleRelease -PversionName=1.2.0 -PversionCode=10200
```

Sem as propriedades, valem os padrões de `app/build.gradle` (`1.2.1` / `10201`).
`versionCode` segue o padrão `major*10000 + minor*100 + patch`, sempre crescente.

Se o `gradle-wrapper.jar` não estiver presente, gere o wrapper com o Gradle instalado na máquina:

```bash
gradle wrapper --gradle-version 8.7
```

---

## 3. Instalação via sideload (fonte desconhecida)

1. Copie o APK (`app-debug.apk` ou `app-release.apk`) para o painel, por pendrive, cartão SD ou cabo USB.
2. No painel Android 14 abra **Configurações > Apps > Acesso especial a apps > Instalar apps desconhecidos**.
3. Escolha o aplicativo que fará a instalação (ex.: **Arquivos** ou **Meu Arquivo**) e ative **Permitir desta fonte**.
4. Abra o APK com o gerenciador de arquivos e confirme a instalação.

Via ADB (com o cabo de depuração habilitado no painel):

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

---

## 4. Como usar

### No painel RECEPTOR

1. Abra o PanelShare e toque em **RECEBER**.
2. A tela exibe, em fonte grande, o **endereço do painel** no formato `IP:porta` (ex.: `192.168.0.87:5555`) e o status `Aguardando conexão na porta 5555`.
3. Se a porta 5555 já estiver ocupada (o ADB do Android usa essa porta por padrão), o app **sobe automaticamente para a próxima porta livre** (5556, 5557…) e informa: `Porta 5555 em uso — usando 5556`. O IP exibido já vem com a porta correta.
4. Se o painel estiver com mais de uma interface de rede, os demais endereços aparecem logo abaixo.
5. Enquanto a tela RECEBER estiver aberta, o painel **anuncia-se automaticamente** na rede (beacon UDP) — o transmissor o listará em "Receptores disponíveis" sem precisar digitar o endereço.
6. A imagem do transmissor aparece em tela cheia. Toque na tela para mostrar/ocultar a barra de informações; o botão **SAIR** encerra o modo receptor.

### No painel TRANSMISSOR

1. Abra o PanelShare e toque em **TRANSMITIR**.
2. **Escolha a qualidade** no seletor:
   - **Alta — 4K**: melhor definição, captura em até 3840x2160 com taxa de bits alta (recomendado para telão via Ethernet).
   - **Média — 1080p**: equilíbrio entre qualidade e rede (bom para Wi-Fi).
   - **Baixa — 720p**: menor consumo de banda.
3. **Receptores disponíveis**: os painéis que já estão na tela RECEBER aparecem automaticamente na lista (ex.: `192.168.0.87:5555 — SM-T870`). **Toque em um deles para conectar na hora** — o endereço é preenchido e a conexão começa imediatamente. Se a lista estiver vazia (rede com isolamento de clientes), digite o endereço manualmente no formato `IP` ou `IP:porta`.
4. **Últimos destinos**: os endereços usados anteriormente ficam salvos no aparelho (até 6) e aparecem abaixo do campo de endereço — **toque em um para reconectar** sem digitar nada. Isso é o caminho rápido quando os painéis estão em sub-redes diferentes (o broadcast não atravessa roteador/VLAN).
5. **CONECTAR** é o caminho para o endereço digitado à mão; nos itens 3 e 4 o toque na linha já o aciona sozinho.
6. Na primeira conexão o Android exibe a permissão de captura de tela: aceite para autorizar o espelhamento.
7. O status acompanha a evolução: `Conectando…` → `Socket TCP conectado` → `Transmitindo imagem H.264`. Em caso de falha, o motivo real aparece no status e na notificação (ex.: `Erro: Não foi possível conectar em 192.168.0.87:5556 (Connection refused)`).
8. Assim que a imagem começa a circular, **o app se minimiza sozinho** para que você veja a TV. Reabra o PanelShare pelo ícone ou pela notificação para retomar o controle.
9. O botão **ENCERRAR** só aparece enquanto há uma transmissão ativa (ou use o **ENCERRAR** da notificação). Em ambos os casos a notificação é removida, o serviço para e a projeção é liberada. O botão **VOLTAR** também encerra a transmissão em andamento.

O **controle de toque permanece somente no painel transmissor**. O receptor é exclusivamente de visualização.

---

## 5. Arquitetura

```
PanelShare/
├── settings.gradle
├── build.gradle
├── gradle.properties
├── gradlew / gradlew.bat / gradle/wrapper/
├── README.md
└── app/
    ├── build.gradle
    ├── lint.xml
    ├── proguard-rules.pro
    └── src/main/
        ├── AndroidManifest.xml
        ├── java/com/panelshare/
        │   ├── MainActivity.kt        (tela inicial + painel do transmissor)
        │   ├── ReceiverActivity.kt    (servidor TCP + decoder + SurfaceView)
        │   ├── TransmitterService.kt  (ForegroundService, MediaProjection, encoder)
        │   ├── StreamProtocol.kt      (enquadramento dos pacotes de vídeo)
        │   ├── StreamStatus.kt        (estado compartilhado serviço ↔ atividade)
        │   ├── StreamQuality.kt       (presets de qualidade/resolução)
        │   └── PeerDiscovery.kt       (descoberta UDP de receptores na rede)
        └── res/
            ├── layout/activity_main.xml
            ├── layout/activity_receiver.xml
            ├── values/{strings,colors,themes}.xml
            ├── drawable/ic_stat_share.xml, ic_launcher_foreground.xml
            ├── mipmap-anydpi-v26/ic_launcher.xml, ic_launcher_round.xml
            └── xml/data_extraction_rules.xml
```

### Protocolo de transporte

Fluxo TCP contínuo. O primeiro pacote é o **cabeçalho do stream** (16 bytes):

| Offset | Tipo | Conteúdo |
| --- | --- | --- |
| 0 | int | magic `0x50534831` ("PSH1") |
| 4 | int | largura |
| 8 | int | altura |
| 12 | short | profile AVC |
| 14 | short | level AVC |

Depois disso trafegam **quadros** de 16 bytes de cabeçalho + payload:

| Offset | Tipo | Conteúdo |
| --- | --- | --- |
| 0 | byte | tipo: 0 = config codec, 1 = keyframe, 2 = delta, 3 = resolução, 4 = keepalive |
| 1 | byte | reservado |
| 2 | short | reservado |
| 4 | long | PTS em milissegundos |
| 12 | int | tamanho do payload |

- O payload do tipo 0 carrega os **SPS/PPS** (Annex-B) necessários para configurar o decoder.
- O payload do tipo 3 carrega largura/altura (8 bytes) e sinaliza troca de resolução (rotação da tela).
- O tipo 4 é um **heartbeat sem payload**: o transmissor o envia a cada 8 s quando não há quadros a enviar, para o roteador não derrubar a conexão ociosa e para o receptor saber que o link ainda está vivo. O receptor o descarta antes de chegar ao decoder.

### Transmissor

`TransmitterService` é um `ForegroundService` do tipo `mediaProjection`:

1. `startForeground()` é chamado **antes** de `MediaProjectionManager.getMediaProjection()` (exigência do Android 14).
2. `MediaProjection` + `VirtualDisplay` (com `VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR`) alimentam a `Surface` de entrada do `MediaCodec` (H.264, `COLOR_FormatSurface`).
3. A saída codificada é extraída com `dequeueOutputBuffer` e enviada ao `Socket` TCP. O **cabeçalho do stream** é gravado assim que o encoder é criado — antes de qualquer quadro sair — e regravado **a cada nova conexão**, para que ele seja sempre o primeiro byte do socket (o receptor só começa a decodificar depois de lê-lo).
4. Resolução alvo conforme o preset de qualidade (`StreamQuality`):

   | Preset | Teto de captura | Bits/pixel | Bitrate máximo |
   | --- | --- | --- | --- |
   | Alta | 3840x2160 | 0,18 | 40 Mbps |
   | Média | 1920x1080 | 0,15 | 20 Mbps |
   | Baixa | 1280x720 | 0,10 | 10 Mbps |

   A captura é escalada proporcionalmente (múltiplos do alinhamento do encoder); se o encoder não aceitar o tamanho, há fallback automático (75%, 50%, 37,5%, 25%). Bitrate = `largura × altura × fps × bits/pixel` (mínimo 4 Mbps); keyframe a cada 1 segundo.
5. Mudança de rotação é detectada em `MediaProjection.Callback.onConfigChanged()`: encoder e display virtual são recriados e o receptor recebe o pacote de nova resolução.
6. **Resiliência de conexão** (as três camadas que evitam o "congelou e não volta"):
   - `setKeepAlive(true)` no socket + heartbeat de 8 s quando ocioso — evita que o AP descarte a conexão por inatividade;
   - **watchdog de escrita**: se um `write()` ficar bloqueado por mais de 10 s (conexão meio-aberta não gera exceção, só trava), o socket é fechado para forçar a falha e acionar a reconexão;
   - **auto-reconexão**: a primeira exceção de I/O não encerra mais a transmissão — o serviço fecha o socket, espera 1,5 s e reconecta (até 12 tentativas seguidas; uma sessão estável por 60 s reinicia a contagem), reenviando o cabeçalho do stream e o SPS/PPS antes de retomar. Falhas de encoder/projeção não disparam reconexão (reconectar não resolveria).

### Descoberta de receptores

`PeerDiscovery` (singleton) usa **beacon UDP** na porta **5560** para que o transmissor encontre os receptores automaticamente:

1. Enquanto a tela RECEBER está aberta, o receptor envia a cada 2 segundos um datagrama `PSH1;<portaTCP>;<modelo>` para `255.255.255.255:5560` e para o broadcast de cada interface de rede (ex.: `172.168.0.255:5560`).
2. O transmissor escuta na mesma porta UDP e mantém uma tabela de pares (`IP → porta, modelo, última aparição`), removendo quem não anuncia há mais de 8 segundos.
3. A lista é exibida no painel transmissor; tocar em uma linha preenche o campo `IP:porta` e **conecta imediatamente**.
4. O modelo exibido é `Build.MODEL` (ex.: `SM-T870`), sem identificadores de hardware.
5. Se a porta UDP 5560 estiver ocupada ou a rede isolar clientes (AP com *client isolation*), a descoberta fica indisponível — a entrada manual de endereço continua funcionando normalmente.

### Receptor

`ReceiverActivity` abre um `ServerSocket` na porta **5555** em `0.0.0.0` (se a porta estiver em uso — típico do ADB — ele sobe para a próxima porta livre e informa a porta efetiva na tela):

1. O `accept()` roda **numa thread própria**: cada conexão é atendida em sua própria thread (`PanelShare-Client`), então uma conexão morta nunca impede o servidor de aceitar a próxima — ao chegar uma nova, a anterior é fechada e substituída na hora. Se uma exceção derrubar o `ServerSocket`, ele é **religado automaticamente** após 1 s: o receptor nunca fica mudo.
2. Logo após aceitar, o status passa a `Conectando ao transmissor…` e o decoder é sinalizado para **descartar o estado da sessão anterior** (decoder, `csd-0`/`csd-1` e parâmetros aplicados). Sem isso, os quadros da nova sessão eram comparados contra o estado antigo e descartados como corrompidos.
3. A leitura usa `soTimeout` de 20 s: sem nenhum byte nesse intervalo (heartbeat vem a cada 8 s), a conexão é considerada morta, o status volta para "Transmissor desconectado" e o servidor fica livre para uma nova conexão. Um watchdog adicional avisa "Sem sinal do transmissor" aos 12 s de silêncio, antes do corte.
4. O primeiro pacote lido é o **cabeçalho do stream** (resolução); sem ele válido, a conexão é recusada com `Fluxo recebido inválido`.
5. Ao receber a configuração do codec, cria o `MediaCodec` decoder e configura `csd-0`/`csd-1`.
6. Os quadros são decodificados e renderizados diretamente na `SurfaceView` (`releaseOutputBuffer(index, true)`).
7. Fila limitada (120 quadros): se a rede ficar lenta, quadros antigos são descartados em vez de acumular memória.
8. Ao receber nova resolução, o decoder é recriado com as novas dimensões.

---

## 6. Releases e atualização automática

O projeto publica sozinho. Um *push* de tag `vX.Y.Z` dispara o workflow
`.github/workflows/release.yml`, que:

1. monta a versão a partir da tag (`v1.2.0` → `versionName 1.2.0`, `versionCode 10200`);
2. assina o release com a keystore guardada nos *secrets* do repositório;
3. roda `assembleRelease` + `lintDebug`;
4. cria a **GitHub Release** com o APK anexado.

Para publicar:

```bash
git tag v1.2.0
git push origin v1.2.0
```

No painel, o app consulta `GET /releases/latest` ao abrir (no máximo uma vez a
cada 6 h, para não estourar o rate limit da API pública do GitHub) e, se houver
versão mais nova, exibe o diálogo **Nova versão disponível**. Ao tocar em
**ATUALIZAR** ele baixa o APK, abre o instalador do sistema e o usuário confirma.
O botão **Verificar atualizações** na tela inicial força a consulta; falhas de
rede são reportadas como tal, em vez de afirmar que o app está atualizado.

**A assinatura precisa ser sempre a mesma**: o Android recusa a atualização se o
APK novo tiver chave diferente. A keystore de release fica fora do repositório
(`~/Library/Android/keys/panelshare-release.keystore`) e só existe nos *secrets*
do GitHub — `KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`.

Builds locais de release usam `keystore.properties` na raiz (gitignorado); sem
esse arquivo, o `assembleRelease` cai para a assinatura de debug. Como a chave de
release é nova, os painéis que já estão com uma versão anterior assinada com a
chave de debug precisam de **uma única reinstalação** a partir da Release — depois
disso, as atualizações são automáticas.

---

## 7. Permissões

| Permissão | Motivo |
| --- | --- |
| `INTERNET` | Socket TCP com o outro painel |
| `ACCESS_NETWORK_STATE` | Verificação da conectividade local |
| `FOREGROUND_SERVICE` | Manter a captura ativa com o app em segundo plano |
| `FOREGROUND_SERVICE_MEDIA_PROJECTION` | Exigida no Android 14 para o serviço de captura |
| `POST_NOTIFICATIONS` | Exibir a notificação do foreground service (Android 13+) |
| `REQUEST_INSTALL_PACKAGES` | Instalar a atualização baixada (o sistema ainda pede a autorização "instalar apps desconhecidos") |

`RECORD_AUDIO` **não** é declarada: o aplicativo não captura áudio.

A permissão de captura de tela (`MediaProjection`) é solicitada pelo sistema via diálogo nativo ao clicar em **CONECTAR** na primeira transmissão.

---

## 8. Diagnóstico

**"Servidor encerrado: bind failed EADDRINUSE (Address already in use)"** — a porta **5555 já está em uso** no painel receptor. A causa mais comum é o **ADB via TCP**, que usa exatamente a porta 5555 (habilitado por `adb tcpip 5555` ou por configuração do fabricante no painel). O app já detecta isso e sobe para a próxima porta livre, mostrando `IP:porta` na tela do receptor — basta digitar o endereço completo no transmissor. Para liberar a 5555 no painel:

```bash
adb shell setprop service.adb.tcp.port -1
adb shell stop adbd && adb shell start adbd
```

**"Não foi possível conectar em IP:porta (Connection refused)"** — o endereço/porta está errado ou o receptor não está aberto na tela RECEBER. Confira:

- os dois painéis estão na mesma subnet (ex.: `192.168.0.x/24`);
- a rede não isola dispositivos (AP isolado/VLAN de visitantes bloqueiam tráfego entre clientes);
- a porta **5555/TCP** (ou a porta exibida) não está bloqueada por firewall;
- o painel receptor está com o app aberto na tela **RECEBER** (o `ServerSocket` só existe com a atividade em execução);
- no painel transmissor o endereço digitado é o do **receptor**, não o do próprio painel.

**Transmissor em `Transmitindo imagem H.264`, receptor parado em `Aguardando conexão`** — o cabeçalho do stream não chegou ao receptor. Rode os logs nos dois lados ao mesmo tempo:

```bash
adb logcat -s PanelShareTx PanelShareRx
```

Sequência esperada no transmissor: `session … start` → `connected IP:porta` → `header written WxH` → `first frame sent`. No receptor: `listening on port 5555` → `accepted IP:porta` → `header WxH` → `decoder configured WxH`. Qualquer lacuna nessa cadeia aponta o lado exato da falha. Se aparecer `Falha ao preparar a conexao aceita`, o erro foi no setup posterior ao `accept()` — a conexão é atendida mesmo assim, mas convém reportar o texto completo do erro.

**Imagem verde, congelada ou sem vídeo no receptor** — normalmente indica SPS/PPS não recebidos. Confirme que a permissão de captura foi concedida e que a notificação do foreground service aparece no transmissor.

**Imagem invertida/estranha após girar o painel** — o receptor recebe a nova resolução e recria o decoder automaticamente; se persistir, encerre e reinicie a transmissão.

**Vídeo preto / congelado ao reproduzir conteúdo protegido (YouTube, Netflix, Prime, Disney+, TikTok)** — não é falha do PanelShare: a plataforma aplica **DRM/Widevine** e a camada de hardware protegida do codificador **não pode ser capturada** via MediaProjection (não há surface acessível pela API de captura de tela). Conteúdo com DRM não sai do painel. Como contorno, teste com vídeo local (galeria) ou um player sem DRM. Em telões ou TVs com Chromecast isso já é resolvido pela própria plataforma; no espelhamento Android o acesso é limitado pelo próprio DRM.

**Após o desligar / bloquear a tela, a transmissão não retoma** — o Android pode encerrar o *MediaProjection* da tarefa quando a tela é desligada ou o dispositivo entra em modo de economia de energia/dormir. O app trata o fim da projeção (`onStop`) como encerramento de transmissão e remove a notificação, para o serviço e libera a projeção. Para retomar: basta reabrir a tela **TRANSMITIR** e reconectar.

**A imagem congela com o tempo e os dois lados ficam mudos** — era o comportamento antes das camadas de resiliência. Causa típica: o roteador descarta a conexão TCP por inatividade e a queda chega como conexão *meio-aberta* (nenhum lado recebe FIN/RST, então nenhum erro é reportado). Hoje: o transmissor mantém o link vivo com keepalive + heartbeat, detecta escrita bloqueada e **reconecta sozinho**; o receptor corta a leitura por timeout e volta a aceitar conexões. Sinais na tela/notificação: `Conexão caiu — reconectando (n/12)…` → `Reconectado — retomando a transmissão` (transmissor) e `Sem sinal do transmissor — aguardando dados…` (receptor). Se aparecer `Encoder sem produzir quadros`, a falha não é de rede — é a tela que parou de atualizar (conteúdo estático).

**Performance** — o gargalo usual é a rede Wi-Fi. Em um painel WAF, prefira **cabo Ethernet**; se usar Wi-Fi, o padrão 802.11ac/ax em 5 GHz reduz bastante a latência. Reduza a qualidade no seletor do transmissor (Alta → Média → Baixa) para diminuir a resolução e o bitrate.

**Lista de receptores vazia no transmissor** — a descoberta usa broadcast UDP (porta 5560). Verifique:

- os dois painéis estão na **mesma subnet** (ex.: `192.168.0.x/24`);
- a rede não isola clientes (AP com *client isolation* / VLAN de visitantes bloqueia broadcast entre dispositivos);
- o receptor está com a tela **RECEBER** aberta (só assim ele anuncia);
- o firewall não bloqueia **UDP 5556–5560**.

Se a rede isolar broadcast, digite o endereço manualmente no campo `IP:porta` — a transmissão funciona normalmente.

Logs:

```bash
adb logcat -s PanelShareTx PanelShareRx PanelShareDiscovery
```

---

## 9. Limitações conhecidas

- Apenas um receptor por vez: ao chegar uma conexão nova, a anterior é fechada e substituída imediatamente (o `accept()` nunca fica preso esperando a antiga).
- Sem áudio (por decisão de projeto).
- Sem criptografia nem autenticação — a rede local é considerado ambiente confiável.
- Sem renegocição automática de endereço IP: se o DHCP trocar o IP do receptor, atualize o campo no transmissor.
- Conteúdo com proteção **DRM/Widevine** (YouTube, Netflix, Prime, Disney+) não pode ser capturado via MediaProjection — a camada protegida do codificador não expõe surface para a API de captura de tela; o painel exibe o vídeo, mas não consegue codificá-lo a partir da camada protegida.
