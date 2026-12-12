const runtimeStateApi =
    window.RuntimeState;

const frontendSecurity = window.FrontendSecurity;

const jobsApi =
    window.JobsApi;

const runtimeRenderer =
    window.RuntimeRenderer;

const runtimeHydration =
    window.RuntimeHydration;

const runtimeLifecycle =
    window.RuntimeLifecycle;

const runtimeOwnership =
    window.RuntimeOwnership;

const runtimeCoordination =
    window.RuntimeCoordination;

const runtimeSessionManager =
    window.RuntimeSessionManager;

function validateSubsystemBootstrap() {

    const requiredSubsystems = {

        RuntimeState:
        runtimeStateApi,

        RuntimeRenderer:
        runtimeRenderer,

        RuntimeLifecycle:
        runtimeLifecycle,

        RuntimeOwnership:
        runtimeOwnership,

        RuntimeCoordination:
        runtimeCoordination,

        RuntimeSessionManager:
        runtimeSessionManager,

        RuntimeHydration:
        runtimeHydration,

        JobsApi:
        jobsApi
    };

    const missingSubsystems =
        Object.entries(
            requiredSubsystems
        ).filter(
            ([, value]) => !value
        );

    if (
        missingSubsystems.length > 0
    ) {

        console.error(
            "[BOOTSTRAP VALIDATION FAILED]",
            {
                missingSubsystems:
                    missingSubsystems.map(
                        ([name]) => name
                    )
            }
        );

        throw new Error(
            "Frontend subsystem bootstrap failed"
        );
    }

    console.log(
        "[BOOTSTRAP VALIDATION SUCCESS]"
    );
}

let activeJobId = null;
let activeDetailsJobId = null;
let activeRuntimeStream = null;
let pageSuspended = false;
let pendingRecoveryJobId = null;
let activeLocalUploadController = null;
let jobsRefreshTimeout = null;
let pollingActive = true;
let ingestInterval = null;
let debounceTimer = null;
let lastQuery = "";
let resultsRequestId = 0;
let currentMode = "idle"; // "search" | "jobs"
const cancelingJobIds = new Set();

// ========================================
// SSE RUNTIME MANAGER
// ========================================

const MAX_RUNTIME_RECONNECT_ATTEMPTS = 10;

const BASE_RECONNECT_DELAY = 2000;

function ensureRuntimeConnection(jobId) {

    const session =
        getRuntimeSession(jobId);

    if (
        session?.eventSource &&
        session.eventSource.readyState !== EventSource.CLOSED
    ) {

        console.log(
            "[RUNTIME CONNECTION] reuse",
            { jobId }
        );

        return session.eventSource;
    }

    return null;
}

function getRuntimeSession(jobId) {
    return runtimeSessions.get(jobId);
}

// ========================================
// SSE CONNECTION MANAGEMENT
// ========================================

function cleanupRuntimeConnection(jobId) {

    const existingConnection = runtimeConnections.get(jobId);

    if (existingConnection) {
        existingConnection.onopen = null;
        existingConnection.onerror = null;
        existingConnection.close();
        runtimeConnections.delete(jobId);
    }

    const reconnectTimer = runtimeReconnectTimers.get(jobId);

    if (reconnectTimer) {
        clearTimeout(reconnectTimer);
        runtimeReconnectTimers.delete(jobId);
    }

    runtimeListeners.delete(jobId);
    runtimeReconnectStates.delete(jobId);
}

function switchActiveRuntimeStream(jobId, handlers) {
    if (pageSuspended) return;
    const previousJobId = activeJobId;
    const session = getRuntimeSession(jobId);
    if (jobId === previousJobId && activeRuntimeStream && session &&
        !session.reconnectState.closedManually && !session.reconnectState.terminallyClosed) {
        if (handlers) {
            session.handlers = handlers;
            runtimeListeners.set(jobId, handlers);
        }
        return activeRuntimeStream;
    }

    closeActiveRuntimeStream();
    activeJobId = jobId;
    activeRuntimeStream = connectJobRuntimeStream(jobId, handlers || {});
    runtimeStreamsByJob.set(jobId, activeRuntimeStream);
    localStorage.setItem("activeRuntimeJobId", jobId);
    if (previousJobId) updateJobRuntimeCard(previousJobId);
    updateJobRuntimeCard(jobId);
    return activeRuntimeStream;
}

function closeActiveRuntimeStream(preserveRecovery = false) {
    const jobId = activeJobId;
    if (!jobId) return;

    clearUnconfirmedStage(jobId);
    runtimeStreamsByJob.delete(jobId);
    activeRuntimeStream?.close();
    activeRuntimeStream = null;
    activeJobId = null;
    if (!preserveRecovery && localStorage.getItem("activeRuntimeJobId") === jobId) {
        localStorage.removeItem("activeRuntimeJobId");
    }
}

function clearUnconfirmedStage(jobId) {
    const state = runtimeStateStore.get(jobId);
    if (!state || state.isTerminal || (state.stage == null && state.progress == null && !state.phase)) return;
    if (state.phase === "QUEUED" || state.phase === "RETRY") return;
    state.stage = null;
    state.phase = null;
    state.progress = null;
    state.version++;
    state.hydrationVersion = ++runtimeRevision;
    renderJobRuntime(jobId, state);
}

function clearLegacyRuntimeTimelineVisuals() {

    const timeline =
        document.getElementById(
            "runtime-timeline"
        );

    if (timeline) {

        timeline.innerHTML = "";

        timeline.scrollTop = 0;
    }
}

function resetLegacyRuntimeProgressVisuals() {

    runtimeRenderer.updateDownloadProgress(null);
}

// ========================================
// STATE-DRIVEN RENDERERS
// ========================================

function orchestrateRuntimePanelRerender(jobId) {

    if (!jobId) {
        return;
    }

    // ownership hardening
    if (jobId !== activeDetailsJobId) {

        console.log(
            "[RUNTIME UI] rerender skipped inactive job",
            {
                jobId,
                activeJobId
            }
        );

        return;
    }

    const runtimeState =
        runtimeStateStore.get(jobId);

    if (!runtimeState) {

        console.log(
            "[RUNTIME UI] missing runtime state",
            {
                jobId
            }
        );

        return;
    }

    if (isTerminalRuntime(runtimeState)) {

        runtimeRenderer.renderTerminalRuntime?.(runtimeState);

        return;
    }

    runtimeRenderer.rerenderRuntimeVisuals(
        runtimeState
    );

    console.log(
        "[RUNTIME UI] targeted rerender",
        {
            jobId,
            timeline:
                runtimeState.timeline?.length || 0,
            progress:
            runtimeState.progress,
            stage:
            runtimeState.stage
        }
    );
}

