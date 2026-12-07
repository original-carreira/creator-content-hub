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
        return String(value ?? "")
            .split(/(<\/?b>)/gi)
            .map(part => /^<\/?b>$/i.test(part) ? part.toLowerCase() : escapeHtml(part))
            .join("");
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
