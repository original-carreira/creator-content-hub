# Executáveis de mídia na app-image Windows x64

Na baseline `v1.55.0-java-runtime-foundation`, o ambiente inspecionado resolvia FFmpeg e FFprobe do build estático completo Gyan **8.1** instalado via WinGet e yt-dlp **2026.03.17** de `C:\tools\yt-dlp`. O backend chama `ffmpeg` e `ffprobe` por nome. Para yt-dlp, lê `YTDLP_PATH` e admite fallback ao PATH quando o caminho configurado é inválido.

A POC usa os mesmos builds. O launcher fornece um PATH próprio ao processo da app-image, contendo a pasta de mídia do pacote e as pastas de sistema Windows. `YTDLP_PATH` aponta para o executável empacotado. O arquivo portátil `yt-dlp.conf` contém `--ignore-config` para isolar as opções dos perfis pessoais. Os argumentos emitidos pelo backend e o PATH da máquina são preservados.

## Insumos fixados

Salve os quatro arquivos em uma pasta externa. O montador verifica todos os hashes antes de extrair ou copiar qualquer binário.

| Arquivo | SHA-256 |
| --- | --- |
| `ffmpeg-8.1-full_build.zip` | `587b1c37de29c5003d01cf65da10001bac43a58b88e61af0fc77c61daff04761` |
| `yt-dlp.exe` | `3db811b366b2da47337d2fcfdfe5bbd9a258dad3f350c54974f005df115a1545` |
| `yt-dlp-LICENSE` | `7e12e5df4bae12cb21581ba157ced20e1986a0508dd10d0e8a4ab9a4cf94e85c` |
| `yt-dlp-THIRD_PARTY_LICENSES.txt` | `b085c65586a953cdb4b13c6390d63ec984d66912e4b6a19e66ba3582f2ed104b` |

Use o [ZIP oficial do build Gyan](https://github.com/GyanD/codexffmpeg/releases/download/8.1/ffmpeg-8.1-full_build.zip) e o [SHA-256 publicado no manifesto WinGet](https://github.com/microsoft/winget-pkgs/blob/master/manifests/g/Gyan/FFmpeg/8.1/Gyan.FFmpeg.installer.yaml). Para o yt-dlp, use a [release fixada](https://github.com/yt-dlp/yt-dlp/releases/tag/2026.03.17), seu [manifesto SHA2-256SUMS](https://github.com/yt-dlp/yt-dlp/releases/download/2026.03.17/SHA2-256SUMS) e renomeie os avisos [LICENSE](https://github.com/yt-dlp/yt-dlp/blob/2026.03.17/LICENSE) e [THIRD_PARTY_LICENSES.txt](https://github.com/yt-dlp/yt-dlp/blob/2026.03.17/THIRD_PARTY_LICENSES.txt) conforme a tabela.

O build Gyan foi compilado com `--enable-gpl --enable-version3`. O executável autônomo yt-dlp inclui componentes que tornam o conjunto **GPL v3 ou posterior**, embora o código do projeto yt-dlp use Unlicense. A pasta `media-tools/legal` guarda os avisos provenientes dos dois fornecedores. Antes da redistribuição, cumpra as condições aplicáveis de fornecimento do código-fonte correspondente, inclusive das dependências abrangidas e dos scripts de build. O Windows x64 autônomo do yt-dlp já contém seu runtime upstream e esta POC dispensa instalar Python separadamente. [Licença e considerações do FFmpeg](https://ffmpeg.org/legal.html) · [Licenciamento dos binários yt-dlp](https://github.com/yt-dlp/yt-dlp/tree/2026.03.17#license)

## Montar e iniciar

Gere a app-image Temurin a partir do `HEAD` conforme o [roteiro Java](../java-app-image/README.md). Use PowerShell 7 e um diretório de saída externo novo.

```powershell
& ./tools/media-distribution/assemble.ps1 `
    -AppImage 'C:\cch-poc\java-image\app-image\CreatorContentHub' `
    -Sources 'C:\cch-poc\media-sources' `
    -OutputRoot 'C:\cch-poc\media-image'
```

A distribuição fica em `CreatorContentHub`, com o launcher e os três executáveis em `media-tools\bin`. O relatório `media-build-info.json` registra o tamanho e os hashes dos executáveis. Use a configuração externa e as variáveis de PostgreSQL e de armazenamento do roteiro Java. Inicie pelo script abaixo para aplicar o PATH dedicado.

```powershell
& 'C:\cch-poc\media-image\CreatorContentHub\start-media.ps1' `
    -KtorArguments @('-config=C:\cch-poc\poc.conf', '-port=18081')
```

## Parâmetros preservados

| Fluxo | Configuração do backend |
| --- | --- |
| Inspeção | FFprobe para container, streams e codecs, com verificação de decodificação de 1 s do primeiro áudio quando presente |
| Aquisição | yt-dlp com `youtube:player_client=android`, `--restrict-filenames` e `--no-playlist`, com timeout padrão de 10 min |
| Extração | MP3 com `libmp3lame`, sem vídeo e sem bitrate explícito, com timeout padrão de 21.600 s |
| Reprodução compatível | H.264 `veryfast`, CRF 23, `yuv420p`, AAC 160 kb/s e MP4 `faststart` |
| Exportação de vídeo | H.264 `medium`, CRF 16, `yuv420p`, AAC 192 kb/s e MP4 `faststart` |
| Exportação de áudio | MP3 `libmp3lame`, `-q:a 2` |

O montador verifica os encoders H.264, AAC e MP3. A POC cobre ferramentas de mídia, com transcrição e instalador reservados para etapas próprias.
