function renderJobHeader(job) {
    const security = window.FrontendSecurity;
    const jobId =
        window.ContentWorkspaceState
            .workspaceState
            .activeWorkspaceJobId;

    return `
        <div class="workspace-job-header">
            <img
                class="workspace-job-thumbnail"
                src="${security.escapeHtml(security.safeHttpUrl(job.thumbnailUrl || "", window.location.href))}"
                alt=""
                onerror="this.style.display='none'"
            />
            <div class="workspace-job-details">
                <p class="workspace-eyebrow">Workspace do Job</p>
                <h2 class="workspace-job-title">${security.escapeHtml(job.title || "(sem título)")}</h2>
                <div class="workspace-job-meta">
                    <span class="workspace-job-status">Status: ${security.escapeHtml(job.status || "Indisponível")}</span>
                    <span class="workspace-job-id">ID: ${security.escapeHtml(jobId || "Indisponível")}</span>
                </div>
            </div>
        </div>
    `;
}

window.WorkspaceHeaderRenderer = {
    renderJobHeader
};