function restoreRuntimeVisualState(runtimeState) {

    if (!runtimeState) {
        return;
    }

    console.log(
        "[RUNTIME HYDRATION RESTORE]",
        {
            jobId: runtimeState.jobId,
            stage: runtimeState.stage,
            progress: runtimeState.progress,
            timeline:
                runtimeState.timeline?.length || 0,
            terminal:
            runtimeState.isTerminal
        }
    );

    orchestrateRuntimePanelRerender(
        runtimeState.jobId
    );
}

function connectJobRuntimeStream(jobId, handlers = {}) {
    if (!jobId) return;

    const session = window.RuntimeSessionManager.createRuntimeSession(jobId);
    const reconnectState = session.reconnectState;
    const generation = session.generation;
    if (!runtimeStateStore.has(jobId)) {
        runtimeStateStore.set(jobId, createCanonicalRuntimeState(jobId));
    }
    session.handlers = handlers;
    runtimeListeners.set(jobId, handlers);

    function ownsSession() {
        return !pageSuspended && activeJobId === jobId && getRuntimeSession(jobId) === session &&
            session.generation === generation && !shouldSkipReconnect(reconnectState);
    }

    function detachTransport() {
        const source = session.eventSource;
        session.eventSource = null;
        if (source) {
            source.onopen = null;
            source.onerror = null;
            source.close();
        }
        if (runtimeConnections.get(jobId) === source) runtimeConnections.delete(jobId);
        runtimeConnectionLocks.delete(jobId);
        clearReconnectTimer(session);
        session.reconnectTimer = null;
        runtimeReconnectTimers.delete(jobId);
    }

    // A terminal signal ends transport, not the existing HTTP confirmation cycle.
    session.awaitConfirmation = () => {
        if (!ownsSession() || session.awaitingConfirmation) return;
        session.awaitingConfirmation = true;
        detachTransport();
    };

    session.restoreTransport = () => {
        if (!ownsSession() || session.eventSource || session.reconnectTimer != null) return;
        if (!session.awaitingConfirmation && reconnectState.attempts <= MAX_RUNTIME_RECONNECT_ATTEMPTS) return;
        session.awaitingConfirmation = false;
        reconnectState.attempts = 0;
        connect();
    };

    function connect() {
        if (!ownsSession() || session.awaitingConfirmation || runtimeStateStore.get(jobId)?.isTerminal) return;
        if (runtimeConnectionLocks.has(jobId) || ensureRuntimeConnection(jobId)) return;
        session.activeConnectionGeneration = generation;
        const eventSource = new EventSource(`/jobs/${encodeURIComponent(jobId)}/events?live=true`);
        runtimeConnectionLocks.set(jobId, true);
        session.eventSource = eventSource;
        runtimeConnections.set(jobId, eventSource);

        eventSource.onopen = () => {
            if (!ownsSession() || session.eventSource !== eventSource) return;
            reconnectState.attempts = 0;
            runtimeConnectionLocks.delete(jobId);
        };

        eventSource.onerror = () => {
            if (!ownsSession() || session.eventSource !== eventSource) return;
            const state = runtimeStateStore.get(jobId);
            if (state?.isTerminal || state?.phase === "CONFIRMING") {
                session.awaitConfirmation();
                return;
            }
            // Disable EventSource's automatic retry before scheduling our single backoff.
            detachTransport();
            clearUnconfirmedStage(jobId);
            orchestrateReconnect({
                reconnectState,
                maxReconnectAttempts: MAX_RUNTIME_RECONNECT_ATTEMPTS,
                baseReconnectDelay: BASE_RECONNECT_DELAY,
                session, jobId, runtimeReconnectTimers, shouldAbortReconnect,
                calculateReconnectDelay, clearReconnectTimer, scheduleReconnectTimer,
                registerReconnectTimer, executeReconnect, connect, shouldSkipReconnect
            });
        };

        [
            "resume_started",
            "stage_changed",
            "stage_started",
            "download_progress",
            "retry_scheduled",
            "heartbeat_timeout",
            "orphan_recovered",
            "dlq_transition",
            "job_completed",
            "job_failed",
            "stream_completed"
        ].forEach(eventName => {

            eventSource.addEventListener(
                eventName,
                (event) => {

                    try {
                        if (!ownsSession() || session.eventSource !== eventSource) return;

                        console.log(
                            "[SSE RAW EVENT]",
                            {
                                eventName,
                                rawData: event.data
                            }
                        );

                        // payload inexistente
                        if (
                            typeof event.data !== "string"
                        ) {

                            console.log(
                                "[SSE IGNORE] non-string payload"
                            );

                            return;
                        }

                        const raw =
                            event.data.trim();

                        // payload vazio
                        if (
                            raw.length === 0
                        ) {

                            console.log(
                                "[SSE IGNORE] empty payload"
                            );

                            return;
                        }

                        // Transport closure alone does not confirm the persisted outcome.
                        if (eventName === "stream_completed") {
                            const phase = runtimeStateStore.get(jobId)?.phase;
                            if (phase !== "ATTEMPT_FAILED" && phase !== "RETRY") session.awaitConfirmation();
                            return;
                        }
                        // sanity check
                        if (
                            !raw.startsWith("{")
                        ) {

                            console.warn(
                                "[SSE IGNORE] invalid json payload",
                                raw
                            );

                            return;
                        }

                        const payload = JSON.parse(raw);
                        if (payload?.jobId !== jobId) return;
                        const runtimeState =
                            runtimeStateStore.get(jobId);

                        // TERMINAL MUTATION BLOCK
                        if (
                            runtimeState &&
                            runtimeState.isTerminal
                        ){

                            console.log(
                                "[TERMINAL MUTATION BLOCKED]",
                                {
                                    jobId,
                                    eventName
                                }
                            );

                            return;
                        }

                        const updatedRuntimeState =
                            runtimeStateApi.applyRuntimeMutation(
                                jobId,
                                eventName,
                                payload,
                                "sse_primary"
                            );

                        console.log(
                            "[SSE PARSED]",
                            payload
                        );

                        if (!updatedRuntimeState) return;
                        renderJobRuntime(jobId, updatedRuntimeState);
                        const listener = runtimeListeners.get(jobId);

                        if (
                            listener &&
                            typeof listener.onEvent === "function"
                        ) {

                            listener.onEvent(
                                eventName,
                                payload
                            );
                        }

                    } catch (err) {

                        console.error(
                            "[SSE] invalid payload:",
                            err,
                            event.data
                        );
                    }
                }
            );
        });
    }

    connect();

    // ========================================
    // FALLBACK STATE SYNC
    // ========================================

    const fallbackSyncInterval = setInterval(
        async () => {

            // stream encerrado
            if (!ownsSession()) {

                clearInterval(fallbackSyncInterval);
                return;
            }

            try {

                await syncMonitoredJob(jobId, session);

            } catch (err) {

                console.warn(
                    "[FALLBACK SYNC ERROR]",
                    err
                );
            }

        },
        8000
    );

    runtimeFallbackIntervals.set(
        jobId,
        fallbackSyncInterval
    );

    return {
        close() {
            if (getRuntimeSession(jobId) !== session) return;
            reconnectState.closedManually = true;

            clearInterval(
                fallbackSyncInterval
            );

            window.RuntimeSessionManager.cleanupRuntimeSession(jobId)
        }
    };
}

