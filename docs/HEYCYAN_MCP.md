# CyanBridge HeyCyan para Android

O módulo `:heycyan` instala-se como `com.fersaiyan.cyanbridge.heycyan` em Android 12 ou superior. A app original continua em `:app`. O módulo dedicado usa o SDK BLE HeyCyan já incluído no repositório, procura anúncios compatíveis e estabelece ligação apenas após seleção no ecrã. Não requer conta, não declara permissão de Internet e não inclui o Myvu. O emparelhamento e a compatibilidade dependem do firmware e do dispositivo. Esta fase não altera a autenticação dos óculos nem inclui um fluxo de desbloqueio para firmware que exija ativação.

## Compilação e testes

A partir de `android/CyanBridge`, com JDK 21 e Android SDK 37.1:

```bash
./gradlew --configure-on-demand :heycyan:assembleDebug :heycyan:testDebugUnitTest
```

No Codex Cloud, carregue `/workspace/.cyanbridge-cloud/activate.sh` e use o executável `gradle` disponibilizado pelo ambiente. O APK de debug fica em `heycyan/build/outputs/apk/debug/heycyan-debug.apk`. O prefixo `:heycyan:` seleciona apenas o módulo dedicado. O build completo original continua a requerer o SHA fixado do Myvu.

Num dispositivo Android compatível, instale o APK e teste com Wi-Fi e dados móveis desligados, Bluetooth ligado e os óculos em modo de descoberta. Verifique a recusa e concessão da permissão de dispositivos próximos, a seleção do dispositivo correto, a ligação, a perda de sinal e a reconexão manual. Verifique também ausência de efeitos sobre a instalação da app original.

## Sincronização local planeada

A deteção, ligação e autorização BLE pertencem à sessão dos óculos. A futura sincronização usa a sessão autorizada para consultar a contagem ou inventário de media e reagir a notificações de novas capturas. O ponto de partida é o fluxo Android existente em `GlassesMediaSyncCoordinator` e `HeyCyanHotspotSync`. A adaptação deverá separar o transporte HeyCyan dos outros fornecedores e dos serviços remotos da app original.

1. A sincronização automática fica desativada até o utilizador a ativar para os óculos selecionados. Uma ligação restabelecida ou uma notificação de captura solicita uma reconciliação. Execute uma reconciliação de cada vez por dispositivo. Se o Android exigir consentimento para a ligação Wi-Fi, peça-o na interface e retome após a resposta.
2. Use BLE para entrar no modo de transferência e a interface Wi-Fi local dos óculos para listar e obter fotografias e vídeos. Abra os pedidos através do objeto `Network` correspondente e restrinja o destino ao endereço validado da sessão dos óculos. Recuse redirecionamentos e encerre a sessão em caso de perda da interface, cancelamento ou falha. A permissão de Internet do Android só deverá ser introduzida no módulo quando existir este transporte e um teste que prove a ausência de tráfego externo.
3. Guarde ficheiros temporários e o índice numa área privada excluída de backups. Identifique itens pelo dispositivo e identificador de origem, confirme tamanho e tipo e use hash para deduplicação. Só torne o item visível após completar e validar a escrita. Um reinício deve poder retomar ou descartar a escrita parcial e reconciliar o índice. A importação não elimina o original nos óculos.
4. A galeria local pode mostrar itens importados e permitir eliminação ou exportação iniciada pelo utilizador. A exportação e a ligação BLE têm estados independentes. Nenhum destino externo é necessário para obter ou consultar os ficheiros locais.

## Integração MCP planeada

O servidor MCP é um componente separado e optativo. O Android conserva a autoridade sobre os ficheiros, e uma exportação iniciada pelo utilizador entrega ao servidor apenas itens selecionados. O servidor pode apresentar um catálogo autorizado e leitura de itens escolhidos através de identificadores opacos. A API inicial pode oferecer `list_media` com paginação e `get_media` para um identificador autorizado. A autorização é por cliente e item, com revogação. O catálogo não expõe caminhos locais, endereços BLE ou metadados de localização por omissão.

Para clientes locais, use um processo MCP controlado pelo utilizador, por exemplo com transporte stdio. Uma integração remota com ChatGPT ou RoboCodexAI dependerá dos transportes suportados por cada cliente e de autorização explícita para o destino e os ficheiros. A publicação remota exigirá autenticação, TLS e consentimento para a transferência. A app atual não inicia um servidor, não aceita comandos de captura via MCP e não contém um cliente de upload.

## Validação nesta branch

A versão publicada do ambiente Cloud foi confirmada como a versão ativa. Os POMs JitPack de `XXPermissions:20.0`, `LoadingDialog:v1.1.2` e `BaseRecyclerViewAdapterHelper:3.0.4` devolveram HTTP 200. O requisito Myvu da app original permanece pendente no SHA `a3b0d319`. A validação de BLE em hardware e de transferência Wi-Fi depende de óculos compatíveis disponíveis para teste.

O APK de debug foi compilado e voltou a ser compilado com o Gradle em modo `--offline`, com as dependências já em cache. A inspeção do APK confirmou a assinatura de debug, a ausência de permissão de Internet e a ausência de classes Myvu. Passaram os três testes do módulo dedicado, os 931 testes de portabilidade, os dois testes da fixture Artemis e a validação dos contratos Tasker. A ligação e a compatibilidade de firmware não foram verificadas em hardware neste ambiente.
