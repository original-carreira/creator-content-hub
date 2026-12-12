# PostgreSQL nativo no Windows · prova de conceito

A prova de conceito roda o PostgreSQL 15 como processo do usuário Windows. Usa apenas TCP em `127.0.0.1` e aceita apenas autenticação SCRAM. O banco do teste tem uma conta administrativa própria e uma conta sem superusuário que é dona do banco usado pelo Creator Content Hub.

As instruções abaixo descrevem a execução isolada. Na distribuição v1.57.0, o [launcher Windows](../application-launcher/README.md) usa o Windows PowerShell 5.1 para gerenciar a instância do perfil, verificar a disponibilidade da porta e coordenar o encerramento. Use uma instância separada para validação.

## Binários

Use PowerShell 7 no Windows x64. O pacote verificado é o PostgreSQL **15.20**, build **15.20-3**, distribuído pela EDB como ZIP. Extraia o pacote fora do repositório e passe a pasta `pgsql` em `-PgRoot`. Ela contém `bin`, `lib` e `share`. O download e a extração podem ser feitos sem executar o instalador. [PostgreSQL para Windows](https://www.postgresql.org/download/windows/) · [ZIP da EDB](https://get.enterprisedb.com/postgresql/postgresql-15.20-3-windows-x64-binaries.zip) · [Checksum oficial](https://get.enterprisedb.com/postgresql/postgresql-15.20-3-windows-x64-binaries.zip.sha256)

SHA-256 do ZIP verificado:

```text
04c3757b432f655ca6d05c0c14bedaeb323b6fccfedc41c0f4ae7ad4e61e5c05
```

A PostgreSQL License permite redistribuir o servidor com os avisos de copyright e o texto da licença. Preserve os avisos específicos dos componentes distribuídos, incluindo `server_license.txt` e `commandlinetools_3rd_party_licenses.txt` do ZIP. Esta prova de conceito usa apenas o servidor e as ferramentas de linha de comando e mantém os binários fora do Git. [PostgreSQL License](https://www.postgresql.org/about/licence/)

## Ciclo de vida

Execute a partir da raiz do repositório. Use um diretório externo novo para a primeira inicialização e o mesmo diretório para reiniciar.

```powershell
$pgRoot = 'C:\cch-poc\postgresql-15.20\pgsql'
$instanceRoot = 'C:\cch-poc\instancia-01'
$instance = './tools/postgres-native/instance.ps1'

$connection = & $instance -Action Start -PgRoot $pgRoot -InstanceRoot $instanceRoot
$connection | Select-Object Version, Hostname, Port, Database
& $instance -Action Status -PgRoot $pgRoot -InstanceRoot $instanceRoot |
    Select-Object Version, Hostname, Port, Database
& $instance -Action Stop -PgRoot $pgRoot -InstanceRoot $instanceRoot
```

`Start` gera senhas aleatórias, inicializa o cluster na primeira execução e provisiona o banco. `Status` autentica com a conta da aplicação e verifica banco, usuário, endereço e porta. `Stop` aguarda o encerramento do servidor em modo `fast`, que desconecta clientes, reverte transações ainda abertas e preserva os dados.

O diretório externo guarda `data`, logs, um arquivo de lock e o estado da instância. As senhas do estado usam DPAPI do usuário Windows atual e o diretório de uma nova instância recebe ACL para esse usuário. O arquivo de senha usado pelo `initdb` existe apenas durante a inicialização. Use a propriedade `Credential` do objeto de conexão para passar a senha ao processo consumidor. Consulte `Start` ou `Status` para obter a porta atual depois de cada reinicialização.

## Validação integrada

O roteiro usa o backend do `HEAD` em uma cópia externa. Requer JDK 21, Gradle disponível com as dependências em cache, Node.js e as ferramentas de mídia já exigidas pela suíte. Passe um diretório de instância ainda inexistente.

```powershell
& ./tools/postgres-native/validate.ps1 `
    -PgRoot $pgRoot `
    -InstanceRoot 'C:\cch-poc\validacao-01' `
    -JavaHome 'C:\caminho\jdk-21' `
    -Gradle 'C:\caminho\gradle.bat'
```

O roteiro consulta `GET /jobs`, verifica as dez migrations registradas pelo Flyway, insere um registro no banco descartável, para e reinicia o PostgreSQL, comprova a persistência e volta a consultar a API. Em seguida roda os testes Gradle e o arquivo JavaScript `frontendSecurity.test.cjs`. As credenciais são disponibilizadas apenas aos processos da validação, e o roteiro encerra a instância no final. Dados, logs e relatórios permanecem no diretório de teste para inspeção.
