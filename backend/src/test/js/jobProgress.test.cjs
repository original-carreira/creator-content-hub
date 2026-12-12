const test = require("node:test");
const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");
const vm = require("node:vm");

function fixture() {
    const intervals = new Map();
    const timers = new Map();
    const elements = new Map();
    const storage = new Map();
    function element(id) {
        if (!elements.has(id)) elements.set(id, { style: {}, dataset: {} });
        return elements.get(id);
    }
    element("results").children = [];
    element("runtime-progress-label").closest = () => element("downloadBlock");
    class EventSource {
        static OPEN = 1;
        static CLOSED = 2;
        readyState = 1;
        events = new Map();
        addEventListener(name, action) { this.events.set(name, action); }
        close() { this.readyState = 2; }
        emit(name, payload) { this.events.get(name)({ data: JSON.stringify(payload) }); }
    }
    const app = vm.createContext({
        console: { log() {}, warn() {}, error: assert.fail },
        document: { getElementById: element },
        localStorage: { setItem: storage.set.bind(storage), getItem: storage.get.bind(storage),
            removeItem: storage.delete.bind(storage) },
        crypto: { randomUUID: () => "owner" }, EventSource, addEventListener() {},
        setInterval(fn, delay) { intervals.set(fn, delay); return fn; },
        clearInterval: fn => intervals.delete(fn),
        setTimeout(fn, delay) { timers.set(fn, delay); return fn; },
        clearTimeout: fn => timers.delete(fn)
    });
    app.window = app;
    for (const name of ["state/runtimeState", "state/runtimeHydration", "ui/runtimeRenderer",
        "api/jobsApi", "runtime/runtimeLifecycle", "runtime/runtimeCoordination",
        "runtime/runtimeSessionManager", "app"]) {
        const file = path.join(__dirname, "../../main/resources/frontend", name + ".js");
        vm.runInContext(fs.readFileSync(file, "utf8"), app, { filename: file });
    }
    const job = "a";
    const state = () => app.RuntimeState.runtimeStateStore.get(job);
    const session = () => app.RuntimeState.runtimeSessions.get(job);
    const emit = (name, timestamp, data = {}) => session().eventSource.emit(name, { jobId: job, timestamp, ...data });
    const response = data => ({ ok: true, json: async () => ({ success: true, data }) });
    app.fetch = async () => response({ status: "PROCESSING" });
    app.switchActiveRuntimeStream(job);
    return { app, element, intervals, timers, state, session, emit, response };
}

test("card e detalhes exibem inclusive 0% medido e limpam a barra ao preparar áudio", () => {
    const { app, state, emit, element } = fixture();
    const runtime = { style: {}, querySelector: element };
    const card = { dataset: { listedStatus: "PROCESSING" },
        querySelector: selector => selector === ".job-runtime" ? runtime : element(selector) };
    function render() {
        app.updateJobRuntimeCard("a", card);
        app.RuntimeRenderer.rerenderRuntimeProgress(state());
        app.RuntimeRenderer.rerenderRuntimeStage(state());
        assert.equal(element(".job-runtime-progress").hidden, element("downloadBlock").hidden);
        assert.equal(element("[data-runtime-stage]").textContent, "Etapa: " + element("runtime-stage").innerText);
    }
    for (const percent of [0, 95]) {
        emit("download_progress", 10 + percent, { stage: "DOWNLOADING", progress: percent });
        render();
        assert.equal(element("downloadBlock").hidden, false);
        assert.equal(element("[data-runtime-progress-label]").textContent, "Download: " + percent.toFixed(1) + "%");
        assert.equal(element("runtime-progress-label").innerText, percent.toFixed(1) + "%");
    }
    emit("stage_changed", 106, { stage: "DOWNLOADED" });
    render();
    assert.match(element("runtime-stage").innerText, /Download concluído/);
    emit("stage_started", 106, { stage: "DOWNLOADED", progress: 95 });
    render();
    assert.match(element("runtime-stage").innerText, /Preparando áudio/);
    assert.equal(element("downloadBlock").hidden, true);
    assert.equal(element("runtime-progress-label").innerText, "");
    emit("stage_started", 107, { stage: "AUDIO_GENERATED" });
    render();
    assert.match(element("runtime-stage").innerText, /Transcrevendo/);
});

