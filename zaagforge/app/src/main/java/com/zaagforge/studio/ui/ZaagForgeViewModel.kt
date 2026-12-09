package com.zaagforge.studio.ui

import android.app.Application
import android.content.IntentSender
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.zaagforge.studio.audio.AudioDecoder
import com.zaagforge.studio.audio.AudioExporter
import com.zaagforge.studio.audio.MediaDeleteResult
import com.zaagforge.studio.audio.RemixPlayer
import com.zaagforge.studio.dsp.NativeDspBridge
import com.zaagforge.studio.model.AudioTrackItem
import com.zaagforge.studio.model.CachedDeezerPreview
import com.zaagforge.studio.model.CustomPresetStore
import com.zaagforge.studio.model.DeezerSearchTrack
import com.zaagforge.studio.model.ExportFormat
import com.zaagforge.studio.model.ExportedRemix
import com.zaagforge.studio.model.KickType
import com.zaagforge.studio.model.MeterReading
import com.zaagforge.studio.model.RemixGenreTheme
import com.zaagforge.studio.model.RemixParams
import com.zaagforge.studio.model.RemixPreset
import com.zaagforge.studio.model.RemixRenderResult
import com.zaagforge.studio.model.ResolvedStreamingTrack
import com.zaagforge.studio.model.SectionMarker
import com.zaagforge.studio.model.StudioPresets
import com.zaagforge.studio.model.TrackAnalysis
import com.zaagforge.studio.model.TrackSourceType
import com.zaagforge.studio.music.LibraryAndStreamingRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt

enum class StudioTab(val label: String) {
    STUDIO("STUDIO"),
    LIBRARY("BIBLIOTHÈQUE"),
    EXPORTS("EXPORTS")
}

data class PendingDeleteConsent(
    val intentSender: IntentSender,
    val uris: List<String>,
    val displayLabel: String
)

data class ZaagForgeUiState(
    val activeTab: StudioTab = StudioTab.STUDIO,
    val loadedTrack: AudioTrackItem? = null,
    val analysis: TrackAnalysis? = null,
    val selectedGenreFilter: RemixGenreTheme? = null, // null = TOUS
    val selectedPreset: RemixPreset = StudioPresets.byId("darktek_bounce"),
    val customPresets: List<RemixPreset> = emptyList(),
    val params: RemixParams = StudioPresets.byId("darktek_bounce").params,
    val remixResult: RemixRenderResult? = null,
    val waveformPeaks: FloatArray = FloatArray(0),
    val sectionMarkers: List<SectionMarker> = emptyList(),
    val hasPendingChanges: Boolean = false,
    val isBusy: Boolean = false,
    val busyMessage: String = "",
    val busyProgress: Float = 0f,
    val canCancelBusy: Boolean = false,
    val statusBanner: String? = null,
    val errorBanner: String? = null,
    val auditioningKick: KickType? = null,
    val showCutControls: Boolean = false,
    val showMixControls: Boolean = true,
    val showProTweaks: Boolean = false,
    // Library & Streaming
    val localTracks: List<AudioTrackItem> = emptyList(),
    val cachedPreviews: List<CachedDeezerPreview> = emptyList(),
    val deezerQuery: String = "",
    val deezerResults: List<DeezerSearchTrack> = emptyList(),
    val isSearchingDeezer: Boolean = false,
    val resolvedLink: ResolvedStreamingTrack? = null,
    // Exports & Deletion Consent
    val exportedRemixes: List<ExportedRemix> = emptyList(),
    val lastExportNotice: String? = null,
    val pendingDeleteConsent: PendingDeleteConsent? = null
)

class ZaagForgeViewModel(application: Application) : AndroidViewModel(application) {
    private val appContext = application.applicationContext
    private val player = RemixPlayer()

    val isPlaying: StateFlow<Boolean> = player.isPlaying
    val playbackProgress: StateFlow<Float> = player.progress
    val isRemixActive: StateFlow<Boolean> = player.isRemixActive
    val meterReading: StateFlow<MeterReading> = player.meter

    private var hasOriginalLoaded: Boolean = false
    private var currentRemixFrames: Int = 0

    // Single-flight job serialization prevents concurrent renders/exports from piling up on gSession.mutex!
    private var activeWorkJob: Job? = null
    private var workGeneration: Long = 0L

