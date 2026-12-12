# Progresso dos Jobs · Incremento 05

## Comportamento homologado na v1.57.0

O card e os detalhes usam o estado do Job e da fila para distinguir espera, execução, espera por nova tentativa e estados finais. O último estágio persistido orienta a recuperação. A etapa ativa depende de evidência da tentativa vigente. O percentual medido pelo yt-dlp pertence apenas ao download. O tempo decorrido não é uma previsão de término.

O frontend usa `/jobs/{id}/events?live=true` para acompanhar o Job selecionado e sincroniza a tela com a API após reconectar. Sem esse parâmetro, a rota preserva o replay. O servidor envia comentários SSE para manter o canal ocioso e o cliente descarta callbacks de conexões substituídas. A conclusão depende da confirmação do estado do Job.

## Diagnóstico anterior à implementação

O componente consegue informar a operação em curso quando recebe um evento da etapa. O download YouTube também pode informar o percentual observado pelo yt-dlp. A telemetria atual é insuficiente para calcular um percentual geral ou uma previsão confiável de término.

### Evidências

| Observação | Causa e arquivos envolvidos |
|---|---|
| Uma reprodução com o JavaScript atual manteve 95% após passar de download para transcrição. Ao receber `job_failed`, o mesmo estado passou a 100% e ignorou `retry_scheduled`. | `frontend/state/runtimeState.js` guarda o maior percentual do Job inteiro e fecha o estado em eventos terminais. `JobProcessor.kt` pode emitir `job_failed` antes de `QueueWorker.kt` decidir repetir a tentativa. `jobEventsRoutes.kt` também encerra o SSE nessa situação. |
| No ensaio real, o banco continha `PROCESSING / AUDIO_GENERATED` durante a tentativa de transcrição. A resposta de `GET /jobs/{id}` continha status e timestamps, sem os campos `id` e `stage`. | `JobProcessor.kt` emite o marco de entrada em `stage_started`. `frontend/app.js` não traduz `AUDIO_GENERATED` para a operação em execução. O fallback compara `job.id` com o Job ativo. Esse campo está ausente em `JobResponse.kt`, retornado por `jobRoutes.kt` e consumido por `frontend/api/jobsApi.js`. |
| Um upload local pode aparecer como transcrição antes dessa etapa. Detalhes e card também podem apresentar zero e ausência de barra para o mesmo estado. | `frontend/state/runtimeHydration.js` infere transcrição pela ausência do texto. `frontend/ui/runtimeRenderer.js` e `frontend/app.js` tratam zero e medida desconhecida de formas diferentes. |
| O download pode avançar aos saltos. As demais etapas emitem marcos. | `YtDlpVideoIngestionAdapter.kt` extrai percentuais decimais e publica variações de pelo menos cinco pontos. `WhisperTranscriptionAdapter.kt` e a geração de áudio não publicam fração processada nem ETA por SSE. O replay de `RuntimeEventBus.kt` é limitado e compartilhado entre Jobs. |

### Intervenção mínima proposta

1. Reutilizar SSE e a sincronização de detalhes já existente. Associar a resposta ao ID solicitado, verificando a sessão e a versão após a resposta assíncrona. Usar o status persistido para confirmar um terminal, inclusive quando o SSE termina por falha da tentativa. Limitar a reconciliação ao acompanhamento já aberto.
2. Exibir a operação a partir de `stage_started` e seu marco de entrada. Por exemplo, `DOWNLOADED` inicia a preparação de áudio e `AUDIO_GENERATED` inicia a transcrição. Em `stage_changed`, apresentar o marco concluído. Na ausência de evento recuperável, mostrar “Etapa ainda não confirmada”.
3. Manter o percentual restrito ao evento `download_progress`, identificado como **download**. Limpar a medida na troca de etapa ou tentativa. Para mídia local, transcrição, resumo e finalização, mostrar a etapa confirmada sem barra numérica. Usar a mesma regra no card e nos detalhes.
4. Mostrar “Desde o início do Job” a partir de `startedAt` e `finishedAt`, reaproveitando as atualizações existentes. Esse intervalo inclui espera e retomadas. Para uma etapa, usar o `timestamp` do evento de início somente quando disponível e pertencente à tentativa atual. O contrato atual não fornece velocidade, total de trabalho ou ETA confiáveis para o pipeline.

### Riscos e critérios de aceite

- No YouTube, o percentual só aparece durante o download medido. Ao entrar na etapa seguinte, desaparece. Áudio local e vídeo silencioso exibem apenas etapas aplicáveis.
- Após reconexão, troca de Job ou retomada, eventos antigos não sobrescrevem a tentativa atual. Card e detalhes concordam. Se o replay perder o início da etapa, a interface explicita a lacuna.
- Uma falha seguida de retry permanece acompanhável. Cancelamento e falha definitiva mostram o estado persistido. A conclusão depende do Job confirmado. Nenhum desses casos herda percentual do download.
- Comparar tela, SSE, API e banco com a mesma mídia e o mesmo ID. Conferir tempos após reabrir a página, inclusive após espera na fila. Manter a frequência das requisições, o esquema de dados, o pipeline e os contratos existentes.
