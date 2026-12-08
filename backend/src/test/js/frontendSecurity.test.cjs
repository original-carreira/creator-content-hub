const test = require("node:test");
const assert = require("node:assert/strict");
const fs = require("node:fs");
const vm = require("node:vm");
const { escapeHtml, escapeHighlightedSnippet, safeHttpUrl } = require("../../main/resources/frontend/security/rendering.js");

test("escapes untrusted title and snippet markup as text", () => {
    const payload = '<img src=x onerror="alert(1)"><script>alert(2)</script>';
    const escaped = escapeHtml(payload);

    assert.equal(escaped.includes("<img"), false);
    assert.equal(escaped.includes("<script"), false);
    assert.match(escaped, /&lt;img/);
});

test("keeps only plain backend bold markers for search highlighting", () => {
    const snippet = '<b>termo</b> <img src=x onerror="alert(1)"> <b onclick="alert(2)">x</b>';
    const rendered = escapeHighlightedSnippet(snippet);

    assert.match(rendered, /^<b>termo<\/b>/);
    assert.match(rendered, /&lt;img src=x onerror=/);
    assert.match(rendered, /&lt;b onclick=/);
    assert.equal((rendered.match(/<b>/g) || []).length, 1);
});

test("allows only HTTP and HTTPS media URLs", () => {
    assert.equal(safeHttpUrl("/jobs/123/thumbnail", "http://127.0.0.1:8080/"), "http://127.0.0.1:8080/jobs/123/thumbnail");
    assert.equal(safeHttpUrl("javascript:alert(1)", "http://127.0.0.1:8080/"), "");
    assert.equal(safeHttpUrl("data:text/html,alert(1)", "http://127.0.0.1:8080/"), "");
});

test("preserves every search highlight while escaping other markup", () => {
    const snippet = '<b><span class="highlight">inventário</span></b> e '
        + '<span class="highlight">inventário</span> '
        + '<span class="highlight" onclick="window.searchMarker = 1">texto</span>'
        + '<img src=x onerror="window.searchMarker = 1">';

    assert.equal(escapeHighlightedSnippet(snippet),
        '<b><span class="highlight">inventário</span></b> e '
        + '<span class="highlight">inventário</span> '
        + '&lt;span class=&quot;highlight&quot; onclick=&quot;window.searchMarker = 1&quot;&gt;texto&lt;/span&gt;'
        + '&lt;img src=x onerror=&quot;window.searchMarker = 1&quot;&gt;');
});

test("renders workspace titles as text and rejects executable thumbnail schemes", () => {
    const security = { escapeHtml, safeHttpUrl };
    const context = {
        window: {
            FrontendSecurity: security,
            ContentWorkspaceState: { workspaceState: { activeWorkspaceJobId: "job-1" } },
            location: { href: "http://127.0.0.1:8080/job.html" }
        },
        URL,
        URLSearchParams
    };
    const rendererPath = require.resolve("../../main/resources/frontend/content-workspace/renderers/workspaceHeaderRenderer.js");
    vm.runInNewContext(fs.readFileSync(rendererPath, "utf8"), context);

    const markup = context.renderJobHeader({
        title: '<img src=x onerror="alert(1)">',
        status: "DONE",
        thumbnailUrl: "javascript:alert(2)"
    });

    assert.match(markup, /&lt;img src=x onerror=/);
    assert.doesNotMatch(markup, /<img src=x onerror=/);
    assert.doesNotMatch(markup, /src="javascript:/);
});
