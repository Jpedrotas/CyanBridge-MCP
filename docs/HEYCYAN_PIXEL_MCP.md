# CyanBridge-MCP no Pixel 7a

O APK variante inclui um servidor MCP Kotlin. O servidor usa o catálogo privado de ficheiros HeyCyan do próprio telefone. A autorização guarda referências aos itens, sem criar um segundo catálogo de ficheiros nem copiar o conteúdo. O [servidor Python para Windows e Linux](../mcp-server/README.md) continua disponível como alternativa.

## Usar no telefone

1. Abra as opções de partilha da app. Em **Privado** não há escuta MCP.
2. Em **Partilha manual**, selecione um ficheiro local e confirme **Disponibilizar no MCP**. A app mostra o endereço `http://127.0.0.1:<porta>/mcp` e permite copiar o token temporário para um cliente MCP no mesmo telefone. Use Streamable HTTP, com `Authorization: Bearer <token>`. O endereço não responde noutra máquina. A alternativa Python só recebe ficheiros confirmados manualmente na área de partilha.
3. Em **Sessão assistida**, confirme a autorização por 30 minutos. Com **Sincronização automática** ativada nos controlos HeyCyan, cada fotografia importada durante a sessão passa a estar disponível no MCP após a escrita atómica. O modo assistido não inclui o histórico, vídeos ou áudio automaticamente. O cliente tem de pedir a fotografia. A app não faz upload automático.
4. Use **Terminar partilha** para voltar ao modo privado sem interromper a importação dos óculos, ou **Terminar** na notificação para encerrar o serviço. A sessão apaga as autorizações em memória, fecha o listener e a ligação HTTP ativa e invalida o token. O processo não reabre a partilha após reinício.

A chave HMAC usada para derivar tokens efémeros fica no Android Keystore. O token de sessão fica em memória e só vai para a área de transferência, marcada como sensível, quando o utilizador pede. O servidor aceita apenas loopback, o Host exato, bearer válido e pedidos sem Origin. Cada sessão tem uma porta e um token novos. A validade é verificada com o relógio monotónico do Android. Nenhuma credencial OpenAI é pedida ou guardada nesta versão.

As seis ferramentas usam os mesmos nomes, argumentos e campos do servidor Python. O estado no Pixel é atual, em vez de um snapshot recebido do telefone. JPEG e PNG regressam como `ImageContent` com os bytes. HEIC, vídeo e áudio são devolvidos como recurso binário. O cliente recebe IDs opacos, sem caminhos locais. A negociação implementada é a de MCP 2025-11-25 e revisões anteriores recentes. O endpoint implementa pedidos POST stateless e respostas JSON, sem SSE autónomo.

## Acesso direto pelo ChatGPT

Em partilha manual é possível abrir um JPEG ou PNG na app oficial do ChatGPT, se instalada e compatível com a ação de partilha Android. A app concede acesso temporário a um único URI só de leitura e inicia a atividade com destino explícito ao pacote `com.openai.chatgpt`. O envio fica sob controlo do utilizador no ChatGPT. O ficheiro continua no catálogo do Pixel. Esta via dispensa computador e túnel e depende da aceitação do anexo pela versão instalada do ChatGPT.

O APK de debug inclui **Adicionar imagem de teste**. A ação importa um PNG sintético para o catálogo sem o autorizar automaticamente. Selecione-o manualmente e peça ao ChatGPT o código e a ordem das cores. Resultado esperado: **CB-PIXEL-7A**, vermelho, verde e azul. Este teste de receção ainda não foi executado em equipamento. [Imagem sintética](../android/CyanBridge/heycyan/src/test/resources/cyanbridge-pixel-test.png)

## Secure MCP Tunnel no Android ARM64

O release oficial v0.0.22 distribui binários para desktop e Linux ARM64. O binário Linux ARM64 não é a build Android. Nesta revisão, o código-fonte oficial do mesmo release compilou com Go 1.27.5, NDK r27c, `GOOS=android`, `GOARCH=arm64`, cgo e API 31. O ELF resultante usa `/system/bin/linker64`. Uma prova separada com `gomobile bind -target android/arm64 -androidapi 31` gerou um AAR de cerca de 15 MiB com `jni/arm64-v8a/libgojni.so`. O wrapper de prova constrói o SDK com `tunnelclient.New` e um transporte MCP em memória. Não chama `Start` ou `Run`. Os artefactos Go foram produzidos no executor e não integram o APK.

Para reproduzir, obtenha v0.0.22 no repositório oficial, verifique a origem do código e instale o Go e o NDK:

