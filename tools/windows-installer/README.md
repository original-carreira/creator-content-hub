# Creator Content Hub · instalador Windows x64 · 1.57.0

## Homologação definitiva do Incremento 06

O usuário homologou a distribuição em **12/12/2026**, com **6/6 critérios atendidos**. A tag Git `v1.58.0-windows-installer-foundation` registra a consolidação dos fontes. A aplicação e o instalador mantêm a versão 1.57.0.

| Identificação | Valor |
|---|---|
| Instalador final | `CreatorContentHub-Setup-v1.57.0-x64.exe` |
| Tamanho | 1.950.329.590 bytes |
| SHA-256 do instalador | `952f40b8401cd759d8a44bf0313396c95b7016e8008d33457cdca045c2027b71` |
| SHA-256 do JAR final | `5a303d1deb909749cc3bdcd10233542ee5200a06ceeb6189d16af54e88ef83ba` |
| SHA-256 do inventário da carga final | `3353e681b4fd24aa010f887ecb1ca820afd2b980fd673cf3c117a8cb2a3d5d5a` |

As revisões anteriores têm o mesmo nome de arquivo. Use o SHA-256 do instalador para identificar a edição definitiva. A construção final partiu da base `v1.57.0-application-lifecycle-foundation` (`b8332458`) com as alterações do Incremento 06. O Gradle 9.3.0 gerou o JAR com os recursos web e o guia. A montagem substituiu somente o JAR em uma cópia da carga 06-C-R1, atualizou os registros de integridade e usou o Inno Setup 6.7.1 com `CreatorContentHub.iss`.

O diretório externo `%USERPROFILE%\CreatorContentHub-06C-Final` contém o instalador, `installer.sha256`, `sources.sha256` e a carga em `payload`. O manifesto e o inventário ficam em `payload\distribution-info`. Os binários, as mídias e os registros gerados permanecem fora do Git.

O [roadmap](../../docs/migration-plan.md) mantém o Incremento 07 pendente. A homologação não abrange validação em Windows limpo, assinatura digital ou liberação para redistribuição pública.

## Instalação e atualização

Execute `CreatorContentHub-Setup-v1.57.0-x64.exe` na conta de uso, sem elevação. O instalador cria um atalho no menu Iniciar e oferece um atalho na área de trabalho. O pacote inclui os runtimes e o modelo local. Operações como adquirir um vídeo do YouTube continuam dependendo da internet.

O diretório de instalação é `%LOCALAPPDATA%\Programs\CreatorContentHub`. O perfil padrão fica em `%LOCALAPPDATA%\CreatorContentHub\Launcher`. Banco, cofre DPAPI, mídias, configurações e logs permanecem fora do diretório instalado. O instalador não importa dados de outros perfis. Use a mesma conta Windows para preservar o acesso ao cofre. O desinstalador remove os arquivos instalados e os atalhos. Não há instrução de remoção do perfil.

O instalador e o desinstalador reservam o mesmo Job Object por SID usado pelo launcher. Se estiver ocupado, abra os controles na área de notificação, escolha **Aguardar e encerrar** ou **Encerrar agora** e espere a saída do launcher antes de prosseguir. Fechar a janela apenas oculta os controles. A reserva evita novas partidas pelo launcher durante a operação. Mantenha o `AppId` e o diretório nas atualizações.

O instalador exige Windows x64 com os componentes de sistema usados pelo launcher. Verifica o .NET Framework 4.6 ou superior e o Windows PowerShell 5.1 x64 com NetTCPIP e CimCmdlets. Impede a instalação caso a verificação falhe. Não altera políticas administrativas ou recursos do Windows. As DLLs Visual C++ adicionais são instaladas localmente, sem alterar o PATH ou a instalação global.

O menu Iniciar inclui **Creator Content Hub — Guia do usuário**. O atalho abre o [LEIA-ME.txt](LEIA-ME.txt) da raiz da instalação no Bloco de Notas. O arquivo também pode ser aberto diretamente em `%LOCALAPPDATA%\Programs\CreatorContentHub\LEIA-ME.txt`.

### Histórico de Jobs e perfil

Na mesma conta e sem `--profile`, a distribuição 06-A e o launcher instalado usam o mesmo perfil em `%LOCALAPPDATA%\CreatorContentHub\Launcher`. As portas do PostgreSQL podem mudar entre sessões. O diretório do banco permanece em `data\postgres\data` dentro do perfil. As mídias e transcrições ficam em `data\media`. O ambiente de desenvolvimento pode apontar para outro banco. A instalação não importa os Jobs desse banco nem cria Jobs a partir de arquivos existentes.