test("falha de tentativa e fim do SSE mantêm o fallback até confirmação persistida", async () => {
    const { app, emit, session, state, response, intervals, timers } = fixture();
    const [tick] = intervals.keys();
    assert.equal(intervals.get(tick), 8000);
    emit("download_progress", 1, { stage: "DOWNLOADING", progress: 95 });
    emit("job_failed", 2, { status: "PROCESSING" });
    emit("stream_completed", 3);
    assert.equal(state().isTerminal, false);
    assert.equal(state().progress, null);
    const oldSource = session().eventSource;
    oldSource.onerror();
    const [reconnect] = timers.keys();
    reconnect();
    assert.notEqual(session().eventSource, oldSource);
    emit("download_progress", 1, { stage: "DOWNLOADING", progress: 95 });
    emit("job_failed", 2, { status: "PROCESSING" });
    assert.equal(state().timeline.length, 2);
    await tick();
    assert.equal(state().stage, null);
    emit("retry_scheduled", 4);
    emit("stage_started", 5, { stage: "CREATED" });
    emit("download_progress", 6, { stage: "DOWNLOADING", progress: 5 });
    assert.equal(state().progress, 5);
    emit("stage_changed", 7, { stage: "COMPLETED", status: "DONE" });
    emit("job_completed", 8);
    assert.equal(state().isTerminal, false);
    assert.equal(state().progress, null);
    app.fetch = async () => response({ status: "DONE" });
    await tick();
    assert.equal(state().status, "DONE");
    assert.equal(state().isTerminal, true);
    assert.equal(intervals.size, 0);
    assert.equal(session(), undefined);
});

test("detalhes sem id ou stage usam o ID solicitado e não inferem transcrição", async () => {
    const { app, response, state, intervals } = fixture();
    app.fetch = async () => response({ status: "PROCESSING", transcription: null });
    assert.equal((await app.JobsApi.fetchJobDetails("a")).data.id, "a");
    await [...intervals.keys()][0]();
    assert.equal(state().status, "PROCESSING");
    assert.equal(state().stage, null);
    assert.equal(app.getRuntimeStageLabel(state().stage, state().status), "Etapa ainda não confirmada");
    app.fetch = async () => response({ id: "b", status: "DONE" });
    await assert.rejects(app.JobsApi.fetchJobDetails("a"), /incompatíveis/);
});

test("vídeo local silencioso pode concluir após a preparação sem exibir download ou transcrição", async () => {
    const { state, emit, app, intervals, response } = fixture();
    emit("stage_started", 1, { stage: "DOWNLOADED", status: "PROCESSING" });
    assert.equal(state().stage, "GENERATING_AUDIO");
    assert.equal(state().progress, null);
    emit("stage_changed", 2, { stage: "COMPLETED", status: "DONE" });
    assert.equal(state().isTerminal, false);
    assert.equal(state().stage, null);
    app.fetch = async () => response({ status: "DONE" });
    await [...intervals.keys()][0]();
    assert.equal(state().isTerminal, true);
    assert.equal(state().progress, null);
});

test("uma resposta anterior à mudança de etapa ou de sessão não encerra o acompanhamento", async () => {
    const { app, emit, state, intervals, response } = fixture();
    const [tick] = intervals.keys();
    let resolve;
    app.fetch = () => new Promise(done => { resolve = done; });
    let pending = tick();
    emit("stage_started", 8, { stage: "AUDIO_GENERATED" });
    resolve(response({ status: "FAILED" }));
    await pending;
    assert.equal(state().stage, "TRANSCRIBING");
    assert.equal(state().isTerminal, false);
    pending = tick();
    app.switchActiveRuntimeStream("b");
    app.switchActiveRuntimeStream("a");
    resolve(response({ status: "CANCELED" }));
    await pending;
    assert.equal(state().isTerminal, false);
    assert.equal(state().stage, null);
});

for (const status of ["FAILED", "CANCELED"]) {
    test(status + " confirmado encerra o acompanhamento sem atribuir 100%", async () => {
        const { app, state, emit, intervals, response } = fixture();
        emit("download_progress", 1, { stage: "DOWNLOADING", progress: 50 });
        app.fetch = async () => response({ status });
        await [...intervals.keys()][0]();
        assert.equal(state().isTerminal, true);
        assert.equal(state().status, status);
        assert.equal(state().progress, null);
    });
}