function onSearchInput(value) {
    clearTimeout(debounceTimer);

    debounceTimer = setTimeout(() => {
        // evita chamada desnecessária
        if (!value || value.trim().length === 0) {
            return;
        }

        search();
    }, 350);
}

async function search() {
    const query = document.getElementById("searchInput").value.trim();
    if (!query) return;

    const requestId = ++resultsRequestId;
    const status = document.getElementById("status");
    currentMode = "search";
    lastQuery = query;
    clearTimeout(jobsRefreshTimeout);
    jobsRefreshTimeout = null;
    pollingActive = false;
    status.textContent = "Buscando...";

    try {
        const revision = ++runtimeRevision;
        const response = await searchJobs(query);
        if (requestId !== resultsRequestId) return;
        const items = response?.data?.items || [];
        renderResults(items, revision);
        status.textContent = items.length ? "" : "Nenhum resultado encontrado";
    } catch (error) {
        if (requestId !== resultsRequestId) return;
        console.error("Erro na busca:", error);
        status.textContent = "Erro ao buscar. Tente novamente.";
    }
}

function clearSearch() {
    resultsRequestId++;
    clearTimeout(debounceTimer);
    clearTimeout(jobsRefreshTimeout);
    jobsRefreshTimeout = null;
    pollingActive = false;
    currentMode = "idle";
    activeDetailsJobId = null;
    const inputEl = document.getElementById("searchInput");
    const resultsEl = document.getElementById("results");
    const detailsEl = document.getElementById("details");
    const statusEl = document.getElementById("status");

    inputEl.value = "";
    resultsEl.innerHTML = "";
    detailsEl.innerHTML = "";
    statusEl.innerText = "";

    lastQuery = "";
}

function resetUI() {
    resultsRequestId++;
    activeDetailsJobId = null;

    // ===== PARAR PROCESSOS =====
    if (jobsRefreshTimeout) {
        clearTimeout(jobsRefreshTimeout);
        jobsRefreshTimeout = null;
    }

    if (ingestInterval) {
        clearTimeout(ingestInterval);
        ingestInterval = null;
    }

    if (debounceTimer) {
        clearTimeout(debounceTimer);
        debounceTimer = null;
    }

    pollingActive = false;

    // ===== RESET ESTADO GLOBAL =====
    closeActiveRuntimeStream();
    lastQuery = "";
    currentMode = "idle";

    // ===== RESET INPUTS =====
    const searchInput = document.getElementById("searchInput");
    const urlInput = document.getElementById("urlInput");

    if (searchInput) searchInput.value = "";
    if (urlInput) urlInput.value = "";

    // ===== RESET SELECTS =====
    const statusFilter = document.getElementById("statusFilter");
    const sortOrder = document.getElementById("sortOrder");

    if (statusFilter) statusFilter.value = "";
    if (sortOrder) sortOrder.value = "desc";

    // ===== RESET CHECKBOXES =====
    const selectAll = document.getElementById("selectAll");
    if (selectAll) selectAll.checked = false;

    document.querySelectorAll(".select-item").forEach(cb => {
        cb.checked = false;
    });

    updateSelectedCount();

    // ===== RESET UI =====
    const resultsEl = document.getElementById("results");
    const detailsEl = document.getElementById("details");
    const statusEl = document.getElementById("status");
    const ingestStatusEl = document.getElementById("ingestStatus");

    if (resultsEl) resultsEl.innerHTML = "";
    if (detailsEl) detailsEl.innerHTML = "";
    if (statusEl) statusEl.innerText = "";
    if (ingestStatusEl) {
        delete ingestStatusEl.dataset.jobId;
        ingestStatusEl.innerText = "";
    }

}

function resetLegacyRuntimeVisualState() {

    resetLegacyRuntimeProgressVisuals();
    clearLegacyRuntimeTimelineVisuals();

    const runtimeStage =
        document.getElementById(
            "runtime-stage"
        );

    if (runtimeStage) {

        runtimeStage.innerText =
            "aguardando runtime...";
    }
}

function clearUrlInput() {
    const urlInput = document.getElementById("urlInput");
    const ingestStatus = document.getElementById("ingestStatus");

    if (urlInput) {
        urlInput.value = "";
    }

    // opcional: limpar mensagem de ingest (sem afetar estado global)
    if (ingestStatus) {
        delete ingestStatus.dataset.jobId;
        ingestStatus.innerText = "";
    }
}

function showSelectedMediaFile(input) {
    const name = input.files?.[0]?.name || "Nenhum arquivo selecionado";
    const nameEl = document.getElementById("selectedMediaFileName");
    if (nameEl) nameEl.textContent = name;
}

function getStatusLabel(status, phase = null) {
    if (!status) return "—";

    const normalized = status.toString().trim().toUpperCase();

    switch (normalized) {
        case "DONE":
            return "✔ Concluído";
        case "PROCESSING":
            if (phase === "QUEUED") return "Na fila";
            if (phase === "RETRY") return "Aguardando nova tentativa";
            if (phase === "ATTEMPT_FAILED") return "Tentativa interrompida";
            if (phase === "CONFIRMING") return "Confirmando resultado";
            return "⏳ Processando";
        case "CANCELED":
            return "⛔ Cancelado";
        case "FAILED":
            return "❌ Falhou";
        default:
            return normalized;
    }
}