## Empacotamento 06-C a partir do payload 06-B

Este procedimento descreve a montagem a partir da carga 06-B. A construção definitiva usou a carga 06-C-R1 e o JAR recompilado, conforme o registro acima.

Use PowerShell 7.2 ou posterior x64 e Inno Setup 6.7.1 com BrazilianPortuguese. Execute na raiz do repositório. Informe como origem a pasta `payload` preservada do 06-B e escolha uma pasta de saída nova, externa ao repositório e à origem. Guarde o instalador anterior separadamente, pois o nome do executável permanece o mesmo.

```powershell
./tools/windows-installer/build.ps1 -Reuse06B `
    -DistributionRoot "$HOME\CreatorContentHub-06B\payload" `
    -OutputRoot "$HOME\CreatorContentHub-06C"
```

O modo `-Reuse06B` fixa o SHA-256 do inventário e do ícone homologados, confere a cópia dos arquivos e dispensa o compilador C# e o CAB. Atualiza na cópia do JAR somente a Home e os recursos do guia. A página web e o arquivo instalado usam a mesma fonte, [LEIA-ME.txt](LEIA-ME.txt). Preserva os registros anteriores em `distribution-info\06A` e `distribution-info\06B`. Registra os hashes do guia e do JAR no manifesto e atualiza `distribution-info\SHA256SUMS.txt`. Após conferir a carga final, compila o instalador uma vez. A regra recursiva de arquivos instala o guia e a seção `[Icons]` cria seu atalho.

O instalador fica em `release\CreatorContentHub-Setup-v1.57.0-x64.exe`. A soma de verificação fica em `installer.sha256` na raiz da saída. O empacotamento não inicia o instalador nem acessa o perfil operacional.

## Construção alternativa a partir da imagem 06-A

Use PowerShell 7.2 ou posterior x64, o compilador C# do .NET Framework x64 e Inno Setup 6.7.1 com o idioma BrazilianPortuguese. A entrada é a pasta homologada do 06-A, baseada em `v1.57.0-application-lifecycle-foundation` (`b8332458`). Informe o `cab1.cab` de `vcRuntimeMinimum_amd64` do Microsoft Visual C++ Redistributable 14.51.36231 x64. O script fixa o SHA-256 do CAB e do inventário 06-A. Use uma pasta de saída nova e curta fora da origem e do repositório, com espaço para a cópia, arquivos temporários de compressão e o instalador.

```powershell
./tools/windows-installer/build.ps1 `
    -DistributionRoot 'C:\CCH\06A' `
    -OutputRoot 'C:\CCH\06B' `
    -VcMinimumCab 'C:\Insumos\vcRuntimeMinimum_amd64\cab1.cab'
```

A construção confere todos os arquivos copiados contra o inventário 06-A. Recompila o launcher com o ICO de `backend/src/main/resources/frontend/favicon.ico`, que contém imagens transparentes de 16, 24, 32, 48, 64, 128 e 256 pixels. O mesmo recurso identifica o instalador, o desinstalador e os atalhos. A janela e a bandeja usam o ícone do executável. O script atualiza o favicon, as três páginas HTML e os recursos do guia dentro da cópia do JAR. Recusa alterações adicionais nessas páginas. Não reconstrói classes Java ou runtimes.

Nessa modalidade, o script preserva os registros de origem em `distribution-info/06A` e inclui o guia na carga final. O Inno Setup gera seu próprio desinstalador no destino. Para reutilizar diretamente o conteúdo homologado do 06-B, use o procedimento anterior.

## Antes da distribuição pública

- Preservar os avisos do Inno Setup, do Java, PostgreSQL, ferramentas de mídia, Node.js, Python, Whisper, wheels e modelo. Consultar os registros em `distribution-info` e os arquivos de licença das árvores distribuídas.
- Resolver o fornecimento de fontes correspondentes e demais condições aplicáveis ao Temurin, ao build do FFmpeg e ao executável yt-dlp, conforme os guias de [Java](../java-app-image/README.md) e [mídia](../media-distribution/README.md).
- Confirmar a licença do distribuidor e os binários cobertos pelos [termos de redistribuição do Visual C++](https://learn.microsoft.com/en-us/cpp/windows/redistributing-visual-cpp-files). O modo local exige manter essas cópias atualizadas.
- O roteiro não assina o instalador nem o launcher. A homologação operacional e a liberação jurídica permanecem separadas da construção.
