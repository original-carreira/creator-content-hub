## DEC-001 — Arquitetura em Camadas

Contexto:
Migração de Python (Flask) para Kotlin

Decisão:
Adotar estratégia incremental mantendo sistema legado

Consequência:
Redução de risco e validação progressiva

## DEC-002 — CORE · Homologação do instalador Windows x64

Em 12/12/2026, o usuário aprovou os **6 de 6 critérios** do Incremento 06 do Bloco 4. O CORE autorizou a consolidação em `develop` com a tag anotada `v1.58.0-windows-installer-foundation`. A versão interna do produto e do instalador permanece **1.57.0**.

O artefato definitivo é `CreatorContentHub-Setup-v1.57.0-x64.exe`, com **1.950.329.590 bytes** e SHA-256 `952f40b8401cd759d8a44bf0313396c95b7016e8008d33457cdca045c2027b71`. A identificação completa e a procedência estão no [registro do instalador](../tools/windows-installer/README.md#homologação-definitiva-do-incremento-06).

A homologação cobre a distribuição integrada, a instalação por usuário e o acesso ao guia na aplicação e no Windows. A [próxima etapa do roadmap](migration-plan.md) mantém pendentes o ambiente Windows limpo, a assinatura digital e as obrigações de redistribuição pública.