function getRuntimeStageLabel(
    stage,
    status = null,
    phase = null
) {

    if (status === "DONE") {
        return "✔ Processamento concluído";
    }

    if (status === "FAILED") {
        return "❌ Falha no processamento";
    }

    if (status === "CANCELED") {
        return "⛔ Processamento cancelado";
    }

    if (phase === "QUEUED") return "Aguardando processamento";
    if (phase === "RETRY") return "Falha recuperável · aguardando nova tentativa";
    if (phase === "ATTEMPT_FAILED") return "Tentativa falhou · aguardando decisão da fila";
    if (phase === "CONFIRMING") return "Confirmando resultado";

    switch (
        String(stage || "")
            .trim()
            .toUpperCase()
        ) {

        case "DOWNLOADED":
            return "⬇ Download concluído";

        case "DOWNLOADING":
            return "Baixando mídia";
        case "GENERATING_AUDIO":
            return "Preparando áudio";
        case "AUDIO_GENERATED":
            return "Áudio preparado";
        case "FINALIZING":
            return "Finalizando processamento";
        case "TRANSCRIBING":
            return "🎧 Transcrevendo áudio";

        case "TRANSCRIBED":
            return "✔ Transcrição concluída";

        case "SUMMARIZING":
            return "🧠 Gerando resumo";

        case "SUMMARIZED":
            return "✔ Resumo concluído";

        default:
            return "Etapa ainda não confirmada";
    }
}

function renderResults(items, revision = ++runtimeRevision) {
    const results = document.getElementById("results");
    const remaining = new Map(Array.from(results.children, card => [card.dataset.jobId, card]));

    items.forEach((item, index) => {
        const jobId = String(item.jobId);
        const card = remaining.get(jobId) || createJobCard(jobId);
        remaining.delete(jobId);
        updateJobCard(card, item, revision);
        const current = results.children[index];
        if (current !== card) results.insertBefore(card, current || null);
    });

    remaining.forEach(card => card.remove());
    updateSelectedCount();
    syncSelectAll();
}

function createJobCard(jobId) {
    const card = document.createElement("div");
    card.className = "result-item";
    card.dataset.jobId = jobId;
    card.innerHTML = `
        <div class="result-header"><input type="checkbox" class="select-item"></div>
        <div class="result-link"><div class="result-content">
            <div class="result-thumbnail"><img alt="" style="display:none"></div>
            <div class="result-information">
                <div class="result-title"></div>
                <div class="result-snippet"></div>
                <div class="result-meta">
                    <span class="meta-status"></span>
                    <span class="meta-date"></span>
                    <span data-runtime-elapsed hidden></span>
                    <span class="meta-score" hidden></span>
                    <a class="result-open-label" target="_blank" rel="noopener noreferrer">Abrir Workspace →</a>
                </div>
                <div class="job-runtime" style="display:none">
                    <span data-runtime-stage></span>
                    <div class="job-runtime-progress" hidden>
                        <progress max="100" value="0"></progress>
                        <span data-runtime-progress-label></span>
                    </div>
                </div>
                <div class="job-runtime-actions">
                    <button type="button" class="btn-secondary" data-job-details>Ver detalhes</button>
                    <button type="button" class="btn-secondary" data-monitor-job hidden>Acompanhar</button>
                    <button type="button" class="btn-danger" data-cancel-job hidden>Cancelar</button>
                </div>
            </div>
        </div></div>
    `;

    const checkbox = card.querySelector(".select-item");
    checkbox.dataset.id = jobId;
    checkbox.addEventListener("change", () => {
        updateSelectedCount();
        syncSelectAll();
    });
    const image = card.querySelector("img");
    image.addEventListener("error", () => { image.style.display = "none"; });
    card.querySelector("[data-job-details]").addEventListener("click", () => openJobDetails(jobId));
    card.querySelector("[data-monitor-job]").addEventListener("click", () => monitorJobRuntime(jobId));
    const cancel = card.querySelector("[data-cancel-job]");
    cancel.addEventListener("click", () => cancelJobFromCard(jobId, cancel));
    card.addEventListener("click", event => {
        if (!event.target.closest("button, input, a")) openJobDetails(jobId);
    });
    card.addEventListener("dblclick", event => {
        if (!event.target.closest("button, input, a")) {
            window.open(card.querySelector(".result-open-label").href, "_blank", "noopener,noreferrer");
        }
    });
    return card;
}

function updateJobCard(card, item, revision = ++runtimeRevision) {
    const jobId = card.dataset.jobId;
    const title = item.title || "(sem título)";
    const state = hydrateJobRuntime(jobId, item, revision);
    if (state?.isTerminal) getRuntimeSession(jobId)?.awaitConfirmation();
    else if (state?.status === "PROCESSING") getRuntimeSession(jobId)?.restoreTransport();
    card.dataset.listedStatus = item.status;
    card.style.background = jobId === activeDetailsJobId ? "#e3f2fd" : "";
    card.querySelector(".select-item").setAttribute("aria-label", `Selecionar Job ${title}`);
    const link = card.querySelector(".result-open-label");
    link.href = `/job.html?jobId=${encodeURIComponent(jobId)}`;
    link.setAttribute("aria-label", `Abrir Workspace: ${title}`);

    const image = card.querySelector("img");
    const thumbnailUrl = frontendSecurity.safeHttpUrl(item.thumbnailUrl, window.location.href);
    if (thumbnailUrl && image.getAttribute("src") !== thumbnailUrl) {
        image.src = thumbnailUrl;
        image.style.display = "";
    } else if (!thumbnailUrl) {
        image.removeAttribute("src");
        image.style.display = "none";
    }

    card.querySelector(".result-title").textContent = title;
    const snippet = card.querySelector(".result-snippet");
    const safeSnippet = frontendSecurity.escapeHighlightedSnippet(item.snippet || "(sem snippet)");
    if (snippet.innerHTML !== safeSnippet) snippet.innerHTML = safeSnippet;
    card.querySelector(".meta-status").textContent = getStatusLabel(item.status);
    card.querySelector(".meta-date").textContent = new Date(item.createdAt).toLocaleString();
    const score = card.querySelector(".meta-score");
    score.hidden = !Number.isFinite(item.finalScore);
    score.textContent = score.hidden ? "" : `Score: ${item.finalScore.toFixed(2)}`;
    updateJobRuntimeCard(jobId, card);
    if (state && activeDetailsJobId === jobId) renderJobRuntime(jobId, state);
    else if (state) renderSubmissionStatus(jobId, state);
}

function openJobDetails(jobId) {
    const card = findJobCard(jobId);
    if (card?.dataset.jobStatus === "PROCESSING") {
        switchActiveRuntimeStream(jobId);
    }
    document.querySelectorAll(".result-item").forEach(item => {
        item.style.background = item.dataset.jobId === jobId ? "#e3f2fd" : "";
    });
    return loadDetails(jobId);
}

function findJobCard(jobId) {
    return Array.from(document.getElementById("results").children)
        .find(card => card.dataset.jobId === jobId);
}

function isFinishedJob(status) {
    return status === "DONE" || status === "FAILED" || status === "CANCELED";
}

