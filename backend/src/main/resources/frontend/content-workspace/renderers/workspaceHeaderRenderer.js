function renderJobHeader(job) {
    const jobId =
        window.ContentWorkspaceState
            .workspaceState
            .activeWorkspaceJobId;

    return `
        <div class="workspace-job-header">
            <img
                class="workspace-job-thumbnail"
                src="${job.thumbnailUrl || ''}"
                alt=""
                onerror="this.style.display='none'"
            />
            <div class="workspace-job-details">
                <p class="workspace-eyebrow">Workspace do Job</p>
                <h2 class="workspace-job-title">${job.title || "(sem título)"}</h2>
                <div class="workspace-job-meta">
                    <span class="workspace-job-status">Status: ${job.status || "Indisponível"}</span>
                    <span class="workspace-job-id">ID: ${jobId || "Indisponível"}</span>
                </div>
            </div>
        </div>
    `;
}

window.WorkspaceHeaderRenderer = {
    renderJobHeader
};
