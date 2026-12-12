# Runtime Java integrado · app-image Windows x64

A prova de conceito usa `installDist` do Gradle para reunir o JAR e suas dependências, `jlink` para gerar o runtime Java 21 e `jpackage --type app-image` para montar a distribuição. O JAR carrega o backend, o frontend, a configuração padrão e as migrations do projeto. O PostgreSQL é iniciado separadamente pelo [roteiro homologado](../postgres-native/README.md).

## Gerar a imagem

Use PowerShell 7, um JDK 21 Windows x64 com `jlink` e `jpackage`, e o Gradle com as dependências do projeto em cache. Execute da raiz do repositório. Passe um diretório de saída que ainda não exista e que fique fora do repositório.

```powershell
& ./tools/java-app-image/build.ps1 `
    -JavaHome 'C:\caminho\jdk-21' `
    -Gradle 'C:\caminho\gradle.bat' `
    -OutputRoot 'C:\cch-poc\java-image'
```

O script compila uma cópia externa do backend do `HEAD`. A imagem distribuível fica em `app-image\CreatorContentHub`. Mantenha essa pasta inteira junto do executável. `build-info.json` informa a revisão, o Java usado e o tamanho dos arquivos da imagem em bytes.

O candidato validado usa **Eclipse Temurin 21.0.13.1+2 LTS, HotSpot, Windows x64**. O ZIP oficial foi extraído em um diretório externo e selecionado pelo parâmetro `-JavaHome`. Seu SHA-256 é `bbebea1469996b276683c9299c227b294f85c847039c82633218186a4ad4fbf2`. [Release oficial](https://github.com/adoptium/temurin21-binaries/releases/tag/jdk-21.0.13.1%2B2) · [Checksum oficial](https://github.com/adoptium/temurin21-binaries/releases/download/jdk-21.0.13.1%2B2/OpenJDK21U-jdk_x64_windows_hotspot_21.0.13.1_2.zip.sha256.txt)

O Temurin é distribuído sob **GPL v2 com Classpath Exception**, com avisos e exceções adicionais no pacote. Preserve a árvore `runtime\legal` ao empacotar. Para redistribuir, observe também as condições da GPL v2 relativas ao fornecimento do código-fonte correspondente do runtime. O arquivo `release` do JDK identifica o repositório e a revisão do código-fonte. [Licenciamento do Temurin](https://adoptium.net/pt-BR/docs/faq) · [Repositório do código-fonte](https://github.com/adoptium/jdk21u)

## Executar contra a instância nativa de teste

Use um terminal dedicado. Inicie a instância PostgreSQL de teste conforme o roteiro homologado e capture o objeto retornado por `Start` ou `Status` em `$connection`. Escolha uma porta HTTP local livre e um diretório externo de saída de mídia da POC. Para injetar as credenciais do teste explicitamente, crie um arquivo HOCON externo, por exemplo `C:\cch-poc\poc.conf`, com este conteúdo:

```hocon
include classpath("application.conf")
database.user = ${DB_USER}
database.password = ${DB_PASSWORD}
```

```powershell
$env:DB_URL = $connection.JdbcUrl
$env:DB_USER = $connection.Credential.UserName
$env:DB_PASSWORD = $connection.Credential.GetNetworkCredential().Password
$env:KTOR_HOST = '127.0.0.1'
$env:OUTPUT_DIR = 'C:\cch-poc\media-output'
Remove-Item Env:JAVA_HOME -ErrorAction SilentlyContinue
$env:Path = "$env:SystemRoot\System32;$env:SystemRoot"
& 'C:\cch-poc\java-image\app-image\CreatorContentHub\CreatorContentHub.exe' `
    '-config=C:\cch-poc\poc.conf' '-port=18081'
```

Abra `http://127.0.0.1:18081/index.html`. Para verificar a saúde integrada ao banco, consulte `http://127.0.0.1:18081/jobs?limit=1`. Encerre o backend com **Ctrl+C** no console do executável. Use o comando `Stop` da instância nativa para parar o banco. Feche o terminal dedicado ao terminar para descartar as variáveis com credenciais.

A app-image isolada usa o console e requer PostgreSQL iniciado separadamente. Para a distribuição integrada da v1.57.0, siga a [montagem do launcher Windows](../application-launcher/README.md), que coordena a inicialização, a drenagem e o encerramento dos processos da sessão. A montagem não gera instalador.
