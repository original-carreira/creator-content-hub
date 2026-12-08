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

function closeActiveRuntimeStream() {
    const jobId = activeJobId;
    if (!jobId) return;

    runtimeStreamsByJob.delete(jobId);
    activeRuntimeStream?.close();
    activeRuntimeStream = null;
    activeJobId = null;
    if (localStorage.getItem("activeRuntimeJobId") === jobId) {
        localStorage.removeItem("activeRuntimeJobId");
    }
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

    runtimeRenderer.updateDownloadProgress(0);
}

// ========================================
// STATE-DRIVEN RENDERERS
// ========================================

function orchestrateRuntimePanelRerender(jobId) {

    if (!jobId) {
        return;
    }

    // ownership hardening
    if (jobId !== activeJobId) {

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

    console.log(
        "[SSE CONNECT ATTEMPT]",
        {
            jobId,
            existingConnection:
                runtimeConnections.has(jobId),
            activeJobId,
            existingStream:
                runtimeStreamsByJob.has(jobId)
        }
    );

    if (!jobId) {
        return;
    }

    const session =
        window.RuntimeSessionManager.createRuntimeSession(jobId);

    const reconnectState =
        session.reconnectState;

    if (!runtimeStateStore.has(jobId)) {
        runtimeStateStore.set(
            jobId,
            createCanonicalRuntimeState(jobId)
        );
        console.log(
            "[RUNTIME] canonical bootstrap initialized",
            { jobId }
        );
    }

    session.handlers = handlers;
    runtimeListeners.set(jobId, handlers);

    function connect() {

        const connectionGeneration =
            session.generation;

        session.activeConnectionGeneration =
            connectionGeneration;

        console.log(
            "[RUNTIME OWNERSHIP SNAPSHOT]",
            {
                jobId,

                activeJobId,

                hasRuntimeConnection:
                    runtimeConnections.has(jobId),

                hasRuntimeStream:
                    runtimeStreamsByJob.has(jobId),

                hasSession:
                    runtimeSessions.has(jobId),

                sessionGeneration:
                session?.generation,

                hasEventSource:
                    !!session?.eventSource,

                eventSourceReadyState:
                session?.eventSource?.readyState,

                reconnectAttempts:
                session?.reconnectState?.attempts,

                terminallyClosed:
                session?.reconnectState?.terminallyClosed
            }
        );

        if (
            session.generation !==
            connectionGeneration
        ) {

            console.log(
                "[SSE CONNECT ABORTED] stale generation",
                {
                    jobId,
                    expectedGeneration:
                    connectionGeneration,
                    currentGeneration:
                    session.generation,
                    ownerId:
                    session.ownerId
                }
            );

            return;
        }

        if (reconnectState.closedManually) {
            return;
        }

        if (
            runtimeConnectionLocks.get(jobId)
        ) {

            console.log(
                "[SSE CONNECT BLOCKED] connection lock active",
                jobId
            );

            return;
        }

        const reusableConnection =
            ensureRuntimeConnection(jobId);

        if (reusableConnection) {

            console.log(
                "[RUNTIME CONNECTION] transport reused",
                { jobId }
            );

            runtimeConnections.set(
                jobId,
                reusableConnection
            );

            return;
        }

        if (
            runtimeConnections.has(jobId)
        ) {

            console.log(
                "[SSE CONNECT BLOCKED] already connected",
                jobId
            );

            return;
        }

        runtimeConnectionLocks.set(
            jobId,
            true
        );

        const eventSource =
            new EventSource(`/jobs/${encodeURIComponent(jobId)}/events`);

        session.eventSource =
            eventSource;

        session.handlers = runtimeListeners.get(jobId);

        runtimeConnections.set(jobId, eventSource);

        eventSource.onopen = () => {

            reconnectState.attempts = 0;

            console.log(
                "[SSE] connected:",
                jobId
            );

            runtimeConnectionLocks.delete(
                jobId
            );
        };

        eventSource.onerror = () => {
            if (session.eventSource !== eventSource) return;
            runtimeConnectionLocks.delete(jobId);

            console.warn(
                "[SSE] disconnected:",
                jobId
            );

            eventSource.close();

            runtimeConnections.delete(jobId);

            if (session) {

                session.eventSource = null;
            }

            if (
                shouldSkipReconnect(
                    reconnectState
                )
            ) {

                if (
                    reconnectState.terminallyClosed
                ) {

                    console.log(
                        "[SSE] reconnect skipped (terminal stream):",
                        jobId
                    );
                }

                return;
            }

            orchestrateReconnect({
                reconnectState,
                maxReconnectAttempts:
                MAX_RUNTIME_RECONNECT_ATTEMPTS,
                baseReconnectDelay:
                BASE_RECONNECT_DELAY,
                session,
                jobId,
                runtimeReconnectTimers,
                shouldAbortReconnect,
                calculateReconnectDelay,
                clearReconnectTimer,
                scheduleReconnectTimer,
                registerReconnectTimer,
                executeReconnect,
                connect,
                shouldSkipReconnect
            });
        };

        [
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
                        if (activeJobId !== jobId || session.eventSource !== eventSource) return;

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

                        // stream_completed pode chegar vazio
                        if (
                            eventName === "stream_completed"
                        ) {

                            console.log(
                                "[SSE STREAM COMPLETED]",
                                jobId
                            );

                            finishJobMonitoring(jobId);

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
                        if (!payload.status) {
                            const terminalStatus = {
                                job_completed: "DONE",
                                job_failed: "FAILED",
                                dlq_transition: "FAILED"
                            }[eventName];
                            if (terminalStatus) payload.status = terminalStatus;
                        }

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
                        if (updatedRuntimeState?.isTerminal) finishJobMonitoring(jobId);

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
            if (
                reconnectState.closedManually ||
                reconnectState.terminallyClosed
            ) {

                clearInterval(fallbackSyncInterval);
                return;
            }

            try {

                const version = runtimeStateStore.get(jobId)?.version;
                const data = await fetchJobDetails(jobId);

                if (!data?.data) {
                    return;
                }

                const job = data.data;

                if (
                    getRuntimeSession(jobId) !== session ||
                    !isActiveRuntimeJob(
                        job.id,
                        activeJobId
                    )
                ) {

                    console.log(
                        "[FALLBACK IGNORE] inactive job",
                        job.id,
                        activeJobId
                    );

                    return;
                }

                if (activeDetailsJobId === jobId) {
                    runtimeRenderer.hydrateJobSummary(job);
                }
                const state = runtimeStateStore.get(jobId);
                if (!state || state.isTerminal) return;

                if (isFinishedJob(job.status)) {
                    const terminal = runtimeStateApi.applyRuntimeMutation(
                        jobId, "stage_changed",
                        { jobId, status: job.status, stage: job.stage }, "fallback"
                    );
                    renderJobRuntime(jobId, terminal);
                    runtimeListeners.get(jobId)?.onEvent?.("stage_changed", job);
                    finishJobMonitoring(jobId);
                    return;
                }
                if (job.status === "PROCESSING" && state.version === version &&
                    (version === 0 || session.eventSource?.readyState !== EventSource.OPEN)) {
                    hydrateJobRuntime(state, job);
                    renderJobRuntime(jobId, state);
                }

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
        const response = await searchJobs(query);
        if (requestId !== resultsRequestId) return;
        const items = response?.data?.items || [];
        renderResults(items);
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
    if (ingestStatusEl) ingestStatusEl.innerText = "";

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
        ingestStatus.innerText = "";
    }
}

function showSelectedMediaFile(input) {
    const name = input.files?.[0]?.name || "Nenhum arquivo selecionado";
    const nameEl = document.getElementById("selectedMediaFileName");
    if (nameEl) nameEl.textContent = name;
}

function getStatusLabel(status) {
    if (!status) return "—";

    const normalized = status.toString().trim().toUpperCase();

    switch (normalized) {
        case "DONE":
            return "✔ Concluído";
        case "PROCESSING":
            return "⏳ Processando";
        case "FAILED":
            return "❌ Falhou";
        default:
            return normalized;
    }
}

function getRuntimeStageLabel(
    stage,
    status = null
) {

    if (!stage && status === "DONE") {
        return "✔ Processamento concluído";
    }

    if (!stage && status === "FAILED") {
        return "❌ Falha no processamento";
    }

    if (!stage && status === "CANCELED") {
        return "⛔ Processamento cancelado";
    }

    switch (
        String(stage || "")
            .trim()
            .toUpperCase()
        ) {

        case "CREATED":
            return "⏳ Inicializando processamento";

        case "DOWNLOADED":
            return "⬇ Download concluído";

        case "TRANSCRIBING":
            return "🎧 Transcrevendo áudio";

        case "TRANSCRIBED":
            return "✔ Transcrição concluída";

        case "SUMMARIZING":
            return "🧠 Gerando resumo";

        case "SUMMARIZED":
            return "✔ Resumo concluído";

        case "COMPLETED":
            return "✔ Processamento concluído";

        default:
            return stage || "Processando...";
    }
}

function renderResults(items) {
    const results = document.getElementById("results");
    const remaining = new Map(Array.from(results.children, card => [card.dataset.jobId, card]));

    items.forEach((item, index) => {
        const jobId = String(item.jobId);
        const card = remaining.get(jobId) || createJobCard(jobId);
        remaining.delete(jobId);
        updateJobCard(card, item);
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

function updateJobCard(card, item) {
    const jobId = card.dataset.jobId;
    const title = item.title || "(sem título)";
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
}

function openJobDetails(jobId) {
    const card = findJobCard(jobId);
    if (card?.dataset.listedStatus === "PROCESSING" && !runtimeStateStore.get(jobId)?.isTerminal) {
        monitorJobRuntime(jobId);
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

function hydrateJobRuntime(state, job) {
    state.status = job.status;
    if (job.stage) state.stage = job.stage;
    else runtimeHydration.hydrateProcessingStageState(state, job);
}

function updateJobRuntimeCard(jobId, card = findJobCard(jobId)) {
    if (!card) return;

    const state = runtimeStateStore.get(jobId);
    const listedStatus = card.dataset.listedStatus;
    const status = listedStatus === "PROCESSING" ? state?.status || listedStatus : listedStatus;
    const processing = status === "PROCESSING" && !state?.isTerminal;
    card.dataset.jobStatus = status;
    card.querySelector(".meta-status").textContent = getStatusLabel(status);

    const runtime = card.querySelector(".job-runtime");
    runtime.style.display = processing ? "" : "none";
    if (processing) {
        const stage = state?.stage ? getRuntimeStageLabel(state.stage, status) : "aguardando atualização";
        const progress = Math.max(0, Math.min(100, state?.progress || 0));
        runtime.querySelector("[data-runtime-stage]").textContent = `Etapa: ${stage}`;
        runtime.querySelector(".job-runtime-progress").hidden = !progress;
        runtime.querySelector("progress").value = progress;
        runtime.querySelector("[data-runtime-progress-label]").textContent = `${progress.toFixed(1)}%`;
    }

    const monitor = card.querySelector("[data-monitor-job]");
    monitor.hidden = !processing;
    monitor.textContent = activeJobId === jobId && activeRuntimeStream ? "Acompanhando" : "Acompanhar";
    card.querySelector("[data-cancel-job]").hidden = !processing;
}

function renderJobRuntime(jobId, state) {
    updateJobRuntimeCard(jobId);
    if (state && activeDetailsJobId === jobId) {
        const status = document.querySelector("#details [data-job-status]");
        if (status && state.status) status.textContent = getStatusLabel(state.status);
        orchestrateRuntimePanelRerender(jobId);
    }
}

function finishJobMonitoring(jobId) {
    if (activeJobId === jobId) closeActiveRuntimeStream();
    updateJobRuntimeCard(jobId);
    return refreshJobResults();
}

async function monitorJobRuntime(jobId) {
    const stream = switchActiveRuntimeStream(jobId);
    try {
        const response = await fetchJobDetails(jobId);
        if (activeJobId !== jobId || activeRuntimeStream !== stream) return;
        const job = response.data;
        const state = runtimeStateStore.get(jobId);
        if (!state || state.isTerminal) return;

        if (isFinishedJob(job.status)) {
            const terminal = runtimeStateApi.applyRuntimeMutation(
                jobId, "stage_changed", { jobId, status: job.status, stage: job.stage }, "fallback"
            );
            renderJobRuntime(jobId, terminal);
            await finishJobMonitoring(jobId);
        } else if (job.status === "PROCESSING" && state.version === 0) {
            hydrateJobRuntime(state, job);
            renderJobRuntime(jobId, state);
        }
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

    try {
        const response = await fetch(`/jobs/${encodeURIComponent(jobId)}/cancel`, { method: "POST" });
        if (!response.ok) throw new Error("Não foi possível cancelar o Job");

        if (!runtimeStateStore.has(jobId)) runtimeStateStore.set(jobId, createCanonicalRuntimeState(jobId));
        const state = runtimeStateApi.applyRuntimeMutation(
            jobId, "stage_changed", { jobId, status: "CANCELED" }, "fallback"
        );
        renderJobRuntime(jobId, state);
        await finishJobMonitoring(jobId);
        status.textContent = "Job cancelado";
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
    const details = document.getElementById("details");
    activeDetailsJobId = jobId;
    details.textContent = "Carregando detalhes...";

    try {
        const response = await fetchJobDetails(jobId);
        if (activeDetailsJobId === jobId) renderLegacyDetailsShellBridge(response.data);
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
            <strong>Tempo de processamento:</strong> <span data-processing-time></span>
        </div>

        <div class="detail-block">
            <strong>Título:</strong> <span data-job-title></span>
        </div>

        <div class="detail-block">
            <strong>Resumo:</strong>
            <pre id="job-summary"></pre>
        </div>
        
        <div class="detail-block">
            <strong>Stage Atual:</strong>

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

        <div class="detail-block">

            <strong>Download Progress:</strong>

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
                0%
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

    detailsEl.querySelector("[data-job-status]").textContent = job.status || "Indisponível";
    detailsEl.querySelector("[data-created-at]").textContent = createdAt;
    detailsEl.querySelector("[data-processing-time]").textContent = processingTime;
    detailsEl.querySelector("[data-job-title]").textContent = job.title || "(sem título)";
}

function renderLegacyDetailsShellBridge(job) {

    const detailsEl = document.getElementById("details");

    const createdAt = new Date(job.createdAt).toLocaleString();

    let processingTime = "-";

    if (job.startedAt && job.finishedAt) {
        const duration = (job.finishedAt - job.startedAt) / 1000 / 60;
        processingTime = duration.toFixed(2) + " min";
    }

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
    if (runtimeState) {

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

async function ingest() {
    const urlInput = document.getElementById("urlInput");
    const fileInput = document.getElementById("mediaFileInput");
    const statusEl = document.getElementById("ingestStatus");

    const url = urlInput.value.trim();
    const file = fileInput?.files?.[0];
    const button = document.getElementById(file ? "localIngestBtn" : "ingestBtn");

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

        const jobId = data.data.jobId;

        if (currentMode === "search") search();
        else loadJobs();

        statusEl.innerText = `Job criado: ${jobId}`;
        urlInput.value = "";
        if (fileInput) {
            fileInput.value = "";
            showSelectedMediaFile(fileInput);
        }

        // ========================================
        // START REALTIME SSE
        // ========================================

        if (isFinishedJob(data.data.status)) return;

        switchActiveRuntimeStream(jobId, {
            onEvent(eventName, payload) {
                if (payload.status === "DONE") {
                    statusEl.textContent = "✔ Processamento concluído";
                } else if (payload.status === "FAILED") {
                    statusEl.textContent = "❌ Falha no processamento";
                }
            }
        });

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

            const job = data.data;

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

function applyTerminalRuntimeState(
    runtimeState,
    job
) {

    runtimeState.status =
        job.status;

    runtimeState.isTerminal = true;

    applyRuntimeProgressState(
        runtimeState,
        100
    );
}

function applyRuntimeProgressState(
    runtimeState,
    progress
) {

    runtimeState.progress =
        progress;
}

function applyRuntimeStageState(
    runtimeState,
    stage
) {

    runtimeState.stage =
        stage;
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
        let stage = "Inicializando...";
        let icon = "⏳";

        if (job.transcription && !job.summary) {
            stage = "Gerando resumo...";
            icon = "🧠";
        } else if (!job.transcription) {
            stage = "Transcrevendo áudio...";
            icon = "🎧";
        }

        const timeInfo =
            elapsedSec !== null
                ? ` (${elapsedSec}s)`
                : "";

        const nextText = `${icon} ${stage}${timeInfo}`;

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

            const runtimeStage =
                document.getElementById("runtime-stage");

            const isTerminalStatus =
                job.status === "DONE" ||
                job.status === "FAILED" ||
                job.status === "CANCELED";

            const runtimeState =
                runtimeStateStore.get(job.id);

            if (runtimeState) {

                // TERMINAL IMMUTABILITY
                if (runtimeState.isTerminal) {

                    console.log(
                        "[UPDATE INGEST UI] terminal runtime preserved",
                        job.id
                    );

                    orchestrateRuntimePanelRerender(job.id);

                    return;
                }

                if (isTerminalStatus) {

                    applyTerminalRuntimeState(
                        runtimeState,
                        job
                    );

                } else {

                    applyRuntimeStageState(
                        runtimeState,
                        runtimeState.stage ||
                        "CREATED"
                    );
                }

                console.log(
                    "[UPDATE INGEST UI] store update applied",
                    {
                        jobId: job.id,
                        status: runtimeState.status,
                        stage: runtimeState.stage
                    }
                );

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

async function loadJobs() {
    const requestId = ++resultsRequestId;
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
        renderResults(items);
        status.textContent = items.length ? "" : "Nenhum job encontrado";

        if (pollingActive && items.some(item => item.status === "PROCESSING")) {
            jobsRefreshTimeout = setTimeout(loadJobs, 4000);
        }
    } catch (error) {
        if (requestId !== resultsRequestId) return;
        console.error("Erro ao carregar jobs:", error);
        status.textContent = "Erro ao carregar jobs";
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
    if (!jobId) return;

    try {
        const response = await fetchJobDetails(jobId);
        if (activeJobId || localStorage.getItem("activeRuntimeJobId") !== jobId) return;
        const job = response.data;
        if (isFinishedJob(job.status)) {
            localStorage.removeItem("activeRuntimeJobId");
            return;
        }
        if (job.status !== "PROCESSING") return;

        switchActiveRuntimeStream(jobId);
        if (!activeDetailsJobId) renderLegacyDetailsShellBridge(job);
        const state = runtimeStateStore.get(jobId);
        if (state?.version === 0) {
            hydrateJobRuntime(state, job);
            renderJobRuntime(jobId, state);
        }
    } catch (error) {
        console.error("Erro ao recuperar acompanhamento:", error);
    }
}

window.addEventListener(
    "load",
    async () => {

        validateSubsystemBootstrap();

        await Promise.all([loadJobs(), bootstrapRuntimeRecovery()]);
    }
);
