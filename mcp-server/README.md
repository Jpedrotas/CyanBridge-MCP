# CyanBridge-MCP

Servidor Python independente da app HeyCyan para Linux e Windows. Mantém em SQLite local uma cópia dos ficheiros que o utilizador escolhe partilhar. A app conserva a biblioteca original no Android. O servidor não consulta a biblioteca do telefone, não importa diretórios e não inicia pedidos externos.

## Instalar

Requer Python 3.11 ou superior. A partir da raiz do repositório, no Linux:

```bash
python3 -m venv .venv-mcp
.venv-mcp/bin/python -m pip install ./mcp-server
.venv-mcp/bin/python -m cyanbridge_mcp --db /caminho/privado/catalogue.sqlite stdio
```

Em Windows, no PowerShell:

```powershell
py -3 -m venv .venv-mcp
.\.venv-mcp\Scripts\python.exe -m pip install .\mcp-server
.\.venv-mcp\Scripts\python.exe -m cyanbridge_mcp --db C:\caminho\privado\catalogue.sqlite stdio
```

O último comando serve MCP por stdin/stdout e deve normalmente ser lançado pelo cliente MCP. Configure o executável Python do ambiente virtual em `command` e os argumentos apresentados em `args`, com caminhos absolutos. Para receber ficheiros, execute também a entrada HTTPS abaixo com a mesma base SQLite.

## Receber do Android na rede local

1. Crie um diretório de dados privado. Em Linux, use permissões `0700` no diretório e `0600` para a chave. Em Windows, limite as ACL ao utilizador que executa o servidor. Mantenha chave, tokens e SQLite fora do repositório. Escolha um IP LAN do computador, acessível do telefone.
2. Use um certificado TLS existente ou crie um certificado dedicado com OpenSSL. Substitua `192.168.1.25` pelo IP real nos dois campos. Recolha a impressão digital SHA-256 diretamente no computador ou por um canal confiável.

   ```bash
   openssl req -x509 -newkey rsa:3072 -sha256 -nodes -days 90 -keyout server-key.pem -out server-cert.pem -subj "/CN=192.168.1.25" -addext "subjectAltName=IP:192.168.1.25"
   openssl x509 -in server-cert.pem -noout -fingerprint -sha256
   ```

3. Gere um token aleatório base64url de 43 ou mais caracteres com um gestor de credenciais. Atribua-o a `CYANBRIDGE_PHONE_TOKEN` no ambiente do processo. Em Bash pode ler o valor sem eco com `read -rs CYANBRIDGE_PHONE_TOKEN; export CYANBRIDGE_PHONE_TOKEN`. Em PowerShell 7 pode usar `$env:CYANBRIDGE_PHONE_TOKEN = Read-Host -MaskInput`. Lance o servidor HTTPS com o Python do ambiente virtual. O processo aceita apenas endereços de loopback ou IPv4 RFC1918.

   ```bash
   python -m cyanbridge_mcp --db /caminho/privado/catalogue.sqlite serve --host 192.168.1.25 --cert server-cert.pem --key server-key.pem
   ```

4. Em **Partilhar com CyanBridge-MCP**, indique `https://192.168.1.25:8765`, a impressão digital SHA-256 e o token do telefone. Selecione um ficheiro local ou **Apenas estado e bateria** e confirme em **Enviar agora**. O Android verifica o nome ou IP do certificado, a validade e a impressão digital. O tráfego de partilha não usa o hotspot dos óculos, e o token não é guardado pela app. O estado no servidor é o último snapshot enviado manualmente, com hora de receção. A importação local e a partilha são independentes.

O host deve estar numa rede de confiança, com firewall limitado aos clientes autorizados. Para permitir MCP HTTPS além de stdio, gere um **segundo** token para `CYANBRIDGE_MCP_TOKEN` e acrescente `--remote-mcp`. O cliente aponta para `https://192.168.1.25:8765/mcp`, confia no certificado e usa `Authorization: Bearer <token MCP>`. O token Android só permite ingestão. O token MCP dá leitura a todo o catálogo explicitamente partilhado e deve pertencer a um cliente autorizado. Esta configuração usa bearers pré-configurados para clientes próprios, sem descoberta OAuth. A autorização do túnel é independente.

## Contratos MCP