test("fila, falha de tentativa e retry usam o mesmo rótulo no card e no painel", async () => {
    const { app, state, element, emit, response, intervals } = fixture();
    vm.runInContext("Date.now = () => 90000", app);
    const [tick] = intervals.keys();
    const runtime = { style: {}, querySelector: element };
    const card = { dataset: { listedStatus: "PROCESSING" },
        querySelector: selector => selector === ".job-runtime" ? runtime : element(selector) };
    const snapshot = { id: "a", status: "PROCESSING", stage: "AUDIO_GENERATED", startedAt: 10,
        runtime: { queueStatus: "PENDING", queuedAt: 12 } };
    app.fetch = async () => response(snapshot);
    function check(label) {
        app.updateJobRuntimeCard("a", card);
        app.RuntimeRenderer.rerenderRuntimeStage(state());
        assert.match(element("runtime-stage").innerText, label);
        assert.equal(element("[data-runtime-stage]").textContent, "Etapa: " + element("runtime-stage").innerText);
        assert.equal(element(".job-runtime-progress").hidden, true);
        assert.equal(element("[data-runtime-elapsed]").textContent, "Desde o início: " + element("runtime-elapsed").textContent);
    }
    await tick();
    check(/Aguardando processamento/);
    emit("stage_started", 20, { stage: "AUDIO_GENERATED", status: "PROCESSING" });
    check(/Transcrevendo/);
    emit("job_failed", 21, { stage: "AUDIO_GENERATED", status: "PROCESSING" });
    check(/Tentativa falhou/);
    emit("retry_scheduled", 22);
    check(/Falha recuperável/);
    snapshot.runtime.retryAt = 40;
    await tick();
    check(/aguardando nova tentativa/);
    snapshot.runtime = { queueStatus: "PROCESSING", queuedAt: 12, attemptStartedAt: 45 };
    await tick();
    check(/Etapa ainda não confirmada/);
    emit("stage_started", 30, { stage: "AUDIO_GENERATED" });
    check(/Etapa ainda não confirmada/);
    emit("stage_started", 46, { stage: "AUDIO_GENERATED" });
    check(/Transcrevendo/);
    assert.equal(intervals.size, 1);
});

test("reconexão só restaura a medida da tentativa e do Job correspondentes", async () => {
    const { app, state, response, intervals, session, timers, emit } = fixture();
    const [tick] = intervals.keys();
    const activity = { jobId: "a", event: "download_progress", stage: "DOWNLOADING", timestamp: 101, progress: 75 };
    const runtime = { queueStatus: "PROCESSING", queuedAt: 50, attemptStartedAt: 100, activity };
    app.fetch = async () => response({ status: "PROCESSING", stage: "CREATED", runtime });
    await tick();
    assert.equal(state().progress, 75);
    emit("stage_started", 100, { stage: "CREATED" });
    assert.equal(state().progress, 75);
    session().eventSource.onerror();
    assert.equal(state().progress, null);
    [...timers.keys()][0]();
    await tick();
    assert.equal(state().progress, 75);
    runtime.attemptStartedAt = 110;
    await tick();
    assert.equal(state().progress, null);
    activity.timestamp = 112;
    activity.jobId = "b";
    await tick();
    assert.equal(state().stage, null);
    emit("download_progress", 114, { stage: "DOWNLOADING", progress: 100 });
    assert.equal(state().progress, 100);
    assert.equal(state().isTerminal, false);
    emit("stage_started", 115, { stage: "DOWNLOADED" });
    emit("download_progress", 116, { stage: "DOWNLOADING", progress: 35 });
    assert.equal(state().stage, "GENERATING_AUDIO");
    assert.equal(state().progress, null);
});

test("tempo inclui fila, congela no fim e mantém a origem após retomada explícita", () => {
    const { app, state } = fixture();
    const label = app.RuntimeRenderer.elapsedLabel;
    app.hydrateJobRuntime("a", { status: "PROCESSING", startedAt: 1000, stage: "DOWNLOADED" }, 1);
    assert.equal(label(state(), 3724000), "01:02:03");
    assert.equal(state().stage, null);
    app.hydrateJobRuntime("a", { status: "CANCELED", startedAt: 1000, finishedAt: 21000 }, 3);
    assert.equal(label(state(), 80000), "00:00:20");
    app.hydrateJobRuntime("a", { status: "PROCESSING" }, 2);
    assert.equal(state().status, "CANCELED");
    app.hydrateJobRuntime("a", { status: "PROCESSING", startedAt: 1000,
        runtime: { queueStatus: "PENDING", queuedAt: 80000 } }, 4);
    assert.equal(state().phase, "QUEUED");
    assert.equal(label(state(), 81000), "00:01:20");
    assert.equal(label({ status: "DONE", startedAt: 1000 }, 2000), "");
});

test("conclusão pela lista preserva o callback e a sincronização final dos detalhes uma única vez", async () => {
    const { app, state, intervals, session, emit, response } = fixture();
    const events = [];
    app.switchActiveRuntimeStream("a", { onEvent: (name, payload) => events.push([name, payload.status]) });
    const [tick] = intervals.keys();
    emit("stage_started", 10, { stage: "TRANSCRIBED", status: "PROCESSING" });
    const done = { id: "a", status: "DONE", stage: "COMPLETED", startedAt: 1, finishedAt: 5010 };
    app.hydrateJobRuntime("a", done, vm.runInContext("++runtimeRevision", app));
    emit("job_completed", 20, { status: "DONE" });
    assert.equal(state().isTerminal, true);
    assert.equal(state().stage, null);
    app.fetch = async () => response(done);
    await tick();
    await tick();
    assert.deepEqual(events, [["stage_started", "PROCESSING"], ["stage_changed", "DONE"]]);
    assert.equal(intervals.size, 0);
    assert.equal(session(), undefined);
});
