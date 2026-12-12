async function fetchJobSnapshot(url, message) {
    try {
        const response = await fetch(url);
        if (!response.ok) {
            const error = new Error(`${message} (HTTP ${response.status})`);
            error.status = response.status;
            error.transient = [408, 502, 503, 504].includes(response.status);
            throw error;
        }
        const payload = await response.json();
        if (!payload?.success) throw new Error(message);
        return payload;
    } catch (error) {
        // Only transport failures and temporary HTTP responses participate in recovery.
        if (error.name === "TypeError" || error.name === "NetworkError") error.transient = true;
        throw error;
    }
}

async function fetchJobs({
                             status = "",
                             sort = "desc",
                             limit = 20
                         } = {}) {

    let url = `/jobs?limit=${limit}`;

    if (status) {
        url += `&status=${status}`;
    }

    url += `&sort=createdAt`;

    if (sort) {
        url += `&order=${sort}`;
    }

    return fetchJobSnapshot(url, "Erro ao carregar jobs");
}


async function fetchJobDetails(jobId) {

    const data = await fetchJobSnapshot(`/jobs/${encodeURIComponent(jobId)}`, "Erro ao carregar detalhes");

    if (!data.data || (data.data.id != null && data.data.id !== jobId)) {
        throw new Error("Detalhes incompatíveis com o Job solicitado");
    }
    return { ...data, data: { ...data.data, id: jobId } };
}

async function searchJobs(query) {

    const res = await fetch(
        `/jobs/search?q=${encodeURIComponent(query)}`
    );

    if (!res.ok) {
        throw new Error("Erro na requisição");
    }

    return await res.json();
}

async function apiErrorMessage(res, fallback) {
    try {
        const payload = await res.json();
        return payload?.error?.message || fallback;
    } catch (_error) {
        return fallback;
    }
}

async function deleteJobs(jobIds = [], deleteFiles = false) {

    const res = await fetch("/jobs/delete", {
        method: "POST",
        headers: {
            "Content-Type": "application/json"
        },
        body: JSON.stringify({
            jobIds,
            deleteFiles
        })
    });

    const result = await res.json();
    if (!res.ok || !result.success) {
        throw new Error(result.error?.message || "Erro ao deletar jobs");
    }

    return result;
}

async function ingestYoutube(url) {

    const res = await fetch("/ingest/youtube", {
        method: "POST",
        headers: {
            "Content-Type": "application/json"
        },
        body: JSON.stringify({
            url
        })
    });

    if (!res.ok) {
        throw new Error(await apiErrorMessage(res, "Erro ao iniciar ingestão"));
    }

    return await res.json();
}

async function ingestLocalMedia(file, { signal } = {}) {
    const body = new FormData();
    body.append("file", file);
    const res = await fetch("/ingest/local", { method: "POST", body, signal });
    if (!res.ok) {
        throw new Error(await apiErrorMessage(res, "Erro ao iniciar ingestão local"));
    }
    return await res.json();
}

async function createMediaNavigationContext(
    assetId,
    ranges
) {

    const res = await fetch(
        "/media-navigation-contexts",
        {
            method: "POST",

            headers: {
                "Content-Type": "application/json"
            },

            body: JSON.stringify({
                assetId,
                ranges
            })
        }
    );

    if (!res.ok) {
        throw new Error(
            "Erro ao criar Media Navigation Context"
        );
    }

    return await res.json();
}

async function getMediaNavigationContextByAsset(
    assetId
) {

    const res = await fetch(
        `/media-navigation-contexts/by-asset/${assetId}`
    );

    if (res.status === 404) {
        return null;
    }

    if (!res.ok) {
        throw new Error(
            "Erro ao carregar Media Navigation Context"
        );
    }

    const payload =
        await res.json();

    return payload.data;
}

window.JobsApi = {
    fetchJobs,
    fetchJobDetails,
    searchJobs,
    deleteJobs,
    ingestYoutube,
    ingestLocalMedia,
    createMediaNavigationContext,
    getMediaNavigationContextByAsset
};
