(function (root) {
    function escapeHtml(value) {
        return String(value ?? "")
            .replaceAll("&", "&amp;")
            .replaceAll("<", "&lt;")
            .replaceAll(">", "&gt;")
            .replaceAll('"', "&quot;")
            .replaceAll("'", "&#39;");
    }

    function escapeHighlightedSnippet(value) {
        const snippet = String(value ?? "");
        const highlights = /<\/?b>|<span class="highlight">([^<>]*)<\/span>/gi;
        let rendered = "";
        let offset = 0;
        for (const match of snippet.matchAll(highlights)) {
            rendered += escapeHtml(snippet.slice(offset, match.index));
            rendered += match[1] === undefined
                ? match[0].toLowerCase()
                : `<span class="highlight">${escapeHtml(match[1])}</span>`;
            offset = match.index + match[0].length;
        }
        return rendered + escapeHtml(snippet.slice(offset));
    }

    function safeHttpUrl(value, baseUrl) {
        if (value == null || String(value).trim() === "") return "";
        try {
            const parsed = new URL(String(value), baseUrl);
            return parsed.protocol === "http:" || parsed.protocol === "https:"
                ? parsed.href
                : "";
        } catch (_) {
            return "";
        }
    }

    const api = { escapeHtml, escapeHighlightedSnippet, safeHttpUrl };
    if (typeof module !== "undefined" && module.exports) module.exports = api;
    if (root) root.FrontendSecurity = api;
})(typeof window !== "undefined" ? window : globalThis);
