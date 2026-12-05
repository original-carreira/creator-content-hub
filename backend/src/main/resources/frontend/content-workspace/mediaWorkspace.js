function mountMediaWorkspace({ jobId, containerId = "mediaContent", assets: initialAssets = null }) {
    const container = document.getElementById(containerId);
    if (!container) {
        console.error("[MEDIA WORKSPACE] container not found", containerId);
        return;
    }

const getJobId = () => jobId;

    function parseTemporalInput(
        value
    ) {

        const normalizedValue =
            value.trim();

        if (
            normalizedValue === ""
        ) {
            return Number.NaN;
        }

        if (
            /^\d+$/.test(
                normalizedValue
            )
        ) {

            return Number(
                normalizedValue
            );
        }

        const parts =
            normalizedValue.split(
                ":"
            );

        if (
            parts.length !== 2 &&
            parts.length !== 3
        ) {
            return Number.NaN;
        }

        const numericParts =
            parts.map(
                part => Number(part)
            );

        if (
            numericParts.some(
                Number.isNaN
            )
        ) {
            return Number.NaN;
        }

        if (
            parts.length === 2
        ) {

            const [
                minutes,
                seconds
            ] = numericParts;

            return (
                minutes * 60 +
                seconds
            );
        }

        const [
            hours,
            minutes,
            seconds
        ] = numericParts;

        return (
            hours * 3600 +
            minutes * 60 +
            seconds
        );
    }

    function formatVideoTime(
        totalSeconds
    ) {

        if (
            totalSeconds === null ||
            Number.isNaN(totalSeconds)
        ) {
            return "--";
        }

        const seconds =
            Math.floor(totalSeconds);

        const hours =
            Math.floor(
                seconds / 3600
            );

        const minutes =
            Math.floor(
                (seconds % 3600) / 60
            );

        const remainingSeconds =
            seconds % 60;

        return [
            hours,
            minutes,
            remainingSeconds
        ]
            .map(
                value =>
                    String(value)
                        .padStart(
                            2,
                            "0"
                        )
            )
            .join(":");
    }

    async function loadJob() {

        const jobId =
            getJobId();

        if (!jobId) {

            document.getElementById(containerId).innerText =
                "Job inválido";

            return;
        }

        try {

            const mediaAssets = Array.isArray(initialAssets)
                ? initialAssets
                : await (async () => {
                    const response = await fetch(`/jobs/${jobId}/assets`);
                    const payload = await response.json();
                    return payload.data;
                })();

            renderMediaCenter(mediaAssets);

        } catch (error) {

            console.error(
                "[MEDIA CENTER LOAD ERROR]",
                error
            );

            document.getElementById(containerId).innerText =
                "Erro ao carregar mídia";
        }
    }

    const selectionsByAsset = new Map();

    function renderMediaCenter(assets, requestedAssetId = null) {

        /*
         * ============================================================
         * FASE 1
         * Renderização do Media Workspace
         * ============================================================
         */

        const mediaAssets = (assets || []).filter(asset =>
            asset.assetType === "VIDEO" || asset.assetType === "AUDIO"
        );
        const mediaAsset = mediaAssets.find(asset => asset.assetId === requestedAssetId) ||
            mediaAssets.find(asset => asset.assetType === "VIDEO") || mediaAssets[0] || null;
        const escapeAttribute = value => String(value).replaceAll("&", "&amp;")
            .replaceAll('"', "&quot;").replaceAll("<", "&lt;").replaceAll(">", "&gt;");
        const playerMarkup = !mediaAsset
            ? `<p>Nenhuma mídia disponível para este Job.</p>`
            : mediaAsset.assetType === "AUDIO"
                ? window.AudioWorkspaceRenderer.renderAudioPlayerWorkspace(mediaAsset)
                : window.VideoWorkspaceRenderer.renderVideoWorkspace([mediaAsset]);
        const selectorMarkup = mediaAssets.length > 1
            ? `<label class="media-asset-selector">Mídia
                <select id="mediaAssetSelector" aria-label="Selecionar mídia">
                    ${mediaAssets.map((asset, index) => `<option value="${escapeAttribute(asset.assetId)}" ${asset.assetId === mediaAsset?.assetId ? "selected" : ""}>${asset.assetType === "AUDIO" ? "Áudio" : "Vídeo"} ${index + 1}</option>`).join("")}
                </select>
               </label>`
            : "";
        document.getElementById(containerId).innerHTML = `${selectorMarkup}${playerMarkup}`;
        const assetSelector = document.getElementById("mediaAssetSelector");
        assetSelector?.addEventListener("change", () => {
            window.ContentWorkspaceState.clearClipSelection();
            renderMediaCenter(assets, assetSelector.value);
        });

        /*
         * ============================================================
         * FASE 2
         * Resolução das referências do DOM
         *
         * Nesta fase nenhum comportamento é executado.
         * Apenas são resolvidas todas as referências
         * necessárias para as fases seguintes.
         * ============================================================
         */

        const mediaElement = document.getElementById(containerId).querySelector("video, audio");
        const playbackStatus = document.getElementById("mediaPlaybackStatus");
        if (mediaElement && playbackStatus) {
            mediaElement.addEventListener("loadstart", () => {
                playbackStatus.textContent = "Preparando reprodução…";
            });
            mediaElement.addEventListener("loadeddata", () => {
                playbackStatus.textContent = "";
            });
            mediaElement.addEventListener("error", () => {
                playbackStatus.textContent = "Não foi possível reproduzir esta mídia.";
            });
        }

        const markInButton =
            document.getElementById(
                "clipMarkInButton"
            );

        const markOutButton =
            document.getElementById(
                "clipMarkOutButton"
            );

        const clearSelectionButton =
            document.getElementById(
                "clipClearSelectionButton"
            );

        const saveSelectionButton =
            document.getElementById(
                "clipSaveSelectionButton"
            );

        const durationDisplay =
            document.getElementById(
                "videoDurationDisplay"
            );

        const currentTimeDisplay =
            document.getElementById(
                "videoCurrentTimeDisplay"
            );

        const seekInput =
            document.getElementById(
                "videoSeekInput"
            );

        const seekButton =
            document.getElementById(
                "videoSeekButton"
            );

        const feedbackElement =
            document.getElementById(
                "videoSeekFeedback"
            );

        const clipSelectionDisplay =
            document.getElementById(
                "clipSelectionDisplay"
            );

        const materializedSelectionsList =
            document.getElementById(
                "materializedSelectionsList"
            );

        const clearAllMaterializedSelectionsButton =
            document.getElementById(
                "clearAllMaterializedSelectionsButton"
            );

        const materializedSelectionExportFeedback =
            document.getElementById(
                "materializedSelectionExportFeedback"
            );

        /*
         * ============================================================
         * FASE 3
         * Criação dos domínios
         *
         * Nesta fase todos os domínios do Media Workspace são materializados.
         *
         * Cada domínio permanece isolado durante esta etapa.
         *
         * Nenhum domínio é inicializado.
         * Nenhuma integração entre domínios ocorre nesta fase.
         * A integração permanece concentrada exclusivamente no Composition Root
         * durante as fases subsequentes.
         * ============================================================
         */

        const clipSelectionController =
            window.ClipSelectionController
                .createClipSelectionController(
                    window.ContentWorkspaceState
                );

        let selectionCollectionController = selectionsByAsset.get(mediaAsset?.assetId);
        if (!selectionCollectionController) {
            selectionCollectionController = window.SelectionCollectionController
                .createSelectionCollectionController({ onChange: updateMaterializedSelectionsDisplay });
            if (mediaAsset) selectionsByAsset.set(mediaAsset.assetId, selectionCollectionController);
        }
        selectionCollectionController.setOnChange?.(updateMaterializedSelectionsDisplay);

        const selectionWorkspace =
            window.SelectionWorkspace
                .createSelectionWorkspace({

                    clipSelectionController,

                    selectionCollectionController

                });

        const selectionEditingController =
            window.SelectionEditingController
                .createSelectionEditingController({

                    clipSelectionController,

                    selectionWorkspace

                });

        const clipOperationsController =
            window.ClipOperationsController
                .createClipOperationsController({

                    clipSelectionController

                });

        const clipOperationsApi =
            clipOperationsController
                .getApi();

        const mediaOperationsController =
            window.MediaOperationsController
                .createMediaOperationsController();

        const mediaOperationsApi =
            mediaOperationsController
                .getApi();

        /*
         * ============================================================
         * FASE 4
         * Inicialização dos domínios
         *
         * Nesta fase ocorre apenas a inicialização
         * dos componentes que possuem ciclo de vida.
         * ============================================================
         */

        window.TimelineWorkspace
            .initialize({

                videoElement: mediaElement

            });

        mediaOperationsController
            .initialize();

        /*
         * ============================================================
         * FASE 5
         * Integração entre domínios
         *
         * Este bloco representa o Composition Root
         * entre Timeline e Media Workspace.
         *
         * Toda integração futura da Timeline deverá
         * permanecer concentrada nesta região.
         * ============================================================
         */

        window.TimelineWorkspace
            .setSeekHandler({

                handler: requestedTime => {

                    mediaElement.currentTime =
                        requestedTime;

                }

            });

        /*
         * ============================================================
         * Selection Editing
         *
         * Contrato de integração entre Timeline
         * e Selection Editing.
         *
         * Nesta etapa apenas o ponto de integração
         * é materializado.
         *
         * Nenhuma comunicação entre os domínios
         * ocorre durante esta Foundation.
         * ============================================================
         */

        window.TimelineWorkspace
            .setTimelineInteractionHandler({

                handler: timelineInteraction => {

                    selectionEditingController
                        .handleTimelineInteraction(
                            timelineInteraction
                        );

                    /* S-02
                     * O Composition Root permanece responsável por sincronizar
                     * a representação visual com o estado atualizado do domínio.
                     */
                    updateTimelineSelections();

                    updateClipSelectionDisplay();

                }

            });

        window.TimelineWorkspace
            .setHandleInteractionHandler({

                handler: handleInteraction => {

                    selectionEditingController
                        .handleHandleInteraction(
                            handleInteraction
                        );

                }

            });

        window.TimelineWorkspace
            .setHandleMoveInteractionHandler({

                handler: handleMoveInteraction => {

                    selectionEditingController
                        .handleHandleMoveInteraction(
                            handleMoveInteraction
                        );

                    updateTimelineSelections();

                    updateClipSelectionDisplay();

                }

            });

        window.TimelineWorkspace
            .setHandleReleaseInteractionHandler({

                handler: handleReleaseInteraction => {

                    selectionEditingController
                        .handleHandleReleaseInteraction(
                            handleReleaseInteraction
                        );

                }

            });

        window.TimelineWorkspace
            .setSelectionMoveInteractionHandler({

                handler: selectionMoveInteraction => {

                    selectionEditingController
                        .handleSelectionMoveInteraction(
                            selectionMoveInteraction
                        );

                }

            });

        window.TimelineWorkspace
            .setSelectionMoveUpdateInteractionHandler({

                handler: selectionMoveUpdateInteraction => {

                    selectionEditingController
                        .handleSelectionMoveUpdateInteraction(
                            selectionMoveUpdateInteraction
                        );

                    updateTimelineSelections();

                    updateClipSelectionDisplay();

                }

            });

        window.TimelineWorkspace
            .setSelectionMoveReleaseInteractionHandler({

                handler:
                    selectionMoveReleaseInteraction => {

                    selectionEditingController
                        .handleSelectionMoveReleaseInteraction(
                            selectionMoveReleaseInteraction
                        );

                    }

            });

        /*
         * ============================================================
         * FASE 5.1
         * Funções privadas do Composition Root
         *
         * Estas funções pertencem exclusivamente ao
         * Media Workspace e são utilizadas pelas fases
         * subsequentes para sincronizar a interface com
         * o estado atual do domínio.
         * ============================================================
         */

        function updateTimelineSelections() {

            const materializedSelections =
                selectionWorkspace
                    .getSelectionCollection()
                    .getSelections();

            const currentSelection =
                selectionWorkspace
                    .getSelection();

            const selections = [
                ...materializedSelections
            ];

            if (
                currentSelection.startTime !== null &&
                currentSelection.endTime !== null
            ) {

                const alreadyMaterialized =
                    selectionWorkspace
                        .getSelectionCollection()
                        .containsSelectionSource(
                            currentSelection
                        );

                if (
                    !alreadyMaterialized
                ) {

                    selections.push(
                        currentSelection
                    );

                }

            }

            timelineController
                ?.updateSelections({

                    selections

                });
        }


        function handleSelectionValidation(
            validationResult,
            availableOperations,
            selection
        ) {

            const operations =
                availableOperations.operations;

            markInButton.disabled =
                !operations.includes(
                    "DEFINE_SELECTION_START"
                );

            markOutButton.disabled =
                !operations.includes(
                    "DEFINE_SELECTION_END"
                );

            clearSelectionButton.disabled =
                !operations.includes(
                    window.ClipOperation.CLEAR_SELECTION
                );

            saveSelectionButton.disabled =
                !(
                    validationResult.isValid &&
                    selection.endTime !== null
                );
        }

        function updateClipSelectionDisplay() {

            if (
                !clipSelectionDisplay
            ) {
                return;
            }

            /*
             * S-03
             * A atualização da representação da Selection no Media Workspace
             * permanece sob responsabilidade do Composition Root.
             *
             * Esta leitura direta do estado da Selection não é migrada para
             * SelectionWorkspace porque pertence à sincronização específica
             * da UI e à integração com Media Operations.
             */

            const selection =
                clipSelectionController
                    .getSelection();

            const validationResult =
                mediaOperationsApi
                    .validateSelection(
                        selection
                    );

            const availableOperations =
                mediaOperationsApi
                    .resolveAvailableOperations(
                        selection
                    );

            handleSelectionValidation(
                validationResult,
                availableOperations,
                selection
            );

            const startTime =
                formatVideoTime(
                    selection.startTime
                );

            const endTime =
                formatVideoTime(
                    selection.endTime
                );

            let duration =
                "--";

            if (
                selection.startTime !== null &&
                selection.endTime !== null
            ) {

                duration =
                    formatVideoTime(
                        Math.max(
                            0,
                            selection.endTime -
                            selection.startTime
                        )
                    );
            }

            const indicator =
                clipSelectionController
                    .hasActiveSelection()
                    ? "☑"
                    : "☐";

            let selectionLabel =
                "Nenhuma seleção";

            if (
                selection.startTime !== null &&
                selection.endTime === null
            ) {

                selectionLabel =
                    "Seleção em andamento";

            }
            else if (

                selection.startTime !== null &&

                selection.endTime !== null

            ) {

                selectionLabel =
                    "Seleção Atual";

            }

            clipSelectionDisplay.innerText =
                `${indicator} ${selectionLabel} | Início: ${startTime} | Fim: ${endTime} | Duração: ${duration}`;
        }

        function updateMaterializedSelectionsDisplay() {

            if (
                !materializedSelectionsList ||
                !selectionWorkspace
            ) {
                return;
            }

            const selections =
                selectionWorkspace
                    .getSelectionCollection()
                    .getSelections();

            if (
                clearAllMaterializedSelectionsButton
            ) {
                clearAllMaterializedSelectionsButton
                    .disabled =
                    selections.length === 0;
            }

            materializedSelectionsList
                .replaceChildren();

            if (selections.length === 0) {

                const emptyRow =
                    document.createElement("div");

                emptyRow.setAttribute("role", "row");
                emptyRow.style.padding = "8px 0";
                emptyRow.style.color = "#666";
                emptyRow.style.fontSize = "13px";

                const emptyCell =
                    document.createElement("span");

                emptyCell.setAttribute("role", "cell");
                emptyCell.style.gridColumn = "1 / -1";
                emptyCell.textContent =
                    "Nenhuma Selection materializada.";

                emptyRow.appendChild(emptyCell);
                materializedSelectionsList
                    .appendChild(emptyRow);

                return;

            }

            selections.forEach(selection => {

                const row =
                    document.createElement("div");

                row.setAttribute("role", "row");
                row.dataset.selectionId =
                    String(selection.id);
                row.style.display = "grid";
                row.style.gridTemplateColumns =
                    "1.4fr 1fr 1fr 1fr auto";
                row.style.gap = "8px";
                row.style.padding = "8px 0";
                row.style.borderBottom =
                    "1px solid #eee";
                row.style.fontSize = "13px";

                const duration =
                    selection.endTime -
                    selection.startTime;

                [
                    selection.id,
                    formatVideoTime(selection.startTime),
                    formatVideoTime(selection.endTime),
                    formatVideoTime(duration)
                ].forEach(value => {

                    const cell =
                        document.createElement("span");

                    cell.setAttribute("role", "cell");
                    cell.textContent = String(value);
                    row.appendChild(cell);

                });

                const actionCell =
                    document.createElement("span");

                actionCell.setAttribute("role", "cell");

                const exportButton =
                    document.createElement("button");

                exportButton.type = "button";
                exportButton.textContent = "Exportar";
                exportButton.dataset.selectionId =
                    String(selection.id);
                exportButton.disabled =
                    !mediaAsset;
                exportButton.addEventListener(
                    "click",
                    () => exportMaterializedSelection(
                        selection.id,
                        exportButton
                    )
                );

                actionCell.appendChild(exportButton);

                const removeButton =
                    document.createElement("button");

                removeButton.type = "button";
                removeButton.textContent = "Remover";
                removeButton.dataset.selectionId =
                    String(selection.id);
                removeButton.style.marginLeft = "6px";
                removeButton.addEventListener(
                    "click",
                    () => removeMaterializedSelection(
                        selection.id
                    )
                );

                actionCell.appendChild(removeButton);
                row.appendChild(actionCell);

                materializedSelectionsList
                    .appendChild(row);

            });

        }

        function removeMaterializedSelection(
            selectionId
        ) {

            const removed =
                selectionWorkspace
                    .removeMaterializedSelection(
                        selectionId
                    );

            if (removed) {
                updateTimelineSelections();
            }

            return removed;

        }

        function removeAllMaterializedSelections() {

            if (
                !window.confirm(
                    "Remover todas as Selections materializadas?"
                )
            ) {
                return false;
            }

            const removed =
                selectionWorkspace
                    .removeAllMaterializedSelections();

            if (removed) {
                updateTimelineSelections();
            }

            return removed;

        }

        async function exportMaterializedSelection(
            selectionId,
            button
        ) {

            const selection =
                selectionWorkspace
                    .getMaterializedSelection(
                        selectionId
                    );

            const jobId = getJobId();

            if (
                !selection ||
                !mediaAsset ||
                !jobId
            ) {
                if (materializedSelectionExportFeedback) {
                    materializedSelectionExportFeedback.innerText =
                        "Não foi possível localizar a mídia ou a seleção para exportação.";
                    materializedSelectionExportFeedback.style.color =
                        "#b00020";
                }
                return;
            }

            const originalButtonText =
                button.textContent;

            button.disabled = true;
            button.textContent = "Exportando…";

            if (materializedSelectionExportFeedback) {
                materializedSelectionExportFeedback.innerText =
                    `Exportando ${selectionId}…`;
                materializedSelectionExportFeedback.style.color =
                    "#444";
            }

            try {
                const response = await fetch(
                    `/jobs/${encodeURIComponent(jobId)}` +
                    `/assets/${encodeURIComponent(mediaAsset.assetId)}` +
                    "/selections/export",
                    {
                        method: "POST",
                        headers: {
                            "Content-Type": "application/json"
                        },
                        body: JSON.stringify({
                            selectionId: String(selectionId),
                            startTime: selection.startTime,
                            endTime: selection.endTime
                        })
                    }
                );

                if (!response.ok) {
                    let message =
                        `Falha na exportação (${response.status}).`;

                    try {
                        const payload =
                            await response.json();

                        message =
                            payload.error?.message ||
                            message;
                    } catch (_error) {
                        // Retain the status-based message for non-JSON errors.
                    }

                    throw new Error(message);
                }

                const blob = await response.blob();
                const objectUrl =
                    URL.createObjectURL(blob);

                const contentDisposition =
                    response.headers.get(
                        "Content-Disposition"
                    ) || "";

                const filenameMatch =
                    contentDisposition.match(
                        /filename\s*=\s*(?:"([^"]+)"|([^;]+))/i
                    );

                const downloadLink =
                    document.createElement("a");

                downloadLink.href = objectUrl;
                downloadLink.download =
                    (filenameMatch?.[1] || filenameMatch?.[2])
                        ?.trim() ||
                    `${selectionId}.${mediaAsset.assetType === "AUDIO" ? "mp3" : "mp4"}`;
                downloadLink.style.display = "none";
                document.body.appendChild(downloadLink);
                downloadLink.click();
                downloadLink.remove();

                window.setTimeout(
                    () => URL.revokeObjectURL(objectUrl),
                    1000
                );

                if (materializedSelectionExportFeedback) {
                    materializedSelectionExportFeedback.innerText =
                        `Exportação de ${selectionId} concluída.`;
                    materializedSelectionExportFeedback.style.color =
                        "#246b35";
                }

            } catch (error) {
                console.warn(
                    "[SELECTION EXPORT FAILED]",
                    error
                );

                if (materializedSelectionExportFeedback) {
                    materializedSelectionExportFeedback.innerText =
                        error.message ||
                        "Não foi possível exportar a seleção.";
                    materializedSelectionExportFeedback.style.color =
                        "#b00020";
                }

            } finally {
                button.disabled = !mediaAsset;
                button.textContent = originalButtonText;
            }

        }


        /*
         * ============================================================
         * FASE 6
         * Eventos do HTML5 Video
         *
         * Responsável pela sincronização entre o
         * HTML5 Video e os componentes do Media Workspace.
         * ============================================================
         */

        if (
            mediaElement &&
            durationDisplay
        ) {

            mediaElement.addEventListener(
                "loadedmetadata",
                () => {

                    const durationSeconds =
                        Math.floor(
                            mediaElement.duration
                        );

                    const hours =
                        Math.floor(
                            durationSeconds / 3600
                        );

                    const minutes =
                        Math.floor(
                            (durationSeconds % 3600) / 60
                        );

                    const seconds =
                        durationSeconds % 60;

                    const formattedDuration =
                        [
                            hours,
                            minutes,
                            seconds
                        ]
                            .map(
                                value =>
                                    String(value)
                                        .padStart(
                                            2,
                                            "0"
                                        )
                            )
                            .join(":");

                    durationDisplay.innerText =
                        `Duração: ${formattedDuration}`;
                }
            );
        }

        if (
            mediaElement &&
            currentTimeDisplay
        ) {

            mediaElement.addEventListener(
                "timeupdate",

                () => {

                    const currentSeconds =
                        Math.floor(
                            mediaElement.currentTime
                        );

                    const hours =
                        Math.floor(
                            currentSeconds / 3600
                        );

                    const minutes =
                        Math.floor(
                            (currentSeconds % 3600) / 60
                        );

                    const seconds =
                        currentSeconds % 60;

                    const formattedTime =
                        [
                            hours,
                            minutes,
                            seconds
                        ]
                            .map(
                                value =>
                                    String(value)
                                        .padStart(
                                            2,
                                            "0"
                                        )
                            )
                            .join(":");

                    currentTimeDisplay.innerText =
                        `Tempo Atual: ${formattedTime}`;

                    window.TimelineWorkspace
                        .updateCurrentTime({

                            currentTime:
                            mediaElement.currentTime

                        });

                }
            );

        }

        /*
         * ============================================================
         * FASE 7
         * Eventos da Interface
         *
         * Responsável exclusivamente pela interação
         * do usuário com os componentes visuais.
         * ============================================================
         */

        if (
            mediaElement &&
            seekInput &&
            seekButton
        ) {

            seekButton.addEventListener(
                "click",

                () => {

                    const targetTime =
                        parseTemporalInput(
                            seekInput.value
                        );

                    if (
                        Number.isNaN(
                            targetTime
                        )
                    ) {

                        if (feedbackElement) {

                            feedbackElement.innerText =
                                "Informe um tempo válido.";

                        }

                        return;
                    }

                    if (
                        targetTime < 0
                    ) {

                        if (feedbackElement) {

                            feedbackElement.innerText =
                                "O tempo não pode ser negativo.";

                        }

                        return;
                    }

                    if (
                        targetTime >
                        mediaElement.duration
                    ) {

                        if (feedbackElement) {

                            feedbackElement.innerText =
                                `Tempo deve estar entre 0 e ${Math.floor(mediaElement.duration)} segundos.`;

                        }

                        return;
                    }

                    if (feedbackElement) {

                        feedbackElement.innerText = "";

                    }

                    mediaElement.currentTime =
                        targetTime;

                }
            );

        }

        if (
            mediaElement &&
            markInButton
        ) {

            markInButton.addEventListener(
                "click",

                () => {

                    clipSelectionController
                        .setClipStartTime(
                            mediaElement.currentTime
                        );

                    updateTimelineSelections();

                    updateClipSelectionDisplay();

                }
            );

        }

        if (
            mediaElement &&
            markOutButton
        ) {

            markOutButton.addEventListener(
                "click",

                () => {

                    clipSelectionController
                        .setClipEndTime(
                            mediaElement.currentTime
                        );

                    updateTimelineSelections();

                    updateClipSelectionDisplay();

                }
            );

        }

        if (
            clearSelectionButton
        ) {

            clearSelectionButton
                .addEventListener(

                    "click",

                    () => {

                        clipOperationsApi
                            .clearSelection();

                        updateTimelineSelections();

                        updateClipSelectionDisplay();

                    }

                );

        }

        if (
            saveSelectionButton
        ) {

            saveSelectionButton
                .addEventListener(

                    "click",

                    () => {

                        const materialized =
                            selectionWorkspace
                                .materializeSelection();

                        if (
                            materialized
                        ) {

                            updateTimelineSelections();

                            updateClipSelectionDisplay();

                        }

                    }

                );

        }

        if (
            clearAllMaterializedSelectionsButton
        ) {

            clearAllMaterializedSelectionsButton
                .addEventListener(
                    "click",
                    removeAllMaterializedSelections
                );

        }

        /*
         * ============================================================
         * FASE 8
         * Estado inicial
         *
         * Responsável por sincronizar a interface
         * com o estado inicial do Workspace.
         * ============================================================
         */

        updateClipSelectionDisplay();

    }
    loadJob();
}

window.MediaWorkspace = {
    mount: mountMediaWorkspace
};
