# Launcher Windows x64 · Incrementos 05-A a 05-C

Abra `CreatorContentHubLauncher.exe` pelo Explorer. A janela indica a inicialização e abre a Home no navegador padrão quando o supervisor confirma a saúde de `/health/db`, a identidade do listener e a prontidão do Worker. A janela também mostra a URL local. Em caso de falha ao abrir o navegador, use essa URL ou o botão **Abrir no navegador**.

Fechar a janela de controles mantém a aplicação na área de notificação. Um duplo clique no ícone ou uma nova abertura do executável exibe os controles da sessão gráfica existente. O menu do ícone oferece as mesmas ações. **Aguardar e encerrar** permite concluir a tentativa em curso. **Encerrar agora** exige confirmação e interrompe os serviços da sessão, inclusive durante a drenagem. Na próxima abertura explícita, o banco e a fila seguem a recuperação do 05-B. O navegador continua sob controle do usuário.

## Distribuição integrada · v1.57.0

Prepare a [app-image Java 21](../java-app-image/README.md) com o backend e o frontend da mesma revisão. Incorpore as [ferramentas de mídia e o Node.js](../media-distribution/README.md) e depois o [Whisper com o modelo turbo](../whisper-distribution/README.md). Use o `whisper-entry.py` desta revisão para a comunicação em UTF-8. Atualizar apenas o JAR mantém a versão anterior desse script. Coloque os binários limpos do [PostgreSQL 15](../postgres-native/README.md) ao lado da app-image. Mantenha dados, cofre e logs fora da imagem.

Após uma interrupção, a recuperação da fila respeita o lock global, os limites de tentativas e o último estágio válido. **Encerrar agora** interrompe a sessão. **Cancelar** no Job registra o cancelamento e impede a retomada automática na próxima abertura. Uma nova submissão explícita da URL pode reenfileirar o mesmo Job elegível, preservando os artefatos válidos. A retomada pode ser recusada enquanto a execução anterior ainda ocupa a fila. Consulte o [acompanhamento de Jobs](../../docs/progresso-jobs-05c.md).

## Montagem

A entrada é uma distribuição com as pastas irmãs `CreatorContentHub` (app-image completa, [ferramentas de mídia com Node.js](../media-distribution/README.md) e Whisper) e `pgsql` (PostgreSQL 15). A montagem copia essas duas árvores para uma saída nova e externa ao repositório. O backend precisa conter o protocolo de drenagem do 05-B. Para fornecer um JAR atualizado em uma imagem com Node.js, compile o backend do checkout com a tarefa Gradle `jar` e forneça o JAR de mesmo nome e versão em `-BackendJar`. Quando a imagem de entrada já contém o backend atualizado, omita esse argumento. O compilador C# x64 do .NET Framework do Windows é usado apenas na montagem.

```powershell
& .\tools\application-launcher\assemble.ps1 -DistributionRoot 'D:\CCH\Imagem com Node' -OutputRoot 'D:\CCH\Distribuicao 05C' -BackendJar '.\backend\build\libs\creator-content-hub-0.0.1.jar'
& 'D:\CCH\Distribuicao 05C\CreatorContentHubLauncher.exe'
```

O executável usa .NET Framework 4.x e o Windows PowerShell 5.1 x64 do sistema, com `NetTCPIP` e `CimCmdlets` para identificar o listener. A execução usa a conta interativa e os componentes embarcados. O launcher invoca o script por caminho absoluto, sem perfil de shell. A política de execução passada ao subprocesso vale apenas para essa invocação e está sujeita às políticas administrativas do Windows.

## Perfil e portas

O perfil padrão é `%LOCALAPPDATA%\CreatorContentHub\Launcher`. Para usar outra localização, execute `CreatorContentHubLauncher.exe --profile "D:\Perfis\CCH local"`. Use um diretório dedicado, inicialmente vazio, fora da distribuição. Para mudar a localização dos binários, encerre a sessão anterior e inicie a outra distribuição com o mesmo perfil.