```bash
export GOOS=android GOARCH=arm64 CGO_ENABLED=1
export CC="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android31-clang"
go build -o tunnel-android-arm64 ./cmd/client
```

Para o AAR, instale `gomobile` e `gobind` de `golang.org/x/mobile` no commit `1141fba19917` e registe `gobind` como tool no módulo de prova. O wrapper exporta uma função simples que cria o par `mcp.NewInMemoryTransports()` e inicializa `tunnelclient.New` com o lado cliente. Compile com `GOFLAGS=-buildvcs=false gomobile bind -target android/arm64 -androidapi 31`, num módulo separado que depende de `github.com/openai/tunnel-client@v0.0.22`. O próximo teste deve ligar o SDK ao MCP Kotlin por loopback com bearer ou por adaptador em memória, e ligar cancelamento, reconexão e telemetria local ao ciclo de vida Android. A compilação não valida carregamento JNI, encaminhamento de chamadas ou funcionamento com o ecrã bloqueado. [Release do cliente oficial](https://github.com/openai/tunnel-client/releases/tag/v0.0.22) · [SDK Go](https://github.com/openai/tunnel-client#embed-as-a-go-sdk)

Um túnel real requer uma organização na OpenAI Platform, um workspace ChatGPT elegível para o conector por túnel, um ID de túnel e uma chave de execução. **Tunnels Read + Use** são necessárias para executar ou associar o túnel. A gestão requer **Read + Manage**. Reserve a chave administrativa para a gestão e mantenha-a fora do Pixel. As fontes consultadas não dão uma tarifa aplicável ao workspace do utilizador nem confirmam que o recurso está incluído na respetiva conta. A elegibilidade, eventuais custos do plano, faturação de chamadas à API usadas e tráfego móvel devem ser confirmados no workspace antes de qualquer ensaio real. Nesta revisão, nenhum recurso OpenAI foi criado e nenhuma chamada alojada foi efetuada. [Permissões oficiais](https://github.com/openai/tunnel-client/blob/main/docs/permissions.md) · [Configuração de conectores](https://github.com/openai/tunnel-client/blob/main/docs/connectors.md)

## Coexistência de redes, latência e energia

A importação HeyCyan continua a usar apenas o objeto Android `Network` devolvido para o hotspot dos óculos. Não altera a rota por omissão do processo. O MCP não depende de BLE ou da Internet para responder em loopback. O painel indica se o Android reporta uma rede por omissão validada. A app ChatGPT usa a sua própria ligação à Internet. Esta arquitetura permite testar a coexistência com dados móveis, mas o executor não tem um Pixel, um modem ou óculos para a comprovar.

A sessão do serviço de primeiro plano continua quando a atividade sai do ecrã. Uma perda BLE depois de uma ligação bem-sucedida tenta restabelecer a sessão até três vezes, com esperas de 3, 10 e 25 s. Uma paragem explícita cancela as tentativas. O servidor MCP local mantém a sessão durante uma perda da Internet. A app não mantém um wakelock permanente nem reinicia a partilha após o Android terminar o processo.

Validação recomendada no Pixel:

- Ative dados móveis, confirme o hotspot dos óculos e observe `adb shell dumpsys connectivity`. Compare a rede Wi-Fi do importador com a rede validada usada pela app ChatGPT.
- Importe com o ecrã ligado, depois bloqueado. Repita com economia de bateria. Corte e restaure BLE e os dados móveis separadamente. Confirme que uma paragem invalida o token e termina a escuta mesmo durante atividade.
- Tome amostras de `adb shell dumpsys batterystats <pacote>` em sessões do mesmo tempo, com o telefone desligado da alimentação. Compare privado, manual ocioso e assistido durante importação. Registe carga, rádio ativo e tempo de CPU. O consumo e a latência do ecrã bloqueado não foram medidos neste executor.
- Registe separadamente captura física, commit local, aprovação, leitura MCP e primeira leitura pelo ChatGPT. O ensaio JVM apenas cobre a recuperação em loopback do PNG sintético. Não use esse tempo como estimativa da latência até ao ChatGPT.

O APK de debug foi compilado em modo offline e a assinatura foi verificada. Passaram os 12 testes da variante Android e os dois testes de integração do servidor Python. O Gradle reutilizou o resultado dos 931 testes de portabilidade sem falhas. O teste JVM recuperou os 26 487 bytes da imagem sintética por MCP em cerca de 10 ms através de loopback, sem rádio ou túnel.
