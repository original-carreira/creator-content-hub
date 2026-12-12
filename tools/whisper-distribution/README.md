# Whisper local na app-image Windows x64

A distribuição usa CPython **3.11.18 x64**, compilado pela Astral a partir do CPython da Python Software Foundation (PSF). O arquivo de runtime é o `install_only` da release `20261208`, alvo `x86_64-pc-windows-msvc`. O Whisper 20250625, PyTorch 2.11.0+cpu, os demais wheels e o modelo `large-v3-turbo.pt` continuam fixados no [manifesto](sources.lock.json).

## Montagem

Use PowerShell 7 e um diretório de saída novo, externo ao repositório e à imagem de origem. Forneça a [imagem de mídia](../media-distribution/README.md) com o backend da mesma revisão. O montador copia o backend e os recursos dessa imagem, recria apenas o runtime Whisper e reaproveita o executável `whisper.exe` homologado. Para uma imagem de mídia sem esse executável, o montador compila o launcher existente com o compilador x64 do .NET Framework.

Na v1.57.0 o backend define `PYTHONIOENCODING=UTF-8` e `PYTHONUTF8=1` para o subprocesso. Como o Python isolado (`-I`) ignora essas variáveis, o `whisper-entry.py` também configura stdout e stderr em UTF-8. O JSON continua obrigatório mesmo com código de saída zero. A ausência do arquivo indica falha técnica e não comprova ausência de fala.

```powershell
& ./tools/whisper-distribution/assemble.ps1 `
    -MediaImage 'C:\cch-poc\media-image\CreatorContentHub' `
    -Sources 'C:\cch-poc\whisper-sources' `
    -OutputRoot 'C:\cch-poc\astral-image'
```

Provisione cada arquivo do manifesto com o nome indicado. O script verifica todos os SHA-256 antes da extração. O SHA-256 do runtime é `9a4d936b6e4a476bb389c05dc4b09bdc5af438dc9324fc0f780a8060d1449141`. Do arquivo `pgo-full` da mesma compilação, extrai apenas `PYTHON.json` e os textos de licença para `whisper-runtime/legal`. Os executáveis e DLLs de CPython vêm de `install_only`. [Arquivos oficiais da release](https://github.com/astral-sh/python-build-standalone/releases/expanded_assets/20261208)

O arquivo `python311._pth` inclui a raiz do runtime, `Lib`, `DLLs` e `Lib/site-packages`. O montador exclui os pacotes e scripts de provisionamento que vêm no arquivo da Astral e preenche `site-packages` com os 23 wheels homologados e o código do Whisper. O launcher hospeda a DLL do Python no mesmo processo observado pelo Worker. O ponto de entrada verifica o hash do modelo local.

## Redistribuição

Conserve o `LICENSE.txt` do CPython, os avisos do Whisper e dos wheels, os avisos da Astral em `legal/licenses` e os metadados que relacionam cada extensão a suas bibliotecas e licenças. A licença da PSF permite a distribuição sujeita à manutenção do texto e dos avisos de copyright. Há termos adicionais para componentes como OpenSSL (Apache-2.0), libffi, Tcl/Tk e zlib. O build declara `vcruntime:140`. As DLLs Microsoft também estão sujeitas aos termos de redistribuição do Visual C++ aplicáveis ao distribuidor. [PSF](https://docs.python.org/3.11/license.html) · [Metadados da Astral](https://docs.astral.sh/python-build-standalone/distributions/) · [Redistribuição Microsoft](https://learn.microsoft.com/en-us/cpp/windows/redistributing-visual-cpp-files)

## Execução e tamanho

Inicie o PostgreSQL homologado separadamente e forneça a configuração externa de banco. O launcher de mídia restringe o PATH da aplicação aos executáveis distribuídos e ao Windows.

```powershell
& 'C:\cch-poc\astral-image\CreatorContentHub\start-whisper.ps1' `
    -KtorArguments @('-config=C:\cch-poc\poc.conf', '-port=18081')
```

Na cópia validada, o runtime de transcrição ocupa **2.405.010.444 bytes**, incluindo **1.617.941.637 bytes** do checkpoint. A app-image inteira ocupa **2.981.324.581 bytes**, antes de somar PostgreSQL e dados de Jobs. A montagem grava os totais em `whisper-build-info.json`. O launcher usa .NET Framework 4.x x64 e Universal CRT. A inferência usa CPU e FP32.
