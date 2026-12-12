function hydrateProcessingStageState(state, job) {
    if (state.isTerminal) return;
    const queue = job.runtime;
    // Search results and older responses can lack queue data. A checkpoint alone is not activity.
    if (!queue && (!job.stage || state.checkpoint === job.stage)) return;
    state.checkpoint = job.stage || null;
    state.stage = null;
    state.phase = null;
    state.progress = null;
    if (!queue) return;
    state.attemptFloor = queue.attemptStartedAt ?? queue.queuedAt;
    if (queue.queueStatus === "PENDING") {
        state.phase = queue.retryAt != null ? "RETRY" : "QUEUED";
        return;
    }
    const event = queue.activity;
    if (queue.queueStatus !== "PROCESSING" || !event || event.jobId !== state.jobId ||
        !Number.isFinite(queue.attemptStartedAt) || !(event.timestamp >= queue.attemptStartedAt)) return;
    if (event.event === "download_progress" ? job.stage !== "CREATED" : event.stage !== job.stage) return;
    if (state.lastEventTime == null || event.timestamp > state.lastEventTime) {
        state.lastEventTime = event.timestamp;
        state.eventsAtLastTime.clear();
    }
    applyActivity(state, event.event, event);
}

window.RuntimeHydration = { hydrateProcessingStageState };
