# Executáveis de mídia na app-image Windows x64

A aquisição e a consulta de título usam o mesmo executável e habilitam explicitamente o Node.js. No desenvolvimento, use o yt-dlp oficial Windows x64 2026.12.06 em `YTDLP_PATH` ou no PATH e Node.js 24.15.0 no PATH. Com um executável configurado, o adaptador prefere o `node.exe` localizado ao lado dele. O binário oficial do yt-dlp inclui os scripts EJS. [Requisitos do yt-dlp](https://github.com/yt-dlp/yt-dlp/wiki/EJS)

Na imagem, o launcher define `YTDLP_PATH` e restringe o PATH do processo à pasta de mídia e aos diretórios do Windows. O arquivo portátil `yt-dlp.conf` contém `--ignore-config`. O backend fornece o caminho absoluto do Node em um único argumento, inclusive quando a pasta contém espaços. FFmpeg e FFprobe continuam no build Gyan 8.1.

## Insumos fixados

Salve os seis arquivos em uma pasta externa. O montador verifica todos os hashes antes de extrair ou copiar qualquer binário.

| Arquivo | SHA-256 |
| --- | --- |
| `ffmpeg-8.1-full_build.zip` | `587b1c37de29c5003d01cf65da10001bac43a58b88e61af0fc77c61daff04761` |
| `yt-dlp.exe` | `ac8abef21e2c2a6a341cff7969b05497aad40390b22beb5ab1bd1cdcf8792df5` |
| `yt-dlp-LICENSE` | `7e12e5df4bae12cb21581ba157ced20e1986a0508dd10d0e8a4ab9a4cf94e85c` |
| `yt-dlp-THIRD_PARTY_LICENSES.txt` | `510233b06ab5222b087d3384ac82ee3f369fde9991fb71e08175d88b72383584` |
| `node.exe` | `3331e1ffe19874215472217c5e94f5a0c6d8e18c4ac7111d3937aa0ad5e9b4a5` |
| `node-LICENSE` | `4573185d56580da2b890ba34a85a409257640f1c5632eade4300137266194d18` |

Use o [Node.js Windows x64](https://nodejs.org/dist/v24.15.0/win-x64/node.exe) com o [manifesto oficial](https://nodejs.org/dist/v24.15.0/SHASUMS256.txt). Salve a [licença MIT e os avisos de terceiros](https://raw.githubusercontent.com/nodejs/node/v24.15.0/LICENSE) como `node-LICENSE` e distribua o arquivo integral.

Use o [ZIP oficial do build Gyan](https://github.com/GyanD/codexffmpeg/releases/download/8.1/ffmpeg-8.1-full_build.zip) e o [SHA-256 publicado no manifesto WinGet](https://github.com/microsoft/winget-pkgs/blob/master/manifests/g/Gyan/FFmpeg/8.1/Gyan.FFmpeg.installer.yaml). Para o yt-dlp, use a [release fixada](https://github.com/yt-dlp/yt-dlp/releases/tag/2026.12.06), seu [manifesto SHA2-256SUMS](https://github.com/yt-dlp/yt-dlp/releases/download/2026.12.06/SHA2-256SUMS) e renomeie os avisos [LICENSE](https://github.com/yt-dlp/yt-dlp/blob/2026.12.06/LICENSE) e [THIRD_PARTY_LICENSES.txt](https://github.com/yt-dlp/yt-dlp/blob/2026.12.06/THIRD_PARTY_LICENSES.txt) conforme a tabela.

O build Gyan foi compilado com `--enable-gpl --enable-version3`. O executável autônomo yt-dlp inclui componentes que tornam o conjunto **GPL v3 ou posterior**, embora o código do projeto yt-dlp use Unlicense. A pasta `media-tools/legal` guarda os avisos provenientes dos fornecedores. Antes da redistribuição, cumpra as condições aplicáveis de fornecimento do código-fonte correspondente, inclusive das dependências abrangidas e dos scripts de build. O Windows x64 autônomo do yt-dlp já contém seu runtime upstream e esta POC dispensa instalar Python separadamente. [Licença e considerações do FFmpeg](https://ffmpeg.org/legal.html) · [Licenciamento dos binários yt-dlp](https://github.com/yt-dlp/yt-dlp/tree/2026.12.06#license)

## Montar e iniciar

Gere a app-image Temurin com o backend que habilita Node.js nas duas chamadas conforme o [roteiro Java](../java-app-image/README.md). Use PowerShell 7 e um diretório de saída externo novo.

```powershell
& ./tools/media-distribution/assemble.ps1 `
    -AppImage 'C:\cch-poc\java-image\app-image\CreatorContentHub' `
    -Sources 'C:\cch-poc\media-sources' `
    -OutputRoot 'C:\cch-poc\media-image'
```

A distribuição fica em `CreatorContentHub`, com o launcher e os quatro executáveis em `media-tools\bin`. O relatório `media-build-info.json` registra o tamanho e os hashes dos executáveis. Use a configuração externa e as variáveis de PostgreSQL e de armazenamento do roteiro Java. Inicie pelo script abaixo para aplicar o PATH dedicado.

```powershell
& 'C:\cch-poc\media-image\CreatorContentHub\start-media.ps1' `
    -KtorArguments @('-config=C:\cch-poc\poc.conf', '-port=18081')
```

## Parâmetros preservados

| Fluxo | Configuração do backend |
| --- | --- |
| Inspeção | FFprobe para container, streams e codecs, com verificação de decodificação de 1 s do primeiro áudio quando presente |
| Aquisição | yt-dlp com seleção automática do cliente, `--no-js-runtimes --js-runtimes node` (caminho explícito na imagem), `--restrict-filenames` e `--no-playlist`, com timeout padrão de 10 min |
| Extração | MP3 com `libmp3lame`, sem vídeo e sem bitrate explícito, com timeout padrão de 21.600 s |
| Reprodução compatível | H.264 `veryfast`, CRF 23, `yuv420p`, AAC 160 kb/s e MP4 `faststart` |
| Exportação de vídeo | H.264 `medium`, CRF 16, `yuv420p`, AAC 192 kb/s e MP4 `faststart` |
| Exportação de áudio | MP3 `libmp3lame`, `-q:a 2` |

O montador verifica os encoders H.264, AAC e MP3. A POC cobre ferramentas de mídia, com transcrição e instalador reservados para etapas próprias.