function hydrateJobRuntime(jobId, job, revision) {
    let state = runtimeStateStore.get(jobId);
    if (state && state.hydrationVersion > revision) {
        // A newer live event owns the operation, but does not carry the Job start time.
        state.startedAt ??= job.startedAt ?? null;
        return null;
    }
    if (job.status !== "PROCESSING" && !isFinishedJob(job.status)) return null;
    if (!state || (state.isTerminal && job.status === "PROCESSING")) {
        state = createCanonicalRuntimeState(jobId);
        runtimeStateStore.set(jobId, state);
    }
    state.hydrationVersion = revision;
    state.status = job.status;
    state.startedAt = job.startedAt ?? state.startedAt;
    state.finishedAt = job.finishedAt ?? state.finishedAt;
    if (isFinishedJob(job.status)) {
        state.isTerminal = true;
        state.stage = state.phase = state.progress = null;
    } else {
        runtimeHydration.hydrateProcessingStageState(state, job);
    }
    return state;
}

function updateJobRuntimeCard(jobId, card = findJobCard(jobId)) {
    if (!card) return;

    const state = runtimeStateStore.get(jobId);
    const listedStatus = card.dataset.listedStatus;
    const status = state?.status || listedStatus;
    const processing = status === "PROCESSING" && !state?.isTerminal;
    card.dataset.jobStatus = status;
    card.querySelector(".meta-status").textContent = getStatusLabel(status, state?.phase);
    const elapsed = runtimeRenderer.elapsedLabel(state);
    const elapsedEl = card.querySelector("[data-runtime-elapsed]");
    elapsedEl.hidden = !elapsed;
    elapsedEl.textContent = elapsed ? `Desde o início: ${elapsed}` : "";

    const runtime = card.querySelector(".job-runtime");
    runtime.style.display = processing ? "" : "none";
    const progress = processing ? state?.progress : null;
    const measured = Number.isFinite(progress);
    runtime.querySelector("[data-runtime-stage]").textContent = processing
        ? `Etapa: ${getRuntimeStageLabel(state?.stage, status, state?.phase)}` : "";
    runtime.querySelector(".job-runtime-progress").hidden = !measured;
    runtime.querySelector("progress").value = measured ? progress : 0;
    runtime.querySelector("[data-runtime-progress-label]").textContent = measured ? `Download: ${progress.toFixed(1)}%` : "";

    const monitor = card.querySelector("[data-monitor-job]");
    monitor.hidden = !processing;
    monitor.textContent = activeJobId === jobId && activeRuntimeStream ? "Acompanhando" : "Acompanhar";
    card.querySelector("[data-cancel-job]").hidden = !processing;
}

function renderSubmissionStatus(jobId, state) {
    const banner = document.getElementById("ingestStatus");
    if (!state || banner?.dataset.jobId !== jobId) return;
    const activity = getRuntimeStageLabel(state.stage, state.status, state.phase);
    let label = activity;
    if (!state.isTerminal) {
        label = `${banner.dataset.action} · ${activity}`;
    } else if (state.status === "FAILED" && banner.dataset.resumeAvailable === "true") {
        label = "Job com falha · envie a URL novamente para retomar a partir da última etapa salva";
    } else if (banner.dataset.action === "Job existente") {
        label = state.status === "DONE" ? "Job já concluído · resultado reutilizado"
            : `${activity} · nenhuma nova execução iniciada`;
    }
    banner.textContent = `${label} · ${jobId}`;
}

function renderJobRuntime(jobId, state) {
    updateJobRuntimeCard(jobId);
    renderSubmissionStatus(jobId, state);
    if (state && activeDetailsJobId === jobId) {
        const status = document.querySelector("#details [data-job-status]");
        if (status && state.status) status.textContent = getStatusLabel(state.status, state.phase);
        orchestrateRuntimePanelRerender(jobId);
    }
}

function finishJobMonitoring(jobId) {
    if (activeJobId === jobId) closeActiveRuntimeStream();
    updateJobRuntimeCard(jobId);
    return refreshJobResults();
}

async function syncMonitoredJob(jobId, session) {
    const state = runtimeStateStore.get(jobId);
    if (!state || !session || session.syncing || getRuntimeSession(jobId) !== session) return;
    const version = state.version;
    const revision = ++runtimeRevision;
    session.syncing = true;
    let job;
    try {
        job = (await fetchJobDetails(jobId)).data;
    } catch (error) {
        if (getRuntimeSession(jobId) !== session) return;
        if (error.status === 404) {
            await finishJobMonitoring(jobId);
            return;
        }
        throw error;
    } finally {
        session.syncing = false;
    }
    if (job.id !== jobId || activeJobId !== jobId || getRuntimeSession(jobId) !== session ||
        runtimeStateStore.get(jobId) !== state || state.version !== version ||
        !hydrateJobRuntime(jobId, job, revision)) return;

    if (activeDetailsJobId === jobId) runtimeRenderer.hydrateJobSummary(job);
    renderJobRuntime(jobId, runtimeStateStore.get(jobId));
    if (isFinishedJob(job.status)) {
        try {
            runtimeListeners.get(jobId)?.onEvent?.("stage_changed", job);
        } finally {
            if (getRuntimeSession(jobId) === session) await finishJobMonitoring(jobId);
        }
    } else if (job.status === "PROCESSING") {
        session.restoreTransport();
    }
}

async function monitorJobRuntime(jobId) {
    switchActiveRuntimeStream(jobId);
    try {
        await syncMonitoredJob(jobId, getRuntimeSession(jobId));
    } catch (error) {
        console.warn("Erro ao carregar etapa do Job:", error);
    }
}

async function cancelJobFromCard(jobId, button) {
    if (cancelingJobIds.has(jobId)) return;
    cancelingJobIds.add(jobId);
    if (button) {
        button.disabled = true;
        button.textContent = "Cancelando...";
    }
    const status = document.getElementById("status");
    const execution = runtimeStateStore.get(jobId);

    try {
        const response = await fetch(`/jobs/${encodeURIComponent(jobId)}/cancel`, { method: "POST" });
        if (!response.ok) throw new Error("Não foi possível cancelar o Job");
        // A later submission may already own the same Job ID and a new SSE session.
        if (execution && runtimeStateStore.get(jobId) !== execution) return;

        if (!runtimeStateStore.has(jobId)) runtimeStateStore.set(jobId, createCanonicalRuntimeState(jobId));
        const state = runtimeStateApi.applyRuntimeMutation(
            jobId, "stage_changed", { jobId, status: "CANCELED" }, "fallback"
        );
        renderJobRuntime(jobId, state);
        await finishJobMonitoring(jobId);
        if (runtimeStateStore.get(jobId) === state && state.status === "CANCELED") {
            status.textContent = "Job cancelado";
        }
    } catch (error) {
        console.error("Erro ao cancelar Job:", error);
        status.textContent = "Erro ao cancelar Job";
    } finally {
        cancelingJobIds.delete(jobId);
        if (button) {
            button.disabled = false;
            button.textContent = "Cancelar";
        }
    }
}

