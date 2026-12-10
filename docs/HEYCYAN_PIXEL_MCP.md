# CyanBridge-MCP no Pixel 7a

O APK variante inclui um servidor MCP Kotlin. O servidor usa o catálogo privado de ficheiros HeyCyan do próprio telefone. A autorização guarda referências aos itens, sem criar um segundo catálogo de ficheiros nem copiar o conteúdo. O [servidor Python para Windows e Linux](../mcp-server/README.md) continua disponível como alternativa.

## Usar no telefone

1. Abra as opções de partilha da app. Em **Privado** não há escuta MCP.
2. Em **Partilha manual**, selecione um ficheiro local e confirme **Disponibilizar no MCP**. A app mostra o endereço `http://127.0.0.1:<porta>/mcp` e permite copiar o token temporário para um cliente MCP no mesmo telefone. Use Streamable HTTP, com `Authorization: Bearer <token>`. O endereço não responde noutra máquina. A alternativa Python só recebe ficheiros confirmados manualmente na área de partilha.
3. Em **Sessão assistida**, confirme a autorização por 30 minutos. Com **Sincronização automática** ativada nos controlos HeyCyan, cada fotografia importada durante a sessão passa a estar disponível no MCP após a escrita atómica. O modo assistido não inclui o histórico, vídeos ou áudio automaticamente. O cliente tem de pedir a fotografia. A app não faz upload automático.
4. Em **Autorização permanente**, confirme o acesso sem prazo. Escolha separadamente **Retomar após reiniciar o Android** se quiser arranque automático após desbloquear o telefone. As novas fotos importadas e os ficheiros que aprovar neste modo ficam autorizados por ID. O Pixel mantém o original. O catálogo anterior ao consentimento só entra mediante seleção. As aprovações temporárias continuam a expirar e não passam para o modo permanente.
5. Se confirmar **Ligar à OpenAI** no modo permanente, a app memoriza a opção e pode retomar o túnel normal com as credenciais já guardadas. Desligar o túnel apaga essa opção. A ligação só retoma quando o Android reportar uma rede validada. A autorização de diagnóstico fica limitada à sessão em que foi pedida.
6. Use **Terminar partilha** para voltar ao modo privado, ou **Terminar** na notificação para encerrar o serviço. Ambos fecham os sockets, anulam o token e desativam o arranque automático. Os IDs aprovados permanecem localmente inativos e só voltam a ser oferecidos mediante nova autorização permanente. Um reinício recupera itens apenas se o ID, os metadados e o caminho privado ainda corresponderem ao ficheiro autorizado.

A chave HMAC usada para derivar tokens efémeros fica no Android Keystore. O token de sessão fica em memória e só vai para a área de transferência, marcada como sensível, quando o utilizador pede. O servidor aceita apenas loopback, o Host exato, bearer válido e pedidos sem Origin. Cada sessão tem uma porta e um token novos. A validade é verificada com o relógio monotónico do Android. A configuração OpenAI usa uma chave AES-GCM separada no Keystore e um ficheiro cifrado excluído de backups.

As seis ferramentas usam os mesmos nomes, argumentos e campos do servidor Python. O estado no Pixel é atual, em vez de um snapshot recebido do telefone. JPEG e PNG regressam como `ImageContent` com os bytes. HEIC, vídeo e áudio são devolvidos como recurso binário. O cliente recebe IDs opacos, sem caminhos locais. A negociação implementada é a de MCP 2025-11-25 e revisões anteriores recentes. O endpoint implementa pedidos POST stateless e respostas JSON, sem SSE autónomo.

## Acesso direto pelo ChatGPT

Em partilha manual é possível abrir um JPEG ou PNG na app oficial do ChatGPT, se instalada e compatível com a ação de partilha Android. A app concede acesso temporário a um único URI só de leitura e inicia a atividade com destino explícito ao pacote `com.openai.chatgpt`. O envio fica sob controlo do utilizador no ChatGPT. O ficheiro continua no catálogo do Pixel. Esta via dispensa computador e túnel e depende da aceitação do anexo pela versão instalada do ChatGPT.