| Caminho no perfil | Conteúdo |
|---|---|
| `config/launcher.json` | Versão do formato e portas preferidas editáveis com o launcher parado |
| `data/postgres` | Cluster, lock e estado do PostgreSQL. As senhas administrativa e da aplicação usam DPAPI do usuário Windows |
| `data/media` | Raiz persistente de arquivos do pipeline via `OUTPUT_DIR` |
| `logs` | Logs do PostgreSQL, do pg_ctl e, por execução, stdout e stderr do backend |
| `temp` | TEMP e TMP dos subprocessos |
| `launcher.lock`, `session.json` | Exclusão por perfil, formato da sessão, geração, SID, perfil, PID do supervisor e portas efetivas |

O primeiro início cria o perfil com ACL do usuário e grava as preferências a seguir. Os próximos inícios leem o mesmo arquivo. Uma porta igual a zero pede seleção automática. Quando uma porta preferida já está ocupada, o launcher seleciona outra para aquela sessão e preserva a preferência em disco.

```json
{"version": 1, "httpPort": 8080, "postgresPort": 0}
```

HTTP e PostgreSQL escutam em `127.0.0.1`. O banco aceita autenticação SCRAM. O launcher fornece `DB_URL`, `DB_USER`, `DB_PASSWORD`, `KTOR_HOST`, `OUTPUT_DIR`, `YTDLP_PATH` e `WHISPER_PATH` ao backend. O PATH da aplicação contém a pasta de FFmpeg, FFprobe, yt-dlp e Node.js da imagem e os diretórios do Windows. O HOCON inclui a configuração existente do backend e referencia as credenciais pelo ambiente. A senha do banco fica disponível ao backend e aos descendentes que herdarem seu ambiente.

## Concorrência e limites

O executável reserva um Job Object nomeado por SID antes de iniciar os serviços. O supervisor também adquire o mutex por usuário e o lock do perfil. A exclusão vale entre cópias da distribuição. O segundo lançamento retorna código 3 antes de criar outro perfil. Argumentos inválidos retornam 2. Falhas de inicialização retornam 1. O motivo aparece em uma caixa de diálogo no modo gráfico ou em stderr na automação. Após a saída da aplicação, o supervisor aguarda os processos da app-image e solicita a parada do PostgreSQL do perfil.

