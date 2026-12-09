# CyanBridge HeyCyan para Android

O módulo `:heycyan` instala-se como `com.fersaiyan.cyanbridge.heycyan` em Android 12 ou superior. A app original continua em `:app`. O módulo dedicado usa o SDK BLE HeyCyan já incluído no repositório, sem integração Myvu ou conta HeyCyan.

## Sessão e sincronização

1. Abra a app, autorize os dispositivos próximos e selecione os óculos. A app mantém a sessão num serviço Android de primeiro plano do tipo `connectedDevice`, com uma notificação que permite terminar a sessão. O serviço continua quando a atividade vai para segundo plano. Após finalizar o serviço, reiniciar o telefone ou perder a ligação, inicie ou selecione manualmente uma nova sessão.
2. Use **Sincronizar agora** com a app visível para confirmar a primeira ligação pedida pelo Android. Ative **Sincronização automática** para a sessão atual. O serviço observa a notificação BLE de fotografia do CyanBridge original e consulta as contagens de fotografias, vídeos e gravações com `02 04`. Uma contagem alterada solicita importação. Uma reconciliação periódica com media pendente cobre alterações com contagem igual. A bateria é consultada pelo SDK BLE.
3. A importação pede o hotspot dos óculos através de `02 01 04 02`. Usa a identificação anunciada por BLE ou a regra original de derivação da rede. Lê `/files/media.config` ou o índice AQC `vf_list.txt`, prioriza fotografias recentes por nome e encerra o modo de transferência com `02 01 09`. Reutiliza `AqcHotspotProtocol`, `GlassesWifiNotify` e `HeyCyanSyncChecks` a partir das fontes partilhadas no build. BLE transporta controlo e notificações, e o hotspot Wi-Fi local transporta os ficheiros.
4. `LocalMediaStore` grava numa área privada excluída de backups. A identidade de deduplicação é o dispositivo e o caminho de origem. O ficheiro só aparece na lista local após escrita completa, validação do tamanho anunciado quando disponível e renomeação atómica. Em caso de interrupção, os ficheiros concluídos são preservados e o ficheiro incompleto é repetido do início numa nova tentativa. Se o firmware reutilizar o mesmo caminho para uma captura diferente, a identidade atual não distingue essa substituição. A app nunca elimina o original nos óculos.
5. O ecrã apresenta ligação, bateria, contagens, lista disponível, progresso do ficheiro atual e lista local. As falhas ficam na interface e no Logcat com códigos de etapa. Os registos da app omitem URLs, credenciais e nomes dos ficheiros. Uma falha automática impõe 30 segundos de espera antes de nova tentativa elegível.

O fluxo dedicado usa hotspot local. A variante Wi-Fi Direct do CyanBridge original e a variante de hotspot específica de 2,4 GHz do firmware C11M10A ainda não foram portadas. Firmware que recusar a operação por exigir ativação devolve um erro. A integração não tenta obter credenciais nem desbloquear o dispositivo usando serviços HeyCyan.

## Limite da comunicação local

O Android exige `INTERNET` para abrir o socket HTTP dos óculos, mesmo que o destino seja local. O único cliente HTTP do módulo usa o objeto `Network` devolvido para o SSID exato dos óculos num pedido Wi-Fi sem capacidade Internet. Usa IP RFC1918 numérico do gateway ou servidor DHCP dessa ligação. Se os óculos anunciarem IP por BLE, este tem de coincidir com um dos endereços autorizados. Cada pedido usa a interface selecionada sem proxy, sem redirecionamentos e sem recorrer à rede por omissão. O cliente aceita apenas os dois caminhos de índice e caminhos de media validados nos diretórios previstos. HTTP sem TLS é necessário para esse firmware. Estes controlos são aplicados no cliente da app.

A variante não inicializa serviços de conta, telemetria, upload ou autenticação HeyCyan. O serviço tem exportação Android desativada e o utilizador pode terminá-lo pela interface ou pela notificação. Quando o Android exige a aprovação do primeiro hotspot, confirme-a com a app visível. Em Android 12, o pedido à plataforma usa a permissão de localização exigida pelo Wi-Fi, sem recolher coordenadas.

## Interface para um servidor MCP futuro

`GlassesMediaSource` isola a origem de media do importador. `LocalMediaStore` só publica no catálogo local após o commit atómico. Um futuro adaptador MCP pode partir desse ponto e exportar apenas itens que o utilizador selecionar, com um identificador opaco estável e autorização por cliente e item. O servidor deve ser separado e optativo, com revogação. A app ainda não abre um servidor, aceita comandos remotos ou faz upload.

Um servidor local pode usar MCP por stdio quando suportado pelo cliente. Uma ligação remota com ChatGPT ou RoboCodexAI requer um destino autorizado, autenticação, TLS e consentimento explícito para os ficheiros. A partilha deve excluir caminhos locais, endereços BLE e localização por omissão.

## Latência da fotografia

A deteção por notificação BLE pode acordar a sessão imediatamente quando esta está ociosa. Sem a notificação, a consulta seguinte começa após até 5 s de espera mais o tempo da consulta anterior ou de outro trabalho da sessão. Após deteção há uma janela de até 3 s para o anúncio do hotspot, a ligação Wi-Fi e eventual aprovação humana, 2 s de espera do servidor dos óculos, a leitura do índice, a transferência e a escrita atómica. O limite do pedido de rede é 28 s. Estes valores descrevem o código, e não medições de hardware.

O teste JVM de captura simulada mede apenas a etapa local com um ficheiro de 2 MiB em memória. A medição real deverá registar, por fotografia e com relógio monotónico, a captura física, a notificação ou deteção BLE, a disponibilidade Wi-Fi, o primeiro byte, o commit local, a autorização de partilha e a primeira leitura pelo cliente ChatGPT. Reporte mediana e p95 para sessões com e sem aprovação de rede prévia. A latência até ao ChatGPT permanece por medir porque o servidor MCP, a exportação e os ensaios com óculos físicos ainda estão pendentes.

## Build e verificações

Em `android/CyanBridge`, com JDK 21 e Android SDK 37.1:

```bash
./gradlew --configure-on-demand :heycyan:assembleDebug :heycyan:testDebugUnitTest :shared:portabilityTest
```

No Codex Cloud, carregue `/workspace/.cyanbridge-cloud/activate.sh` e use o executável `gradle` disponibilizado pelo ambiente. O APK de debug fica em `heycyan/build/outputs/apk/debug/heycyan-debug.apk`. O build original continua a requerer o SHA fixado do Myvu.

A validação em hardware deve cobrir fotografias, vídeos e gravações, primeira autorização Wi-Fi, segundo plano, perda da rede a meio de um ficheiro, reconciliação após reinício e Bluetooth sem dados móveis. Capture o tráfego para confirmar que os pedidos do importador saem apenas pela ligação local dos óculos.

Nesta revisão, o APK compilou com o Gradle em modo offline após a instalação das dependências. Passaram nove testes da variante, incluindo deteção de anúncios, importação dos três tipos, recuperação, deduplicação, os dois índices, validação de endpoints, recusa de redirects e reassemblagem BLE com CRC. A captura simulada de 2 MiB demorou cerca de 11 ms até ao catálogo local do executor, excluindo BLE, Wi-Fi e ChatGPT.