function getSelectedJobIds() {
    return Array.from(document.querySelectorAll(".select-item:checked"))
        .map(el => el.dataset.id);
}

async function deleteSelected() {
    const ids = getSelectedJobIds();

    if (ids.length === 0) {
        alert("Selecione ao menos um item");
        return;
    }

    if (!confirm("Tem certeza que deseja deletar os itens selecionados?")) return;
    const deleteFiles = confirm("Remover também os arquivos locais dentro das pastas dos Jobs? Esta ação não pode ser desfeita. Cancelar mantém os arquivos.");
    try {
        await deleteJobs(ids, deleteFiles);
        loadJobs();
    } catch (error) {
        alert(`Falha na exclusão. ${error.message}`);
    }
}

async function deleteAll() {
    if (!confirm("Tem certeza que deseja deletar TODOS os jobs?")) return;
    const deleteFiles = confirm("Remover também os arquivos locais dentro das pastas dos Jobs? Esta ação não pode ser desfeita. Cancelar mantém os arquivos.");
    try {
        await deleteJobs([], deleteFiles);
        loadJobs();
    } catch (error) {
        alert(`Falha na exclusão. ${error.message}`);
    }
}

async function loadDetails(jobId) {
    const revision = ++runtimeRevision;
    const details = document.getElementById("details");
    activeDetailsJobId = jobId;
    details.textContent = "Carregando detalhes...";

    try {
        const response = await fetchJobDetails(jobId);
        if (activeDetailsJobId !== jobId) return;
        hydrateJobRuntime(jobId, response.data, revision);
        renderLegacyDetailsShellBridge(response.data);
        renderJobRuntime(jobId, runtimeStateStore.get(jobId));
    } catch (error) {
        if (activeDetailsJobId !== jobId) return;
        console.error("Erro ao carregar detalhes:", error);
        details.textContent = "Erro ao carregar detalhes";
    }
}

function mountLegacyRuntimeDetailsShell(
    detailsEl,
    job,
    createdAt,
    processingTime
) {

    detailsEl.innerHTML = `
        <div class="detail-block">
            <strong>Status:</strong> <span data-job-status></span>
        </div>

        <div class="detail-block">
            <strong>Criado em:</strong> <span data-created-at></span>
        </div>

        <div class="detail-block">
            <strong>Desde o início do Job:</strong> <span id="runtime-elapsed" data-processing-time></span>
        </div>

        <div class="detail-block">
            <strong>Título:</strong> <span data-job-title></span>
        </div>

        <div class="detail-block">
            <strong>Resumo:</strong>
            <pre id="job-summary"></pre>
        </div>
        
        <div class="detail-block">
            <strong>Etapa:</strong>

            <div
                id="runtime-stage"
                style="
                    margin-top:8px;
                    padding:10px;
                    border-radius:8px;
                    background:#f5f5f5;
                    font-weight:bold;
                "
            >
                aguardando runtime...
            </div>
        </div>

        <div class="detail-block" hidden>

            <strong>Progresso do download:</strong>

            <div
                style="
                    width:100%;
                    height:18px;
                    background:#e0e0e0;
                    border-radius:999px;
                    overflow:hidden;
                    margin-top:8px;
                "
            >
                <div
                    id="runtime-progress-bar"
                    style="
                        width:0%;
                        height:100%;
                        background:#1976d2;
                        transition:width 180ms linear;
                    "
                ></div>
            </div>

            <div
                id="runtime-progress-label"
                style="
                    margin-top:6px;
                    font-size:12px;
                    color:#666;
                "
            >

            </div>
        </div>

        <div class="detail-block">

            <strong>Timeline Runtime:</strong>

            <div
                id="runtime-timeline"
                style="
                    margin-top:10px;
                    display:flex;
                    flex-direction:column;
                    gap:8px;
                    max-height:240px;
                    overflow-y:auto;
                    padding-right:6px;
                "
            ></div>
        </div>
    `;

    detailsEl.querySelector("[data-job-status]").textContent = getStatusLabel(job.status);
    detailsEl.querySelector("[data-created-at]").textContent = createdAt;
    detailsEl.querySelector("[data-processing-time]").textContent = processingTime;
    detailsEl.querySelector("[data-job-title]").textContent = job.title || "(sem título)";
}

function renderLegacyDetailsShellBridge(job) {

    const detailsEl = document.getElementById("details");

    const createdAt = new Date(job.createdAt).toLocaleString();

    const processingTime = runtimeRenderer.elapsedLabel(job) || "—";

    const runtimeState =
        runtimeStateStore.get(job.id);

    const existingRuntimePanel =
        document.getElementById(
            "runtime-stage"
        );

    const isSameActiveJob =
        activeDetailsJobId === job.id;

    if (
        existingRuntimePanel &&
        isSameActiveJob
    ) {

        console.log(
            "[RENDER DETAILS] destructive rerender skipped",
            {
                jobId: job.id
            }
        );

        const summaryEl =
            document.getElementById(
                "job-summary"
            );

        if (summaryEl) {

            summaryEl.innerText =
                job.summary || "(vazio)";
        }

        orchestrateRuntimePanelRerender(job.id);

        return;
    }

    activeDetailsJobId = job.id;

    mountLegacyRuntimeDetailsShell(
        detailsEl,
        job,
        createdAt,
        processingTime
    );

    // 👇 conteúdo seguro (SEM warning)
    document.getElementById("job-summary").innerText =
        job.summary || "(vazio)";

    // ========================================
    // STATE-DRIVEN RUNTIME RESTORE
    // ========================================

    // evita reset destrutivo quando já existe
    // estado realtime preservado no store
    if (isFinishedJob(job.status) && !getRuntimeSession(job.id)) {
        runtimeRenderer.renderTerminalRuntime({ ...job, timeline: runtimeState?.timeline || [] });
    } else if (runtimeState) {

        console.log(
            "[RUNTIME UI] restore from store",
            {
                jobId: job.id,
                timelineSize:
                    runtimeState.timeline?.length || 0,
                progress:
                runtimeState.progress,
                stage:
                runtimeState.stage
            }
        );

        restoreRuntimeVisualState(runtimeState);

    } else {

        console.log(
            "[RUNTIME UI] initialize empty runtime",
            {
                jobId: job.id
            }
        );

        resetLegacyRuntimeVisualState();
    }
}