    private val _uiState = MutableStateFlow(ZaagForgeUiState())
    val uiState: StateFlow<ZaagForgeUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch {
            player.isAuditioning.collect { active ->
                if (!active && _uiState.value.auditioningKick != null) {
                    _uiState.update { it.copy(auditioningKick = null) }
                }
            }
        }
        loadCustomPresets()
        refreshAllLibraries()
        loadTrack(LibraryAndStreamingRepository.builtInDemos.first(), autoRemixImmediately = true)
    }

    private fun loadCustomPresets() {
        viewModelScope.launch(Dispatchers.IO) {
            val saved = CustomPresetStore.loadAll(appContext)
            _uiState.update { it.copy(customPresets = saved) }
        }
    }

    fun selectTab(tab: StudioTab) {
        if (_uiState.value.isBusy) return
        _uiState.update { it.copy(activeTab = tab) }
        when (tab) {
            StudioTab.EXPORTS -> refreshExports()
            StudioTab.LIBRARY -> {
                refreshLocalLibrary()
                refreshCachedPreviews()
            }
            StudioTab.STUDIO -> Unit
        }
    }

    fun selectGenreFilter(theme: RemixGenreTheme?) {
        _uiState.update { it.copy(selectedGenreFilter = theme) }
    }

    fun cancelActiveWork() {
        workGeneration++
        runCatching { NativeDspBridge.nativeSessionRequestCancel() }
        activeWorkJob?.cancel()
        activeWorkJob = null
        _uiState.update {
            it.copy(
                isBusy = false,
                busyMessage = "",
                busyProgress = 0f,
                canCancelBusy = false,
                statusBanner = "Opération annulée."
            )
        }
    }

    fun saveCustomPreset(name: String) {
        val currentParams = _uiState.value.params.sanitized()
        viewModelScope.launch(Dispatchers.IO) {
            val updated = CustomPresetStore.savePreset(appContext, name, currentParams)
            val created = updated.firstOrNull()
            _uiState.update {
                it.copy(
                    customPresets = updated,
                    selectedPreset = created ?: it.selectedPreset,
                    statusBanner = "Preset perso « ${created?.name ?: name} » sauvegardé !"
                )
            }
        }
    }

    fun deleteCustomPreset(presetId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val updated = CustomPresetStore.deletePreset(appContext, presetId)
            _uiState.update { state ->
                val nextSelected = if (state.selectedPreset.id == presetId) {
                    StudioPresets.all.first()
                } else {
                    state.selectedPreset
                }
                state.copy(
                    customPresets = updated,
                    selectedPreset = nextSelected,
                    statusBanner = "Preset perso supprimé."
                )
            }
        }
    }

    fun refreshAllLibraries() {
        refreshLocalLibrary()
        refreshCachedPreviews()
        refreshExports()
    }

    fun refreshLocalLibrary() {
        viewModelScope.launch(Dispatchers.IO) {
            val locals = LibraryAndStreamingRepository.scanLocalAudioTracks(appContext)
            _uiState.update { it.copy(localTracks = locals) }
        }
    }

    fun refreshCachedPreviews() {
        viewModelScope.launch(Dispatchers.IO) {
            val cached = LibraryAndStreamingRepository.listCachedDeezerPreviews(appContext)
            _uiState.update { it.copy(cachedPreviews = cached) }
        }
    }

    fun refreshExports() {
        viewModelScope.launch(Dispatchers.IO) {
            val exports = AudioExporter.listExportedRemixes(appContext)
            _uiState.update { it.copy(exportedRemixes = exports) }
        }
    }

    fun clearBanners() {
        _uiState.update { it.copy(errorBanner = null, statusBanner = null, lastExportNotice = null) }
    }

    fun reportError(message: String) {
        _uiState.update { it.copy(errorBanner = message) }
    }

    fun dismissResolvedLink() {
        _uiState.update { it.copy(resolvedLink = null) }
    }

    fun toggleCutControls() {
        _uiState.update { it.copy(showCutControls = !it.showCutControls) }
    }

    fun toggleMixControls() {
        _uiState.update { it.copy(showMixControls = !it.showMixControls) }
    }

    fun toggleProTweaks() {
        _uiState.update { it.copy(showProTweaks = !it.showProTweaks) }
    }

    fun selectPreset(preset: RemixPreset, renderNow: Boolean = false) {
        if (_uiState.value.isBusy) return
        _uiState.update { state ->
            state.copy(
                selectedPreset = preset,
                params = state.params.withPresetStyle(preset.params),
                errorBanner = null,
                hasPendingChanges = true
            )
        }
        if (renderNow && hasOriginalLoaded && _uiState.value.analysis != null) {
            renderCurrentRemix()
        }
    }

    fun updateParams(transform: (RemixParams) -> RemixParams) {
        val next = transform(_uiState.value.params).sanitized()
        _uiState.update { state ->
            state.copy(params = next, hasPendingChanges = true)
        }
        refreshLiveSectionPreview(next)
    }

    fun placeDrop1AtPlayhead() {
        val dur = _uiState.value.analysis?.durationSec ?: return
        val frac = player.progress.value.coerceIn(0.04f, 0.88f)
        updateParams {
            it.copy(customDrop1Frac = frac, drop1BarNudge = 0)
        }
        _uiState.update {
            it.copy(statusBanner = "DROP 1 calé sur ${formatTimeSec(frac * dur)} · clique RE-CALCULER pour appliquer")
        }
    }

    fun placeDrop2AtPlayhead() {
        val dur = _uiState.value.analysis?.durationSec ?: return
        val frac = player.progress.value.coerceIn(0.12f, 0.95f)
        updateParams {
            it.copy(customDrop2Frac = frac, drop2BarNudge = 0)
        }
        _uiState.update {
            it.copy(statusBanner = "DROP 2 calé sur ${formatTimeSec(frac * dur)} · clique RE-CALCULER pour appliquer")
        }
    }

    fun resetTimingToAuto() {
        updateParams {
            it.copy(
                sourceBpmOverride = 0f,
                gridPhaseNudgeMs = 0f,
                gridBeatShift = 0,
                drop1BarNudge = 0,
                drop2BarNudge = 0,
                customDrop1Frac = -1f,
                customDrop2Frac = -1f
            )
        }
        _uiState.update { it.copy(statusBanner = "Calage réinitialisé sur la détection auto du refrain.") }
    }

    fun scaleDetectedSourceBpm(factor: Float) {
        val baseBpm = _uiState.value.params.sourceBpmOverride.takeIf { it > 55f }
            ?: _uiState.value.analysis?.bpm ?: 128f
        val nextBpm = (baseBpm * factor).coerceIn(60f, 240f)
        updateParams { it.copy(sourceBpmOverride = nextBpm) }
        _uiState.update {
            it.copy(statusBanner = "BPM source corrigé à ${nextBpm.roundToInt()} BPM · clique RE-CALCULER")
        }
    }

    private fun refreshLiveSectionPreview(params: RemixParams) {
        if (!hasOriginalLoaded || _uiState.value.isBusy) return
        viewModelScope.launch(Dispatchers.Default) {
            val previewSecs = runCatching { NativeDspBridge.previewSections(params) }.getOrNull()
            if (!previewSecs.isNullOrEmpty()) {
                _uiState.update { it.copy(sectionMarkers = previewSecs) }
            }
        }
    }

    fun importSafAudio(uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            var title = "Piste importée"
            runCatching {
                appContext.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst()) {
                        val name = c.getString(0)
                        if (!name.isNullOrBlank()) title = name.substringBeforeLast('.')
                    }
                }
            }
            val item = AudioTrackItem(
                id = "saf_${System.currentTimeMillis()}",
                title = title,
                artist = "Import MP3 / WAV / FLAC",
                durationMs = 0L,
                sourceType = TrackSourceType.SAF_IMPORT,
                uriString = uri.toString()
            )
            loadTrack(item, autoRemixImmediately = true)
        }
    }

    fun loadCachedPreviewTrack(preview: CachedDeezerPreview) {
        val file = File(preview.filePath)
        if (!file.exists() || file.length() <= 1024L) {
            refreshCachedPreviews()
            _uiState.update { it.copy(errorBanner = "Cet aperçu n'est plus disponible dans le cache.") }
            return
        }
        val item = AudioTrackItem(
            id = preview.id,
            title = "${preview.title} (Aperçu 30s)",
            artist = preview.artist,
            durationMs = 30_000L,
            sourceType = TrackSourceType.DEEZER_PREVIEW,
            localFilePath = preview.filePath,
            sizeBytes = preview.sizeBytes
        )
        loadTrack(item, autoRemixImmediately = true)
    }

    fun loadTrack(
        item: AudioTrackItem,
        autoRemixImmediately: Boolean = true,
        autoPlayAfterLoad: Boolean = false
    ) {
        // Cancel any in-flight decode/render immediately so work never piles up!
        val prevJob = activeWorkJob
        val gen = ++workGeneration
        runCatching { NativeDspBridge.nativeSessionRequestCancel() }
        prevJob?.cancel()

        activeWorkJob = viewModelScope.launch {
            prevJob?.join()
            if (gen != workGeneration) return@launch

            player.pause()
            _uiState.update {
                it.copy(
                    activeTab = StudioTab.STUDIO,
                    auditioningKick = null,
                    isBusy = true,
                    busyMessage = "Décodage rapide & détection refrain / BPM…",
                    busyProgress = 0.02f,
                    canCancelBusy = true,
                    errorBanner = null,
                    statusBanner = null
                )
            }
            val decodeStartNs = System.nanoTime()
            try {
                val analysis = withContext(Dispatchers.IO) {
                    val onProg: (Int) -> Unit = { pct ->
                        if (gen == workGeneration) {
                            val stage = if (pct < 78) "Décodage audio haute vitesse ($pct %)…" else "Analyse BPM, Clé & Refrains ($pct %)…"
                            _uiState.update { s ->
                                s.copy(busyProgress = (pct / 100f).coerceIn(0.02f, 0.99f), busyMessage = stage)
                            }
                        }
                    }
                    val cancelCheck: () -> Boolean = { gen != workGeneration || !isActive }

                    when (item.sourceType) {
                        TrackSourceType.BUILTIN_DEMO ->
                            NativeDspBridge.loadDemoAndAnalyze(item.demoStyleIndex.coerceAtLeast(0), 30f)
                        TrackSourceType.DEEZER_PREVIEW -> {
                            val filePath = item.localFilePath
                                ?: throw IllegalStateException("Chemin aperçu Deezer manquant.")
                            AudioDecoder.decodeFileToNativeSession(File(filePath), onProg, cancelCheck)
                        }
                        TrackSourceType.LOCAL_MEDIASTORE, TrackSourceType.SAF_IMPORT -> {
                            val uriStr = item.uriString
                                ?: throw IllegalStateException("URI audio manquant.")
                            AudioDecoder.decodeUriToNativeSession(appContext, Uri.parse(uriStr), onProg, cancelCheck)
                        }
                    }
                }

                if (gen != workGeneration) return@launch

                hasOriginalLoaded = analysis.totalFrames > 0
                currentRemixFrames = 0
                player.setSessionFrameCounts(originalFrames = analysis.totalFrames, remixFrames = 0)

                val cleanParams = _uiState.value.params.copy(
                    sourceBpmOverride = 0f,
                    gridPhaseNudgeMs = 0f,
                    gridBeatShift = 0,
                    drop1BarNudge = 0,
                    drop2BarNudge = 0,
                    customDrop1Frac = -1f,
                    customDrop2Frac = -1f
                )

                val decodeSec = (System.nanoTime() - decodeStartNs) / 1_000_000_000.0
                val readyBanner = if (autoPlayAfterLoad && !autoRemixImmediately) {
                    "Lecture directe : ${item.title} · ${analysis.bpm.roundToInt()} BPM · Clé ${analysis.keyName}"
                } else {
                    "Analysé en ${String.format(Locale.US, "%.2fs", decodeSec)} · ${analysis.bpm.roundToInt()} BPM · Clé ${analysis.keyName} · Refrain 1 @ ${formatTimeSec(analysis.chorus1Sec)}"
                }

                _uiState.update {
                    it.copy(
                        loadedTrack = item.copy(durationMs = (analysis.durationSec * 1000f).toLong()),
                        analysis = analysis,
                        params = cleanParams,
                        remixResult = null,
                        waveformPeaks = analysis.waveformPeaks,
                        sectionMarkers = analysis.sections,
                        hasPendingChanges = false,
                        isBusy = autoRemixImmediately,
                        busyProgress = if (autoRemixImmediately) 0.05f else 0f,
                        busyMessage = if (autoRemixImmediately) "Lancement du moteur Multi-Cœurs C++20…" else "",
                        canCancelBusy = autoRemixImmediately,
                        statusBanner = readyBanner
                    )
                }

                if (autoRemixImmediately) {
                    runRemixInline(gen, analysis, cleanParams, _uiState.value.selectedPreset.name)
                } else if (autoPlayAfterLoad && hasOriginalLoaded) {
                    player.play()
                }
            } catch (_: CancellationException) {
                if (gen == workGeneration) {
                    _uiState.update {
                        it.copy(isBusy = false, busyMessage = "", busyProgress = 0f, canCancelBusy = false)
                    }
                }
            } catch (t: Throwable) {
                if (gen == workGeneration) {
                    _uiState.update {
                        it.copy(
                            isBusy = false,
                            busyMessage = "",
                            busyProgress = 0f,
                            canCancelBusy = false,
                            errorBanner = "Erreur chargement audio : ${t.message ?: "format non supporté"}"
                        )
                    }
                }
            }
        }
    }

    fun renderCurrentRemix() {
        val analysis = _uiState.value.analysis ?: return
        if (!hasOriginalLoaded) return
        val params = _uiState.value.params
        val presetName = _uiState.value.selectedPreset.name

        val prevJob = activeWorkJob
        val gen = ++workGeneration
        runCatching { NativeDspBridge.nativeSessionRequestCancel() }
        prevJob?.cancel()

        activeWorkJob = viewModelScope.launch {
            prevJob?.join()
            if (gen != workGeneration) return@launch
            runRemixInline(gen, analysis, params, presetName)
        }
    }

    private suspend fun runRemixInline(
        gen: Long,
        analysis: TrackAnalysis,
        params: RemixParams,
        presetName: String
    ) {
        player.pause()
        _uiState.update {
            it.copy(
                auditioningKick = null,
                isBusy = true,
                busyMessage = "Mixage Multi-Cœurs ($presetName · ${params.targetBpm.roundToInt()} BPM)…",
                busyProgress = 0.04f,
                canCancelBusy = true,
                errorBanner = null
            )
        }

        val progressPoller = viewModelScope.launch {
            while (isActive && gen == workGeneration) {
                delay(60L)
                val pct = runCatching { NativeDspBridge.nativeSessionGetProgress() }.getOrDefault(0)
                if (pct > 0 && gen == workGeneration) {
                    val stage = when {
                        pct < 38 -> "Recalage tempo multi-cœurs ($pct %)…"
                        pct < 96 -> "Mixage voix, kicks & mastering ($pct %)…"
                        else -> "Finalisation forme d'onde ($pct %)…"
                    }
                    _uiState.update { s ->
                        if (s.isBusy) s.copy(busyProgress = (pct / 100f).coerceIn(0.04f, 0.99f), busyMessage = stage) else s
                    }
                }
            }
        }

        try {
            val rendered = withContext(Dispatchers.Default) {
                NativeDspBridge.renderSessionRemix(params, analysis)
            }
            if (gen != workGeneration || rendered == null) return

            currentRemixFrames = rendered.totalFrames
            player.setRemixFrameCount(rendered.totalFrames, autoSwitchToRemix = true)

            val secStr = String.format(Locale.US, "%.2fs", rendered.renderTimeMs / 1000f)
            val spdStr = String.format(Locale.US, "×%.2f", rendered.tempoStretchRatio)
            val rmsStr = String.format(Locale.US, "%.1f", rendered.rmsDb)

            _uiState.update {
                it.copy(
                    remixResult = rendered,
                    waveformPeaks = rendered.waveformPeaks,
                    sectionMarkers = rendered.sections,
                    hasPendingChanges = false,
                    isBusy = false,
                    busyMessage = "",
                    busyProgress = 1f,
                    canCancelBusy = false,
                    statusBanner = "Rendu en $secStr · ${rendered.effectiveTargetBpm.roundToInt()} BPM (Vitesse $spdStr) · Clé ${rendered.keyName} · RMS $rmsStr dB"
                )
            }
        } catch (_: CancellationException) {
            // Cancelled cleanly
        } catch (t: Throwable) {
            if (gen == workGeneration) {
                _uiState.update {
                    it.copy(
                        isBusy = false,
                        busyMessage = "",
                        busyProgress = 0f,
                        canCancelBusy = false,
                        errorBanner = "Erreur rendu C++ : ${t.message}"
                    )
                }
            }
        } finally {
            progressPoller.cancel()
            if (gen == workGeneration && _uiState.value.isBusy) {
                _uiState.update {
                    it.copy(isBusy = false, busyMessage = "", busyProgress = 0f, canCancelBusy = false)
                }
            }
        }
    }

    fun auditionKick(kick: KickType) {
        if (_uiState.value.isBusy) return
        if (_uiState.value.auditioningKick == kick && player.isAuditioning.value) {
            player.stopAudition()
            _uiState.update { it.copy(auditioningKick = null) }
            return
        }
        player.pause()
        val analysis = _uiState.value.analysis
        val params = _uiState.value.params
        val rootHz = analysis?.rootHz ?: 48.99f
        _uiState.update { it.copy(auditioningKick = kick) }
        viewModelScope.launch(Dispatchers.Default) {
            val result = runCatching {
                NativeDspBridge.synthesizeKickPreview(
                    kickType = kick,
                    rootHz = rootHz,
                    bpm = params.targetBpm,
                    drive = params.drive,
                    aggression = params.zaagAggression,
                    bassSaturation = params.bassSaturation
                )
            }.getOrNull()
            if (result != null && result.isNotEmpty()) {
                player.playAuditionLoop(result)
            } else {
                _uiState.update { it.copy(auditioningKick = null) }
            }
        }
    }

    fun togglePlayPause() {
        _uiState.update { it.copy(auditioningKick = null) }
        player.togglePlayPause()
    }

    fun toggleAbSource() {
        player.toggleAbSource()
        val playingRemixNow = player.isRemixActive.value
        val state = _uiState.value
        val peaks = if (playingRemixNow) {
            state.remixResult?.waveformPeaks ?: state.analysis?.waveformPeaks ?: FloatArray(0)
        } else {
            state.analysis?.waveformPeaks ?: FloatArray(0)
        }
        _uiState.update { it.copy(waveformPeaks = peaks) }
    }

    fun seekToFraction(frac: Float) = player.seekToFraction(frac)

    fun jumpToSection(marker: SectionMarker) {
        if (!hasOriginalLoaded) return
        _uiState.update { it.copy(auditioningKick = null) }
        player.seekToFraction(marker.startFrac)
        if (!player.isPlaying.value) {
            player.play()
        }
    }

    fun exportCurrentRemix(format: ExportFormat) {
        if (_uiState.value.isBusy) return
        val track = _uiState.value.loadedTrack ?: return
        val remix = _uiState.value.remixResult
        if (remix == null || currentRemixFrames <= 0) {
            _uiState.update { it.copy(errorBanner = "Lance d'abord AUTO REMIX avant d'exporter.") }
            return
        }
        val preset = _uiState.value.selectedPreset
        val bpmInt = remix.effectiveTargetBpm.roundToInt()
        val baseName = "${track.title}_${preset.shortCode}_${bpmInt}BPM"

        val prevJob = activeWorkJob
        val gen = ++workGeneration
        prevJob?.cancel()

        activeWorkJob = viewModelScope.launch {
            prevJob?.join()
            if (gen != workGeneration) return@launch

            _uiState.update {
                it.copy(
                    isBusy = true,
                    busyMessage = "Export streaming ${format.badge} vers Music/ZaagForge/…",
                    busyProgress = 0.04f,
                    canCancelBusy = false,
                    errorBanner = null,
                    lastExportNotice = null
                )
            }
            try {
                val exported = withContext(Dispatchers.IO) {
                    AudioExporter.exportSessionRemix(
                        context = appContext,
                        totalRemixFrames = currentRemixFrames,
                        sampleRate = AudioDecoder.TARGET_SAMPLE_RATE,
                        baseName = baseName,
                        format = format,
                        onProgressPct = { pct ->
                            if (gen == workGeneration) {
                                _uiState.update { s ->
                                    if (s.isBusy) {
                                        s.copy(
                                            busyProgress = (pct / 100f).coerceIn(0.04f, 0.99f),
                                            busyMessage = "Export ${format.badge} ($pct %)…"
                                        )
                                    } else s
                                }
                            }
                        }
                    )
                }
                refreshExports()
                _uiState.update {
                    it.copy(
                        isBusy = false,
                        busyMessage = "",
                        busyProgress = 0f,
                        lastExportNotice = "Exporté : ${exported.displayName} (Music/ZaagForge/ · prêt dans StrikeCam !)"
                    )
                }
            } catch (t: Throwable) {
                if (gen == workGeneration) {
                    _uiState.update {
                        it.copy(
                            isBusy = false,
                            busyMessage = "",
                            busyProgress = 0f,
                            errorBanner = "Échec export : ${t.message}"
                        )
                    }
                }
            }
        }
    }

    fun playExportedFile(exported: ExportedRemix) {
        val item = AudioTrackItem(
            id = "exp_${exported.id}",
            title = exported.displayName.substringBeforeLast('.'),
            artist = "Export ZAAGFORGE",
            durationMs = 0L,
            sourceType = TrackSourceType.LOCAL_MEDIASTORE,
            uriString = exported.uriString,
            sizeBytes = exported.sizeBytes
        )
        loadTrack(item, autoRemixImmediately = false, autoPlayAfterLoad = true)
    }

    // ==================== COMPLETE TRACK / EXPORT / CACHE DELETION ====================

    fun deleteExportedRemix(exported: ExportedRemix) {
        if (_uiState.value.isBusy) return
        viewModelScope.launch {
            val uri = Uri.parse(exported.uriString)
            val result = withContext(Dispatchers.IO) {
                AudioExporter.deleteMediaUri(appContext, uri)
            }
            handleMediaDeleteResult(
                result = result,
                targetUris = listOf(exported.uriString),
                displayLabel = exported.displayName
            )
        }
    }

    fun deleteAllExportedRemixes() {
        if (_uiState.value.isBusy) return
        val exports = _uiState.value.exportedRemixes
        if (exports.isEmpty()) return
        viewModelScope.launch {
            val uris = exports.map { Uri.parse(it.uriString) }
            val result = withContext(Dispatchers.IO) {
                AudioExporter.deleteMultipleMediaUris(appContext, uris)
            }
            handleMediaDeleteResult(
                result = result,
                targetUris = exports.map { it.uriString },
                displayLabel = "${exports.size} remix exportés"
            )
        }
    }

    fun deleteLocalTrack(track: AudioTrackItem) {
        if (_uiState.value.isBusy) return
        val uriStr = track.uriString ?: run {
            _uiState.update { it.copy(errorBanner = "Impossible de supprimer cette piste (URI introuvable).") }
            return
        }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                AudioExporter.deleteMediaUri(appContext, Uri.parse(uriStr))
            }
            handleMediaDeleteResult(
                result = result,
                targetUris = listOf(uriStr),
                displayLabel = track.title
            )
        }
    }

    fun deleteCachedPreview(preview: CachedDeezerPreview) {
        if (_uiState.value.isBusy) return
        viewModelScope.launch {
            val deleted = withContext(Dispatchers.IO) {
                LibraryAndStreamingRepository.deleteCachedDeezerPreview(preview.filePath)
            }
            if (deleted) {
                clearLoadedTrackIfMatching(deletedUris = emptySet(), deletedPaths = setOf(preview.filePath))
                refreshCachedPreviews()
                _uiState.update {
                    it.copy(
                        errorBanner = null,
                        lastExportNotice = "Aperçu supprimé : ${preview.title}"
                    )
                }
            } else {
                _uiState.update { it.copy(errorBanner = "Impossible de supprimer cet aperçu du cache.") }
            }
        }
    }

    fun clearAllCachedPreviews() {
        if (_uiState.value.isBusy) return
        viewModelScope.launch {
            val paths = _uiState.value.cachedPreviews.map { it.filePath }.toSet()
            val count = withContext(Dispatchers.IO) {
                LibraryAndStreamingRepository.clearAllCachedDeezerPreviews(appContext)
            }
            clearLoadedTrackIfMatching(deletedUris = emptySet(), deletedPaths = paths)
            refreshCachedPreviews()
            _uiState.update {
                it.copy(
                    errorBanner = null,
                    lastExportNotice = if (count > 0) "$count aperçu(s) Deezer supprimé(s) du cache." else "Cache aperçus déjà vide."
                )
            }
        }
    }

    private fun handleMediaDeleteResult(
        result: MediaDeleteResult,
        targetUris: List<String>,
        displayLabel: String
    ) {
        when (result) {
            is MediaDeleteResult.Deleted -> {
                clearLoadedTrackIfMatching(deletedUris = targetUris.toSet(), deletedPaths = emptySet())
                refreshExports()
                refreshLocalLibrary()
                _uiState.update {
                    it.copy(
                        pendingDeleteConsent = null,
                        errorBanner = null,
                        lastExportNotice = "Supprimé : $displayLabel"
                    )
                }
            }
            is MediaDeleteResult.RequiresUserConsent -> {
                _uiState.update {
                    it.copy(
                        pendingDeleteConsent = PendingDeleteConsent(
                            intentSender = result.intentSender,
                            uris = targetUris,
                            displayLabel = displayLabel
                        )
                    )
                }
            }
            is MediaDeleteResult.Failed -> {
                _uiState.update {
                    it.copy(
                        pendingDeleteConsent = null,
                        errorBanner = result.message
                    )
                }
            }
        }
    }

    fun onDeleteConsentResult(approved: Boolean) {
        val pending = _uiState.value.pendingDeleteConsent ?: return
        _uiState.update { it.copy(pendingDeleteConsent = null) }
        if (!approved) {
            _uiState.update { it.copy(statusBanner = "Suppression annulée par l'utilisateur.") }
            return
        }
        viewModelScope.launch {
            // On Android 11+, MediaStore.createDeleteRequest already removed the files when approved;
            // on Android 10 (RecoverableSecurityException), retry ContentResolver.delete now that permission was granted!
            withContext(Dispatchers.IO) {
                pending.uris.forEach { uriStr ->
                    runCatching { appContext.contentResolver.delete(Uri.parse(uriStr), null, null) }
                }
            }
            clearLoadedTrackIfMatching(deletedUris = pending.uris.toSet(), deletedPaths = emptySet())
            refreshExports()
            refreshLocalLibrary()
            _uiState.update {
                it.copy(
                    errorBanner = null,
                    lastExportNotice = "Supprimé : ${pending.displayLabel}"
                )
            }
        }
    }

    fun dismissDeleteConsent() {
        _uiState.update { it.copy(pendingDeleteConsent = null) }
    }

    private fun clearLoadedTrackIfMatching(deletedUris: Set<String>, deletedPaths: Set<String>) {
        val loaded = _uiState.value.loadedTrack ?: return
        val uriHit = loaded.uriString != null && loaded.uriString in deletedUris
        val pathHit = loaded.localFilePath != null && loaded.localFilePath in deletedPaths
        if (!uriHit && !pathHit) return

        player.pause()
        hasOriginalLoaded = false
        currentRemixFrames = 0
        player.setSessionFrameCounts(0, 0)
        viewModelScope.launch(Dispatchers.Default) {
            runCatching { NativeDspBridge.nativeSessionClear() }
        }
        _uiState.update {
            it.copy(
                loadedTrack = null,
                analysis = null,
                remixResult = null,
                waveformPeaks = FloatArray(0),
                sectionMarkers = emptyList(),
                hasPendingChanges = false,
                auditioningKick = null
            )
        }
    }

    // ==================== STREAMING / DEEZER / LINKS ====================

    fun onDeezerQueryChange(q: String) {
        _uiState.update { it.copy(deezerQuery = q) }
    }

    fun searchDeezerNow() {
        val q = _uiState.value.deezerQuery.trim()
        if (q.isEmpty()) return
        viewModelScope.launch {
            _uiState.update { it.copy(isSearchingDeezer = true, errorBanner = null) }
            try {
                val results = withContext(Dispatchers.IO) {
                    LibraryAndStreamingRepository.searchDeezer(q, limit = 15)
                }
                _uiState.update {
                    it.copy(
                        isSearchingDeezer = false,
                        deezerResults = results,
                        errorBanner = if (results.isEmpty()) "Aucun aperçu Deezer trouvé pour « $q »." else null
                    )
                }
            } catch (t: Throwable) {
                _uiState.update {
                    it.copy(
                        isSearchingDeezer = false,
                        errorBanner = "Impossible de joindre Deezer (vérifie ta connexion) : ${t.message ?: "hors-ligne"}"
                    )
                }
            }
        }
    }

    fun loadDeezerPreviewTrack(track: DeezerSearchTrack) {
        val prevJob = activeWorkJob
        val gen = ++workGeneration
        runCatching { NativeDspBridge.nativeSessionRequestCancel() }
        prevJob?.cancel()

        activeWorkJob = viewModelScope.launch {
            prevJob?.join()
            if (gen != workGeneration) return@launch
            _uiState.update {
                it.copy(
                    activeTab = StudioTab.STUDIO,
                    auditioningKick = null,
                    isBusy = true,
                    busyMessage = "Téléchargement aperçu 30 s Deezer (${track.title})…",
                    busyProgress = 0.15f,
                    canCancelBusy = true,
                    errorBanner = null,
                    resolvedLink = null
                )
            }
            try {
                val cachedFile = withContext(Dispatchers.IO) {
                    LibraryAndStreamingRepository.downloadPreviewToCache(
                        context = appContext,
                        previewUrl = track.previewUrl,
                        trackId = track.id,
                        title = track.title,
                        artist = track.artist
                    )
                }
                if (gen != workGeneration) return@launch
                refreshCachedPreviews()
                val item = AudioTrackItem(
                    id = "dz_${track.id}",
                    title = "${track.title} (Aperçu 30s)",
                    artist = track.artist,
                    durationMs = 30_000L,
                    sourceType = TrackSourceType.DEEZER_PREVIEW,
                    localFilePath = cachedFile.absolutePath,
                    previewUrl = track.previewUrl,
                    coverUrl = track.coverUrl,
                    sizeBytes = cachedFile.length()
                )
                loadTrack(item, autoRemixImmediately = true)
            } catch (_: CancellationException) {
                if (gen == workGeneration) {
                    _uiState.update { it.copy(isBusy = false, busyMessage = "", busyProgress = 0f, canCancelBusy = false) }
                }
            } catch (t: Throwable) {
                if (gen == workGeneration) {
                    _uiState.update {
                        it.copy(
                            isBusy = false,
                            busyMessage = "",
                            busyProgress = 0f,
                            canCancelBusy = false,
                            errorBanner = "Impossible de récupérer l'aperçu Deezer : ${t.message}"
                        )
                    }
                }
            }
        }
    }

    fun handleIncomingShareLink(rawText: String) {
        if (rawText.isBlank()) return
        val prevJob = activeWorkJob
        val gen = ++workGeneration
        runCatching { NativeDspBridge.nativeSessionRequestCancel() }
        prevJob?.cancel()

        activeWorkJob = viewModelScope.launch {
            prevJob?.join()
            if (gen != workGeneration) return@launch
            _uiState.update {
                it.copy(
                    isBusy = true,
                    busyMessage = "Résolution du lien Spotify / SoundCloud / Deezer…",
                    busyProgress = 0.35f,
                    canCancelBusy = true,
                    errorBanner = null
                )
            }
            try {
                val locals = _uiState.value.localTracks.ifEmpty {
                    withContext(Dispatchers.IO) { LibraryAndStreamingRepository.scanLocalAudioTracks(appContext) }
                }
                val resolved = withContext(Dispatchers.IO) {
                    LibraryAndStreamingRepository.resolveStreamingLink(rawText, locals)
                }
                if (gen != workGeneration) return@launch
                if (resolved == null) {
                    _uiState.update {
                        it.copy(
                            isBusy = false,
                            busyMessage = "",
                            busyProgress = 0f,
                            canCancelBusy = false,
                            errorBanner = "Lien streaming non reconnu ou hors-ligne. Utilise un lien Spotify, SoundCloud ou Deezer."
                        )
                    }
                } else {
                    _uiState.update {
                        it.copy(
                            isBusy = false,
                            busyMessage = "",
                            busyProgress = 0f,
                            canCancelBusy = false,
                            localTracks = locals,
                            resolvedLink = resolved,
                            activeTab = StudioTab.LIBRARY
                        )
                    }
                }
            } catch (_: CancellationException) {
                if (gen == workGeneration) {
                    _uiState.update { it.copy(isBusy = false, busyMessage = "", busyProgress = 0f, canCancelBusy = false) }
                }
            } catch (t: Throwable) {
                if (gen == workGeneration) {
                    _uiState.update {
                        it.copy(
                            isBusy = false,
                            busyMessage = "",
                            busyProgress = 0f,
                            canCancelBusy = false,
                            errorBanner = "Erreur résolution lien : ${t.message}"
                        )
                    }
                }
            }
        }
    }

    fun pauseAudio() {
        player.pause()
        _uiState.update { it.copy(auditioningKick = null) }
    }

    override fun onCleared() {
        super.onCleared()
        workGeneration++
        runCatching { NativeDspBridge.nativeSessionRequestCancel() }
        activeWorkJob?.cancel()
        player.release()
        runCatching { NativeDspBridge.nativeSessionClear() }
    }

    private fun formatTimeSec(sec: Float): String {
        val total = sec.coerceAtLeast(0f).roundToInt()
        return String.format(Locale.US, "%d:%02d", total / 60, total % 60)
    }
}