| Ferramenta | Argumentos | Resultado |
| --- | --- | --- |
| `get_status` | Nenhum | Última ligação BLE comunicada e hora de receção |
| `get_battery` | Nenhum | Última percentagem comunicada ou `null` |
| `list_media` | `limit` de 1 a 50, `kind` opcional e cursor `before` opcional | IDs, MIME, tamanho, timestamps e cursor |
| `get_latest_photo` | Nenhum | Conteúdo da foto partilhada com timestamp de importação mais recente |
| `get_media` | `media_id` opaco do catálogo | Conteúdo do item pelo ID |
| `get_sync_status` | Nenhum | Último estado de sincronização e contagem local comunicados |

JPEG, PNG, WebP e GIF suportados pelo servidor são devolvidos como `ImageContent` MCP, com bytes em base64 e MIME. O Android envia JPEG e PNG diretamente e converte HEIC para JPEG antes da partilha. O original HEIC fica no telefone. Vídeo e áudio são devolvidos como recurso binário embutido. A ingestão limita imagens inline a 5 MiB e os outros conteúdos a 16 MiB. O suporte de apresentação de recursos binários varia entre clientes.

Os IDs são derivados do conteúdo recebido e consultados no SQLite com parâmetros. Nenhuma ferramenta de leitura aceita caminhos ou URLs. O servidor rejeita pedidos por HTTP, hosts inesperados, pedidos de browser com `Origin` e tokens errados. URLs e credenciais não são incluídas nos resultados. As fotografias originais em JPEG ou PNG podem conter metadados. Considere-os antes de autorizar a entrega a um cliente externo.

## Compatibilidade e acesso remoto

A documentação MCP atual consultada mantém o contrato de imagem inline. A versão 1.30 do SDK Python usada neste build negocia até MCP 2025-11-25. As sessões stdio e Streamable HTTP foram verificadas com clientes do SDK. A documentação oficial do OpenAI Agents SDK descreve o encaminhamento de blocos de imagem para o modelo. [Ferramentas MCP](https://modelcontextprotocol.io/specification/2026-07-28/server/tools) · [Streamable HTTP](https://modelcontextprotocol.io/specification/2026-07-28/basic/transports/streamable-http) · [OpenAI Agents SDK](https://openai.github.io/openai-agents-python/mcp/#mcp-tool-outputs-text-images-and-other-content)

O Secure MCP Tunnel documenta um modo stdio que pode lançar o mesmo comando local com a base SQLite partilhada com a entrada HTTPS. É o encaixe indicado para avaliar ChatGPT sem publicar o servidor na Internet. A alternativa documentada pelo túnel é Streamable HTTP privado. Um túnel ativo encaminharia para a OpenAI o resultado de uma chamada autorizada, incluindo os bytes devolvidos. Configure as aprovações do cliente antes de ligar um catálogo real. O envelope do serviço tem limite documentado de 10 MiB. Imagens até 5 MiB deixam margem para base64. Recursos maiores podem exceder esse limite e devem ser lidos localmente. A ligação ao túnel e a apresentação no ChatGPT ainda não foram testadas. [OpenAI Secure MCP Tunnel](https://github.com/openai/tunnel-client/blob/main/docs/configuration.md#stdio-mcp-command) · [Limites e conectores](https://github.com/openai/tunnel-client/blob/main/docs/connectors.md#hosted-service-limits)

Não foi encontrada uma configuração RoboCodexAI neste repositório. Se essa instalação consumir stdio ou Streamable HTTP com TLS e bearer, o contrato é compatível em princípio. Falta validar o transporte, as credenciais e a apresentação de imagens na instalação real. Para acesso remoto privado a partir de um cliente próprio, pode usar o endpoint HTTPS numa VPN privada que alcance o IP configurado. Não é necessário abrir a porta na Internet.

## Verificar

Com OpenSSL instalado no PATH, a partir de `mcp-server`:

```bash
python -m unittest discover -s tests -v
```

Os testes criam uma base e um certificado temporários, escutam apenas em loopback e usam uma imagem PNG simulada. Testam transferência HTTPS, obtenção dos bytes por MCP em ambos os transportes, deduplicação, paginação, tokens separados, rejeição de caminhos arbitrários, Host e Origin. O build Android inclui um teste JVM do cliente com TLS, certificado correspondente e rejeição de impressão digital ou nome incorretos. O servidor foi executado em Linux. A instalação Windows e o envio a partir de hardware Android ficam por verificar.

Numa ronda local do executor, a importação simulada de 2 MiB demorou cerca de 17 ms até ao catálogo Android. A publicação HTTPS de um PNG de tamanho semelhante no servidor local demorou cerca de 23 ms até confirmação de gravação. A recuperação dessa imagem pelo cliente MCP já inicializado demorou cerca de 56 ms. São três medições distintas, sem BLE, Wi-Fi físico, Secure MCP Tunnel ou ChatGPT.