function followSubmission(result, banner) {
    const { jobId, status, stage, reused } = result;
    const queued = status === "QUEUED";
    const terminal = isFinishedJob(status);
    if (!queued && !terminal && status !== "PROCESSING") {
        throw new Error("Não foi possível confirmar o processamento do Job.");
    }

    const previous = runtimeStateStore.get(jobId);
    const newAttempt = queued || (!terminal && previous?.isTerminal);
    if (activeJobId === jobId && (newAttempt || terminal)) closeActiveRuntimeStream();
    if (newAttempt) {
        // Keep the Job clock, never the previous attempt's terminal flag, events or percentage.
        const fresh = createCanonicalRuntimeState(jobId);
        fresh.startedAt = previous?.startedAt ?? null;
        runtimeStateStore.set(jobId, fresh);
    }
    const state = hydrateJobRuntime(jobId, {
        status: queued ? "PROCESSING" : status, stage
    }, ++runtimeRevision);
    if (queued) state.phase = "QUEUED";
    banner.dataset.jobId = jobId;
    banner.dataset.resumeAvailable = String(status === "FAILED" && result.resumeAvailable === true);
    banner.dataset.action = queued ? (reused ? "Job retomado" : "Job criado")
        : terminal ? "Job existente" : "Job já ativo";
    renderJobRuntime(jobId, state);
    if (terminal) return;
    // Reconcile the current attempt even when the Job is outside the filtered list.
    if (reused && (newAttempt || activeJobId !== jobId)) monitorJobRuntime(jobId);
    else switchActiveRuntimeStream(jobId);
}

async function ingest() {
    const urlInput = document.getElementById("urlInput");
    const fileInput = document.getElementById("mediaFileInput");
    const statusEl = document.getElementById("ingestStatus");

    const url = urlInput.value.trim();
    const file = fileInput?.files?.[0];
    const button = document.getElementById(file ? "localIngestBtn" : "ingestBtn");
    delete statusEl.dataset.jobId;

    if (!url && !file) {
        statusEl.innerText = "Informe uma URL ou selecione um arquivo";
        return;
    }
    if (url && file) {
        statusEl.innerText = "Use a URL ou o arquivo, não ambos";
        return;
    }
    if (file && file.size === 0) {
        statusEl.innerText = "O arquivo selecionado está vazio";
        return;
    }

    button.disabled = true;
    urlInput.disabled = true;
    statusEl.innerText = "Enviando para processamento...";

    try {
        let data;
        if (file) {
            const controller = new AbortController();
            activeLocalUploadController = controller;
            data = await jobsApi.ingestLocalMedia(file, { signal: controller.signal });
        } else {
            data = await jobsApi.ingestYoutube(url);
        }

        if (!data?.data?.jobId) {
            throw new Error("Resposta inválida do servidor");
        }

        followSubmission(data.data, statusEl);
        if (currentMode === "search") search();
        else loadJobs();

        if (data.data.status === "CANCELED" || data.data.status === "FAILED") return;
        urlInput.value = "";
        if (fileInput) {
            fileInput.value = "";
            showSelectedMediaFile(fileInput);
        }

    } catch (err) {
        console.error("Erro no ingest:", err);

        if (err.name === "AbortError") {
            statusEl.innerText = file ? "Upload cancelado" : "Solicitação cancelada";
        } else {
            statusEl.innerText = err.message ||
                (file ? "Erro ao iniciar ingestão local" : "Erro ao processar URL");
        }
    } finally {
        activeLocalUploadController = null;
        button.disabled = false;
        urlInput.disabled = false;
    }
}

function pollStatus(jobId) {
    const statusEl = document.getElementById("ingestStatus");

    let isRunning = true;
    pollingActive = false;
    let attempts = 0;
    const maxAttempts = 120;

    const start = Date.now();
    const maxDuration = 6 * 60 * 1000;

    // limpa polling anterior
    if (ingestInterval) {
        clearTimeout(ingestInterval);
        ingestInterval = null;
    }

    async function executePoll() {

        if (!isRunning) {
            return;
        }

        if (Date.now() - start > maxDuration) {
            statusEl.innerText =
                "Processamento demorando mais que o esperado... (ainda em execução)";
            return;
        }

        attempts++;

        if (attempts > maxAttempts) {
            statusEl.innerText =
                "Processamento demorando mais que o esperado... (ainda em execução)";
            return;
        }

        try {

            const res = await fetch(`/ingest/${jobId}`);
            const data = await res.json();

            if (!res.ok || !data?.data) {
                throw new Error("Erro ao consultar status");
            }

            const job = { ...data.data, id: jobId };

            const elapsedSec =
                Math.floor((Date.now() - start) / 1000);

            updateIngestUI(job, elapsedSec);

            if (
                job.status === "DONE" ||
                job.status === "FAILED"
            ) {
                isRunning = false;
                pollingActive = true;
                return;
            }

            ingestInterval = setTimeout(
                executePoll,
                3000
            );

        } catch (err) {

            console.error("Erro no polling:", err);

            statusEl.innerText =
                "Erro ao acompanhar processamento";

            isRunning = false;
        }
    }

    executePoll();
}

function updateIngestUI(job, elapsedSec = null) {

    if (!job) {
        return;
    }

    // ownership hardening
    if (
        activeJobId &&
        job.id !== activeJobId
    ) {

        console.log(
            "[UI OWNERSHIP] ignored stale panel update",
            {
                incomingJobId: job.id,
                activeJobId
            }
        );

        return;
    }

    const statusEl = document.getElementById("ingestStatus");
    const detailsEl = document.getElementById("details");
    const searchInput = document.getElementById("searchInput");

    if (job.status === "PROCESSING") {
        const state = runtimeStateStore.get(job.id);
        const stage = getRuntimeStageLabel(state?.stage, job.status, state?.phase);

        const timeInfo =
            elapsedSec !== null
                ? ` (${elapsedSec}s)`
                : "";

        const nextText = `${stage}${timeInfo}`;

        if (statusEl.innerText !== nextText) {
            statusEl.innerText = nextText;
        }
        return;
    }

    if (job.status === "FAILED") {
        statusEl.innerText = "❌ Falha no processamento";
        return;
    }

    if (job.status === "DONE") {
        statusEl.innerText = "✔ Processamento concluído";

        const runtimePanelActive =
            document.getElementById("runtime-stage");

        if (!runtimePanelActive) {

            renderLegacyDetailsShellBridge(job);

        } else {

            // atualiza apenas resumo final
            const summaryEl =
                document.getElementById("job-summary");

            if (summaryEl) {

                summaryEl.innerText =
                    job.summary || "(vazio)";
            }

            const state = runtimeStateStore.get(job.id);
            if (state) {
                runtimeStateApi.applyRuntimeMutation(job.id, "stage_changed", { status: job.status }, "fallback");
                orchestrateRuntimePanelRerender(job.id);
            }
        }
        let query = "";

        if (job.summary) {
            query = job.summary.substring(0, 80);
            searchInput.value = query;
        }

        // evitar duplicação de botão
        if (!document.getElementById("searchGeneratedBtn")) {
            const button = document.createElement("button");
            button.id = "searchGeneratedBtn";
            button.innerText = "Buscar conteúdo gerado";

            button.onclick = () => {
                searchInput.value = query;
                search();
            };

            detailsEl.appendChild(button);
        }
    }
}