O APK de debug inclui **Adicionar imagem de teste**. A ação importa um PNG sintético para o catálogo sem o autorizar automaticamente. Selecione-o manualmente e peça ao ChatGPT o código e a ordem das cores. Resultado esperado: **CB-PIXEL-7A**, vermelho, verde e azul. Este teste de receção ainda não foi executado em equipamento. [Imagem sintética](../android/CyanBridge/heycyan/src/main/assets/cyanbridge-pixel-test.png)

## Fotografias no ChatGPT

- **Texto e Live.** `get_latest_photo` continua a devolver os bytes da última fotografia autorizada por `ImageContent`. `list_media` permite percorrer o histórico autorizado e `get_media` lê o item selecionado por ID. Para câmaras com o formato HeyCyan de nome datado, a ordem usa a data de captura indicada no nome. Nos restantes casos usa a data de importação.
- **Apresentação em texto.** A ferramenta opcional `show_photo` usa um recurso MCP Apps `ui://` para tentar apresentar os mesmos bytes originais dentro da conversa. Pode receber um ID ou mostrar a última foto. O recurso é autocontido, sem URL público para a imagem nem chamadas externas. O servidor foi testado localmente. A renderização do widget no ChatGPT, incluindo no modo Live, continua por verificar.
- **Anexos e Biblioteca.** O suporte a imagens no resultado de uma ferramenta e a apresentação num widget não dão ao servidor um contrato oficial para guardar a imagem como anexo da conversa ativa ou na Biblioteca. Continua a ser possível experimentar **Abrir no ChatGPT** e anexar explicitamente pelo cliente. Uma operação nas APIs Files ou Responses usaria outro fluxo e não demonstra gravação na conversa atual ou na Biblioteca.
- **Captura automática.** A captura pode ficar disponível localmente sem novo toque no Pixel, mas não abre um turno no ChatGPT. O protocolo de ferramentas e o widget processam chamadas iniciadas pelo cliente. O método `ui/message` documentado depende de uma vista ativa e da política do host. Não é uma autorização para a app Android enviar fotografias em segundo plano ou injetar pedidos na conversa de voz ativa.