O executável cria um Windows Job Object por SID e mantém seu único handle permanente. Ele associa o supervisor ao grupo antes de liberar a inicialização pelo pipe de entrada. Se o executável desaparecer antes dessa liberação, o supervisor recebe fim de arquivo e sai. O Windows associa os descendentes ao grupo, inclusive PostgreSQL, jpackage e as ferramentas de mídia. O Job Object interno do Whisper funciona aninhado. O fechamento do último handle termina a árvore restante. A interface de controles e o navegador ficam fora da árvore de serviços. O supervisor confirma a filiação do postmaster e da JVM ao grupo e mantém handles dos processos observados. Uma instância PostgreSQL que já estava ativa no perfil impede a partida. [Windows Job Objects](https://learn.microsoft.com/en-us/windows/win32/procthread/job-objects)

Na automação, `--headless` preserva a saída textual e `--desktop` força a janela. Com stdout redirecionado, o padrão é o modo textual. Para encerramento normal, use os controles gráficos, Ctrl+C no modo console ou o comando abaixo em outro console com o mesmo usuário. Para o perfil padrão, omita `--profile`. O retorno do comando confirma o envio do sinal. Aguarde o processo principal sair para considerar a parada concluída.

```powershell
& 'D:\CCH\Distribuicao 05C\CreatorContentHubLauncher.exe' --stop --profile 'D:\Perfis\CCH local'
```

O comando `--stop-now` solicita a parada imediata do perfil especificado. O proprietário usa `TerminateJobObject` na árvore supervisionada. A saída do launcher principal tem código 4 para essa interrupção deliberada e código 0 para o encerramento normal. Jobs em andamento podem repetir a etapa interrompida e consomem o orçamento de tentativas já existente.

O supervisor sinaliza a geração atual por um arquivo no perfil. Na próxima passagem pelo início do laço, o Worker sai depois de liberar o lock de execução e persistir o resultado da tentativa em curso. Jobs pendentes continuam na fila. A JVM executa os hooks de encerramento do Ktor, e o supervisor solicita a parada rápida do PostgreSQL. A duração da drenagem depende da tentativa ativa e de seus timeouts habituais.

O supervisor verifica os handles dos processos e a saúde do banco pela aplicação. A saída do postmaster ou do stub, ou três sondagens consecutivas sem sucesso, encerra a sessão. No próximo início explícito, o PostgreSQL faz a recuperação de WAL quando necessária. O mecanismo existente de heartbeat da fila avalia as tentativas interrompidas, preservando os estados terminais e o limite de tentativas. O launcher não reescreve tabelas nem reivindica Jobs.

No primeiro provisionamento gerenciado, o initdb recebe a senha por um pipe privado do usuário. O diretório `bootstrap-<UUID>` passa a se chamar `data` somente após o sucesso do initdb. Uma interrupção pode deixar esse diretório de diagnóstico. A próxima inicialização usa outra área de preparo e conserva o conteúdo anterior. Em um cluster já publicado, a recuperação segue as regras normais do PostgreSQL.

Um marcador residual 05-B é reconhecido por versão, SID, perfil e UUID, após a obtenção da exclusividade do grupo e do perfil. PIDs gravados no arquivo servem apenas para diagnóstico. Marcadores desconhecidos bloqueiam a partida. Para um marcador legado 05-A da mesma inicialização do Windows, reinicie o Windows antes de reabrir o perfil. A sessão antiga não possuía contenção pelo kernel. Terminar o processo do launcher à força segue o caminho de falha e recuperação. Se outro processo tomar a porta HTTP entre a seleção e o bind do Ktor, a partida falha e o launcher informa o erro.

## Validação integrada

Com duas montagens em diretórios distintos, execute o roteiro em um processo separado. Ele cria seu próprio perfil e banco de ensaio, restringe o PATH e verifica os listeners, a Home, a saúde do banco, a exclusão entre cópias, os conflitos de portas e a preservação das preferências, das credenciais e de um Job consultado pela API. Para simular o término da aplicação, o roteiro encerra o PID verificado do backend ocioso desse perfil.

```powershell
powershell.exe -NoProfile -File .\tools\application-launcher\validate.ps1 -FirstDistribution 'D:\CCH\Distribuicao A' -SecondDistribution 'D:\CCH\Distribuicao B' -TestRoot 'D:\Ensaios\05A novo'
```

O roteiro adicional requer PowerShell 7 apenas na máquina de teste. Ele envia áudio local pela API, acompanha Whisper, provoca falhas nos componentes do perfil descartável e acompanha a fila, as tentativas e a transcrição após reiniciar. Um FFmpeg externo à sessão, executado a partir do mesmo binário, verifica o isolamento.

```powershell
pwsh -NoProfile -File .\tools\application-launcher\validate-lifecycle.ps1 -DistributionRoot 'D:\CCH\Distribuicao 05C' -Media 'D:\Ensaios\fala.flac' -TestRoot 'D:\Ensaios\05B novo'
```

Execute o mesmo roteiro com `-MediaOnly` e outro `TestRoot` para verificar falha isolada de Whisper, posse do lock global e cancelamento seguido de reinício e retomada explícita. O roteiro `validate-session.ps1` recebe `-DistributionRoot` e um `-TestRoot` novo. Ele interrompe o initdb, reinicia o provisionamento e verifica os marcadores 05-A e a recusa de adoção de um PostgreSQL externo. O caso legado anterior ao boot usa um marcador sintético.

O modo `-Operational` do roteiro de ciclo de vida usa um desktop Windows interativo com navegador padrão. Abre uma janela e uma aba locais, exercita os botões do launcher com Whisper ativo e confere a recuperação pela API e pelo PostgreSQL.
