// ========================================
// RUNTIME STATE STORES
// ========================================

const runtimeConnections = new Map();

const runtimeConnectionLocks = new Map();

const runtimeReconnectTimers = new Map();

const runtimeSessions = new Map();

const runtimeListeners = new Map();

const runtimeReconnectStates = new Map();

const runtimeStateStore = new Map();

const runtimeStreamsByJob = new Map();

const runtimeFallbackIntervals = new Map();

// Order HTTP snapshots against SSE mutations without comparing client and server clocks.
let runtimeRevision = 0;

// ========================================
// CONSTANTS
// ========================================

const TERMINAL_STATUSES = new Set([
    "DONE",
    "FAILED",
    "CANCELED"
]);

// ========================================
// CANONICAL STATE
// ========================================

function createCanonicalRuntimeState(jobId) {

    return {
        jobId,
        version: 0,
        status: null,
        stage: null,
        checkpoint: null,
        phase: null,
        startedAt: null,
        finishedAt: null,
        attemptFloor: null,
        progress: null,
        timeline: [],
        isTerminal: false,
        lastUpdate: Date.now(),
        lastEventTime: null,
        eventsAtLastTime: new Set(),
        hydrationVersion: 0
    };
}

// ========================================
// TERMINAL CHECK
// ========================================

function isTerminalRuntime(runtimeState) {

    if (!runtimeState) {
        return false;
    }

    return TERMINAL_STATUSES.has(
        runtimeState.status
    );
}

// ========================================
// MUTATION ENGINE
// ========================================

function applyActivity(state, eventName, payload) {
    if (eventName === "download_progress") {
        if (payload.stage !== "DOWNLOADING" || !Number.isFinite(payload.progress) ||
            payload.progress < 0 || payload.progress > 100 ||
            (state.checkpoint && state.checkpoint !== "CREATED") ||
            (state.phase && state.phase !== "QUEUED")) return false;
        state.checkpoint = "CREATED";
        state.stage = "DOWNLOADING";
        state.phase = null;
        state.progress = payload.progress;
        return true;
    }
    state.stage = null;
    state.progress = null;
    state.phase = null;
    switch (eventName) {
        case "resume_started":
        case "stage_started":
            state.checkpoint = payload.stage || null;
            if (eventName === "stage_started") {
                state.stage = {
                    CREATED: "DOWNLOADING", DOWNLOADED: "GENERATING_AUDIO", AUDIO_GENERATED: "TRANSCRIBING",
                    TRANSCRIBED: "SUMMARIZING", SUMMARIZED: "FINALIZING"
                }[payload.stage] || null;
            }
            break;
        case "stage_changed":
            state.checkpoint = payload.stage || null;
            if (payload.stage === "COMPLETED" || TERMINAL_STATUSES.has(payload.status)) {
                state.phase = "CONFIRMING";
            } else if (payload.stage !== "CREATED") {
                state.stage = state.checkpoint;
            }
            break;
        case "job_failed":
            state.phase = payload.status === "FAILED" ? "CONFIRMING" : "ATTEMPT_FAILED";
            break;
        case "retry_scheduled":
            state.phase = "RETRY";
            break;
        case "orphan_recovered":
            state.phase = "QUEUED";
            break;
        case "job_completed":
        case "dlq_transition":
            state.phase = "CONFIRMING";
            break;
    }
    return true;
}

function applyRuntimeMutation(
    jobId,
    eventName,
    payload = {},
    source = "unknown"
) {

    if (!jobId) {
        return null;
    }

    let runtimeState =
        runtimeStateStore.get(jobId);

    if (!runtimeState) {

        runtimeState =
            createCanonicalRuntimeState(jobId);

        runtimeStateStore.set(
            jobId,
            runtimeState
        );

        console.log(
            "[RUNTIME] canonical state created",
            { jobId }
        );
    }

// ========================================
// TERMINAL IMMUTABILITY
// ========================================

    if (runtimeState.isTerminal) {

        console.log(
            "[terminal_runtime_preserved]",
            {
                jobId,
                source,
                eventName
            }
        );

        return runtimeState;
    }

    if (source === "sse_primary") {
        // A reconnect replays events. Distinct events can share the same millisecond.
        const time = payload.timestamp;
        if (Number.isFinite(time)) {
            if (runtimeState.attemptFloor != null && time < runtimeState.attemptFloor) return null;
            const key = JSON.stringify([eventName, payload.stage, payload.progress, payload.status]);
            if (runtimeState.lastEventTime !== null && time < runtimeState.lastEventTime) return null;
            if (time !== runtimeState.lastEventTime) runtimeState.eventsAtLastTime.clear();
            if (runtimeState.eventsAtLastTime.has(key)) return null;
            runtimeState.lastEventTime = time;
            runtimeState.eventsAtLastTime.add(key);
        }
    }

    if (source === "fallback" && TERMINAL_STATUSES.has(payload.status)) {
        runtimeState.status = payload.status;
        runtimeState.isTerminal = true;
        runtimeState.stage = null;
        runtimeState.phase = null;
        runtimeState.progress = null;
        runtimeState.startedAt = payload.startedAt ?? runtimeState.startedAt;
        runtimeState.finishedAt = payload.finishedAt ?? null;
    } else {
        if (!applyActivity(runtimeState, eventName, payload)) return null;
        if (payload.status === "PROCESSING" || !runtimeState.status) runtimeState.status = "PROCESSING";
    }

// ========================================
// TIMELINE APPEND-ONLY
// ========================================

    runtimeState.timeline.push({
        event: eventName,
        payload,
        timestamp: Date.now(),
        source
    });

// proteção memória
    if (runtimeState.timeline.length > 50) {

        runtimeState.timeline.shift();
    }

// ========================================
// METADATA
// ========================================

    runtimeState.version++;
    runtimeState.hydrationVersion = ++runtimeRevision;

    runtimeState.lastUpdate =
        Date.now();

    console.log(
        "[runtime_snapshot_updated]",
        {
            jobId,
            version: runtimeState.version,
            source,
            eventName,
            status: runtimeState.status,
            stage: runtimeState.stage,
            progress: runtimeState.progress,
            timeline:
            runtimeState.timeline.length
        }
    );

    return runtimeState;
}

// ========================================
// GLOBAL EXPORT
// ========================================

window.RuntimeState = {

    runtimeConnections,
    runtimeConnectionLocks,
    runtimeReconnectTimers,
    runtimeSessions,
    runtimeListeners,
    runtimeReconnectStates,
    runtimeStateStore,
    runtimeStreamsByJob,
    runtimeFallbackIntervals,

    TERMINAL_STATUSES,

    createCanonicalRuntimeState,
    applyRuntimeMutation,
    isTerminalRuntime
};