[Exemplo oficial OpenAI Apps SDK](https://github.com/openai/openai-apps-sdk-examples/blob/main/mcp_app_basics_node/src/server.ts) · [Especificação MCP Apps e mensagens do host](https://modelcontextprotocol.io/specification/2026-07-28) · [Extensão MCP Apps](https://github.com/modelcontextprotocol/ext-apps/blob/main/specification/2026-01-26/apps.mdx)

### Diagnóstico diário

O painel separa o estado dos óculos, da sincronização, do túnel e a contagem autorizada. O MCP distingue catálogo vazio, item sem autorização e item indisponível. Uma sessão expirada rejeita pedidos e mostra **Sessão expirada** no painel. Falhas de rede ou do plano de controlo são apresentadas no estado do túnel.

No Logcat, `CyanBridgeMedia` regista o instante monotónico em que recebeu o sinal BLE de captura, o tempo de importação e a disponibilização no catálogo. O relógio começa no aviso recebido pelo Pixel e pode incluir espera ou importação de outros ficheiros. O estado **Ligado** do túnel confirma uma consulta bem-sucedida ao plano de controlo. Nenhum destes tempos mede quando o ChatGPT mostrou a foto. Os registos não incluem nomes, fotografias ou credenciais.

O utilizador reportou à OpenAI que a chamada Live da app oficial Android termina quando o ecrã apaga, quando iniciada pelo botão de alimentação. Trate o encerramento da chamada e o estado do serviço/túnel CyanBridge como observações separadas. A revisão não altera o ciclo de vida da app ChatGPT.

## Secure MCP Tunnel no Android ARM64

O APK contém o SDK oficial da OpenAI v0.0.22, ligado por gomobile. O Go SDK usa Streamable HTTP autenticado contra uma porta loopback efémera criada para esta ligação. A app só inicia o SDK depois de confirmar **Ligar à OpenAI** ou **Ligar só com imagem de diagnóstico** numa sessão manual ou assistida. O modo privado mantém o túnel desligado. O destino do plano de controlo é fixo em HTTPS para a OpenAI. A app não cria um listener público.

### Compilar o AAR e o APK

Use Go 1.27.5, JDK 21, Android SDK e NDK r27c. Defina `ANDROID_HOME`, `ANDROID_NDK_HOME` e `JAVA_HOME` antes de correr, a partir de `android/CyanBridge`:

```bash
./heycyan/tunnel-bridge/build-aar.sh
./gradlew --configure-on-demand :heycyan:assembleDebug :heycyan:testDebugUnitTest :shared:portabilityTest
```

O script usa o módulo Go com versões fixas, gera o AAR ARM64 em `heycyan/libs` e inclui os avisos de licença no artefacto. O AAR é um produto do build e fica fora do Git. O APK gerado inclui o JNI. O teste Go pode ser corrido em `heycyan/tunnel-bridge` com `go test ./...`. O plano de controlo falso da OpenAI executa em loopback e verifica os bytes devolvidos por `get_latest_photo`. [Release oficial v0.0.22](https://github.com/openai/tunnel-client/releases/tag/v0.0.22)

### Configurar a conta e experimentar no Pixel

1. Na OpenAI Platform, escolha a organização e o workspace ChatGPT para o conector. Crie ou selecione um Secure MCP Tunnel em **Tunnels**. A gestão exige **Read + Manage**. Crie uma chave de execução de âmbito restrito com **Tunnels Read + Use** para o túnel. A associação do conector também exige essas permissões. A chave administrativa pertence à gestão da Platform. O Android rejeita o prefixo de chave administrativa conhecido, mas o tipo e o âmbito reais da credencial têm de ser assegurados na origem.
2. Em **CyanBridge-MCP no Pixel → Configurar túnel**, guarde o Tunnel ID e a Runtime API Key. A app mascara a chave e cifra os dois campos com AES-GCM pelo Android Keystore. **Apagar configuração guardada** remove a chave e o ficheiro cifrado. O valor da chave não aparece nos registos ou no painel após guardar.
3. Abra **Partilha manual** ou **Sessão assistida**. Primeiro use **Testar ligação local com imagem sintética**. Esta ação usa o SDK MCP Go e a ligação local, sem ativar um túnel. Quando autorizar um ensaio remoto, escolha **Ligar só com imagem de diagnóstico**. O catálogo desse modo contém apenas o PNG sintético, mesmo que existam fotografias pessoais autorizadas na sessão local.
4. Em **Definições → Apps/Conectores** do ChatGPT, use a criação de uma app MCP personalizada do workspace e escolha **Connection: Tunnel**. Selecione o mesmo túnel e instale a app apenas no âmbito autorizado. Verifique a descoberta das seis ferramentas. Comece por uma conversa de texto e peça `get_latest_photo` e o código e a ordem das cores. Resultado esperado para o diagnóstico: **CB-PIXEL-7A**, vermelho, verde, azul.
5. Depois de confirmar o diagnóstico, desligue o túnel sintético. Selecionar **Ligar à OpenAI** autoriza o acesso ao catálogo da sessão. Para testar sem tocar no telefone após a configuração inicial, deixe sessão assistida, sincronização automática e túnel ativos. Capture uma fotografia e peça a análise da última foto na conversa. Se a conversa de voz não oferecer a app ou pedir confirmação manual, o objetivo mãos-livres fica bloqueado pela disponibilidade ou política do ChatGPT. O utilizador validou a análise de imagens por `ImageContent` em texto e em voz no Pixel 7a, com a versão anterior. A entrega manual à app ChatGPT continua disponível.

O painel distingue arranque, disponibilidade do MCP loopback, rede em falta, primeira consulta bem-sucedida à OpenAI, erros e recuperação do SDK. O serviço de primeiro plano mantém o trabalho quando a atividade deixa de estar visível. O Go usa a rede por omissão do Android, e a app reinicia o cliente quando muda a rede por omissão validada. A importação HeyCyan mantém o seu socket na ligação local dos óculos. Encerrar o túnel fecha imediatamente o socket MCP dedicado e cancela o cliente Go. Terminar a sessão revoga também as autorizações locais. Dados que o cliente já recebeu não podem ser revogados retroativamente.

As fontes oficiais consultadas descrevem requisitos de acesso e limites, mas não confirmam uma tarifa de túnel para esta conta. Confirme a faturação do workspace e do plano na Platform antes do primeiro teste real. Chamadas à API pagas e dados móveis podem ter custo próprio. Não foi criado, ativado ou subscrito nenhum recurso real para esta revisão. [Permissões oficiais](https://github.com/openai/tunnel-client/blob/main/docs/permissions.md) · [Configuração e limites do conector](https://github.com/openai/tunnel-client/blob/main/docs/connectors.md) · [FAQ oficial sobre voz](https://help.openai.com/en/articles/8400625-voice-mode-faq)

## Coexistência de redes, latência e energia

A importação HeyCyan continua a usar apenas o objeto Android `Network` devolvido para o hotspot dos óculos. Não altera a rota por omissão do processo. O MCP não depende de BLE ou da Internet para responder em loopback. O túnel só consulta a OpenAI através da rede por omissão validada. O painel indica se o Android reporta uma rede por omissão validada. A app ChatGPT usa a sua própria ligação à Internet. Esta arquitetura permite testar a coexistência com dados móveis, mas o executor não tem um Pixel, um modem ou óculos para a comprovar.

A sessão do serviço de primeiro plano continua quando a atividade sai do ecrã. Uma perda BLE depois de uma ligação bem-sucedida tenta restabelecer a sessão até três vezes, com esperas de 3, 10 e 25 s. Uma paragem explícita cancela as tentativas. O servidor MCP local mantém a sessão durante uma perda da Internet. A app não mantém um wakelock permanente. Em modo permanente tenta voltar a ligar ao dispositivo BLE previamente escolhido, também após esgotar as três tentativas rápidas. Após um reinício do telefone, o arranque depende da autorização e de o Android permitir iniciar o serviço. Se o Android bloquear ou terminar o processo, abrir a app volta a aplicar a autorização guardada. Em Logcat, CyanBridgeTunnel regista latência até à escrita da resposta MCP local, tamanho por intervalo, duração da sessão, CPU, PSS e tráfego do UID quando suportado. Os contadores de recursos cobrem o processo ou UID e podem incluir a sincronização dos óculos. Os registos não incluem tokens, nomes de ficheiros ou conteúdo.

Validação recomendada no Pixel:

- Ative dados móveis, confirme o hotspot dos óculos e observe `adb shell dumpsys connectivity`. Compare a rede Wi-Fi do importador com a rede validada usada pela app ChatGPT.
- Importe com o ecrã ligado, depois bloqueado. Repita com economia de bateria. Corte e restaure BLE e os dados móveis separadamente. Confirme que uma paragem invalida o token e termina a escuta mesmo durante atividade.
- Tome amostras de `adb shell dumpsys batterystats <pacote>` em sessões do mesmo tempo, com o telefone desligado da alimentação. Compare privado, manual ocioso e assistido durante importação. Registe carga, rádio ativo e tempo de CPU. O consumo e a latência do ecrã bloqueado não foram medidos neste executor.
- Registe separadamente captura física, commit local, aprovação, leitura MCP e primeira leitura pelo ChatGPT. O ensaio JVM apenas cobre a recuperação em loopback do PNG sintético. Não use esse tempo como estimativa da latência até ao ChatGPT.

O APK de debug foi compilado em modo offline e a assinatura foi verificada. Passaram os 12 testes da variante Android e os dois testes de integração do servidor Python. O Gradle reutilizou o resultado dos 931 testes de portabilidade sem falhas. O teste JVM recuperou os 26 487 bytes da imagem sintética por MCP em cerca de 10 ms através de loopback, sem rádio ou túnel.

Na revisão com o SDK oficial integrado, passaram 13 testes Android, 2 testes Go com o plano de controlo simulado e 2 integrações Python. A suite de portabilidade manteve 931 testes sem falhas. O APK offline passou a verificação de assinatura e de alinhamento de 16 KiB, e o ELF ARM64 usa segmentos alinhados a 16 KiB. No teste Go, o SDK oficial devolveu ao plano de controlo simulado os bytes exatos do PNG sintético através do cliente MCP autenticado.

### Widget no Android nativo

No teste comunicado pelo utilizador, a versão anterior abriu a fotografia original através de **«Aberto: CyanBridge-MCP»** no ChatGPT Web. Na app ChatGPT Android, a mesma ferramenta executou sem mostrar a fotografia nem o controlo de expansão. A autorização permanente, 5G, `get_latest_photo`, `show_photo` e a receção dos bytes originais foram validados no Pixel 7a.

O recurso continua em `ui://`, com MIME `text/html;profile=mcp-app` e referência em `_meta.ui.resourceUri`, como no exemplo oficial da OpenAI. A revisão `photo-v2.html` declara `inline` e `fullscreen` em `ui/initialize`. Só oferece a sua própria ação de expansão quando o host anuncia o modo e respeita a resposta efetiva do host. Os resultados `ImageContent` continuam iguais. [Exemplo oficial de metadados](https://github.com/openai/openai-apps-sdk-examples/blob/18cc38e78a968712c357bacdc3c79fead5bfc6b4/mcp_app_basics_node/src/server.ts) · [Exemplo oficial de modos de apresentação](https://github.com/openai/openai-apps-sdk-examples/blob/18cc38e78a968712c357bacdc3c79fead5bfc6b4/src/request-display-mode/App.tsx) · [Especificação MCP Apps](https://github.com/modelcontextprotocol/ext-apps/blob/main/specification/2026-01-26/apps.mdx#display-modes)

O cliente decide se monta o widget e se mostra um ponto de entrada na conversa. Um botão dentro do HTML só pode pedir fullscreen depois de a vista ser montada. A amostra oficial demonstra como pedir a mudança de modo, mas não garante paridade entre Web e a app Android para conectores personalizados por túnel. A referência Web da OpenAI não estava acessível a partir do executor. A análise comparou as amostras oficiais publicadas com a especificação MCP Apps. A issue Pizzaz mostra um relato público de outra diferença de abertura no Android, sem estabelecer que tenha a mesma causa. [Relato público na amostra oficial](https://github.com/openai/openai-apps-sdk-examples/issues/219)

Para isolar o problema, atualize as ferramentas do conector para obter o novo recurso. Compare uma conversa de texto na app Android com o mesmo workspace e conector no Chrome no próprio Pixel. Use o modo sintético e `show_photo` em ambos. Se o Android continuar a mostrar só a execução, reporte à OpenAI com a versão da app ChatGPT, a versão do Android, o resultado Web e Android, e o URI `ui://cyanbridge/photo-v2.html`. Use o PNG sintético e omita credenciais, tokens e fotografias pessoais. Até lá, o Web é a via de apresentação visual que o utilizador confirmou. Para interpretação no Android, mantenha `get_latest_photo` por `ImageContent`, ou use a entrega manual **Abrir no ChatGPT** quando quiser anexar a foto explicitamente. A correção v2 não foi validada no ChatGPT Android.