function scheduleJobsRefresh() {
    if (!pageSuspended && pollingActive && currentMode === "jobs" && jobsRefreshTimeout == null) {
        jobsRefreshTimeout = setTimeout(loadJobs, 4000);
    }
}

async function loadJobs() {
    if (pageSuspended) return;
    const requestId = ++resultsRequestId;
    const revision = ++runtimeRevision;
    const status = document.getElementById("status");
    const filter = document.getElementById("statusFilter")?.value || "";
    const sort = document.getElementById("sortOrder")?.value || "desc";
    currentMode = "jobs";
    pollingActive = true;
    clearTimeout(jobsRefreshTimeout);
    jobsRefreshTimeout = null;
    if (!document.getElementById("results").children.length) status.textContent = "Carregando jobs...";

    try {
        const response = await jobsApi.fetchJobs({ status: filter, sort, limit: 20 });
        if (requestId !== resultsRequestId) return;
        const items = response?.data?.items || [];
        renderResults(items, revision);
        status.textContent = items.length ? "" : "Nenhum job encontrado";

        if (items.some(item => item.status === "PROCESSING")) scheduleJobsRefresh();
        if (pendingRecoveryJobId) {
            const recover = pendingRecoveryJobId;
            pendingRecoveryJobId = null;
            if (!activeJobId && localStorage.getItem("activeRuntimeJobId") === recover) {
                await bootstrapRuntimeRecovery();
            }
        }
    } catch (error) {
        if (requestId !== resultsRequestId) return;
        const wasTracking = activeJobId || localStorage.getItem("activeRuntimeJobId") ||
            Array.from(document.getElementById("results").children).some(card => card.dataset.jobStatus === "PROCESSING");
        if (error.transient) {
            if (wasTracking && pollingActive) {
                status.textContent = "Conexão interrompida. Aguardando a aplicação para atualizar a lista…";
                scheduleJobsRefresh();
            } else {
                status.textContent = "Aplicação indisponível. Use Atualizar lista quando a conexão voltar.";
            }
            return;
        }
        console.error("Erro ao carregar jobs:", error);
        status.textContent = error.status ? `Erro ao carregar jobs (HTTP ${error.status})` : "Erro ao carregar jobs";
    }
}

function refreshJobResults() {
    if (currentMode === "search") return search();
    if (currentMode === "jobs") return loadJobs();
}

async function stopPolling() {

    if (activeLocalUploadController) {
        activeLocalUploadController.abort();
        activeLocalUploadController = null;
        return;
    }

    if (activeJobId && activeRuntimeStream) {
        return cancelJobFromCard(activeJobId);
    }

    pollingActive = false;

    if (jobsRefreshTimeout) {
        clearTimeout(jobsRefreshTimeout);
    }

    if (ingestInterval) {
        clearTimeout(ingestInterval);
    }

    document.getElementById("status").innerText =
        "Atualização pausada";

    document.getElementById("ingestStatus").innerText =
        "Processamento pausado";
}

function toggleSelectAll(master) {
    const checkboxes = document.querySelectorAll(".select-item");

    checkboxes.forEach(cb => {
        cb.checked = master.checked;
    });

    updateSelectedCount();
}

function updateSelectedCount() {
    const count = document.querySelectorAll(".select-item:checked").length;
    const el = document.getElementById("selectedCount");

    if (el) {
        el.innerText = `${count} selecionado(s)`;
    }
}

function syncSelectAll() {
    const all = document.querySelectorAll(".select-item");
    const checked = document.querySelectorAll(".select-item:checked");

    const selectAll = document.getElementById("selectAll");

    if (!selectAll) return;

    selectAll.checked = all.length > 0 && all.length === checked.length;
}

async function bootstrapRuntimeRecovery() {
    const jobId = localStorage.getItem("activeRuntimeJobId");
    if (!jobId || pageSuspended || activeJobId) return;

    try {
        const revision = ++runtimeRevision;
        const response = await fetchJobDetails(jobId);
        if (pageSuspended || activeJobId || localStorage.getItem("activeRuntimeJobId") !== jobId) return;
        const job = response.data;
        if (isFinishedJob(job.status)) {
            localStorage.removeItem("activeRuntimeJobId");
            return;
        }
        if (job.status !== "PROCESSING") return;

        hydrateJobRuntime(jobId, job, revision);
        if (runtimeStateStore.get(jobId)?.isTerminal) return;
        switchActiveRuntimeStream(jobId);
        if (!activeDetailsJobId) renderLegacyDetailsShellBridge(job);
        const state = runtimeStateStore.get(jobId);
        renderJobRuntime(jobId, state);
    } catch (error) {
        if (pageSuspended || activeJobId || localStorage.getItem("activeRuntimeJobId") !== jobId) return;
        if (error.status === 404) {
            localStorage.removeItem("activeRuntimeJobId");
            return;
        }
        if (error.transient) {
            pendingRecoveryJobId = jobId;
            scheduleJobsRefresh();
            return;
        }
        console.error("Erro ao recuperar acompanhamento:", error);
    }
}

window.addEventListener("pagehide", () => {
    pageSuspended = true;
    resultsRequestId++;
    clearTimeout(jobsRefreshTimeout);
    jobsRefreshTimeout = null;
    pendingRecoveryJobId = null;
    closeActiveRuntimeStream(true);
});

window.addEventListener("pageshow", event => {
    if (!event.persisted) return;
    pageSuspended = false;
    if (currentMode === "jobs" && pollingActive) loadJobs();
    bootstrapRuntimeRecovery();
});

window.addEventListener(
    "load",
    async () => {

        validateSubsystemBootstrap();

        await Promise.all([loadJobs(), bootstrapRuntimeRecovery()]);
    }
);
