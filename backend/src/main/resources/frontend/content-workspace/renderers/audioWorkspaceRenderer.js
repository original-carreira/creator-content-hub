function renderAudioPlayerWorkspace(asset) {
    if (!asset) return "";

    const jobId = new URLSearchParams(window.location.search).get("jobId");
    return `
        <div class="detail-block">
            <div style="display:flex;justify-content:space-between;align-items:center;margin-bottom:10px">
                <strong>Player de áudio</strong>
                <span style="font-size:12px;color:#666">Áudio vinculado ao Job</span>
            </div>
            <audio controls preload="metadata" style="width:100%">
                <source src="/jobs/${encodeURIComponent(jobId)}/assets/${encodeURIComponent(asset.assetId)}/stream">
                Seu navegador não suporta áudio HTML5.
            </audio>
            <div id="mediaPlaybackStatus" role="status" aria-live="polite" style="min-height:1.4em;font-size:13px;color:#666">Preparando reprodução…</div>
            <div style="display:flex;gap:16px;flex-wrap:wrap;margin:8px 0">
                <span id="videoCurrentTimeDisplay">Tempo atual: 00:00:00</span>
                <span id="videoDurationDisplay">Duração: carregando...</span>
            </div>
            <div style="display:flex;gap:8px;align-items:center;flex-wrap:wrap;margin:8px 0">
                <input id="videoSeekInput" type="text" placeholder="30, 1:30 ou 00:01:30" aria-label="Ir para o tempo">
                <button type="button" id="videoSeekButton">Ir para o tempo</button>
                <span id="videoSeekFeedback" role="status" aria-live="polite"></span>
            </div>
            <div style="margin:12px 0">
                <strong>Timeline sonora</strong>
                ${window.TimelineWorkspace.renderTimeline({ videoAsset: asset, videoElement: null })}
            </div>
            <div style="display:flex;gap:8px;align-items:center;flex-wrap:wrap;margin:12px 0">
                <button type="button" id="clipMarkInButton">Marcar início</button>
                <button type="button" id="clipMarkOutButton">Marcar fim</button>
                <button type="button" id="clipClearSelectionButton">Limpar seleção</button>
                <button type="button" id="clipSaveSelectionButton">Salvar seleção</button>
            </div>
            <div id="clipSelectionDisplay" aria-live="polite">Seleção atual | Início: -- | Fim: -- | Duração: --</div>
            <section aria-labelledby="materializedSelectionsHeading" style="margin-top:16px">
                <div style="display:flex;justify-content:space-between;align-items:center;gap:12px">
                    <strong id="materializedSelectionsHeading">Seleções</strong>
                    <button type="button" id="clearAllMaterializedSelectionsButton" disabled>Limpar todas</button>
                </div>
                <div role="table" aria-label="Seleções de áudio" style="margin-top:8px">
                    <div id="materializedSelectionsList" role="rowgroup" aria-live="polite">
                        <div role="row" style="padding:8px 0;color:#666;font-size:13px">
                            <span role="cell">Nenhuma seleção salva.</span>
                        </div>
                    </div>
                </div>
                <div id="materializedSelectionExportFeedback" role="status" aria-live="polite" style="margin-top:8px;font-size:13px"></div>
            </section>
        </div>
    `;
}

window.AudioWorkspaceRenderer = { renderAudioPlayerWorkspace };
