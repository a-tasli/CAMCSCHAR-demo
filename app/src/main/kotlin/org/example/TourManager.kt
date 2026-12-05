package org.example

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.UUID
import kotlin.math.hypot

data class ScriptLine(val index: Int, val text: String, val isKeyFact: Boolean = false)

data class HistoryItem(
    val text: String,
    val isUtterance: Boolean = false,
    val showImage: Boolean? = null,
    val location: String? = null,
    val utteranceIndex: Int? = null
)

class TourManager(private val context: Context, private val ttsManager: TTSManager) {
    private val detailedScript = mutableListOf<ScriptLine>()
    private val simplifiedScript = mutableListOf<ScriptLine>()

    val availableLocations = listOf("guide", "amphitheatre", "lake_memorial", "tosun_terzioglu_garden")

    private val _currentLocation = MutableStateFlow("guide")
    val currentLocation: StateFlow<String> = _currentLocation.asStateFlow()

    private val _currentArea = MutableStateFlow("None")
    val currentArea: StateFlow<String> = _currentArea.asStateFlow()

    // ---- Audio-first pivot (pipeline-spec.md §7) --------------------------------
    // Presentation mode and the derived audio parameters are first-class state so the
    // UI (§7.0), the experiment logger (§8) and the media notification observe them.

    // The app launches in AUDIO_FIRST by default (v2 pivot): eyes-free audio tour
    // with the large map + collapsible researcher transcript. Switchable from Debug.
    private val _presentationMode = MutableStateFlow(PresentationMode.AUDIO_FIRST)
    val presentationMode: StateFlow<PresentationMode> = _presentationMode.asStateFlow()

    val earconManager = EarconManager(context)
    val modalityManager = ModalityManager()
    val auditoryModality = AuditoryModality(ttsManager, earconManager)

    val audioParams: StateFlow<AudioTourParams>
        get() = auditoryModality.currentParams

    private val _loadLevel = MutableStateFlow("Waiting...")
    val loadLevel: StateFlow<String> = _loadLevel.asStateFlow()

    /** True when running an audio mode (AUDIO_FIRST / AUDIO_ONLY). */
    private val isAudioMode: Boolean
        get() = _presentationMode.value != PresentationMode.MULTIMODAL

    // Checkpoint-repetition and overload-recap bookkeeping (§7.1)
    private var checkpointActive = false
    private var lastCheckpointRepeatedIndex = -1
    private var isRecapUtterance = false
    private var pausedByOverload = false
    private var lastSpokenText: String? = null
    private var lastSpokenIndex = -1

    var currentIndex = 0
        private set
    private var maxIndex = 0
    private var currentUtteranceId: String? = null

    private var guideFinished = false

    private val _history = MutableStateFlow<List<HistoryItem>>(listOf(HistoryItem("Welcome to the Campus Tour! Press 'Start Tour' to begin.")))
    val history: StateFlow<List<HistoryItem>> = _history.asStateFlow()

    private val _isPlaying = MutableStateFlow(false)
    val isPlaying: StateFlow<Boolean> = _isPlaying.asStateFlow()

    /** True from when the user starts the tour until all POIs complete, finishTour(), or resetAppState(). */
    private val _isTourActive = MutableStateFlow(false)
    val isTourActive: StateFlow<Boolean> = _isTourActive.asStateFlow()

    /** Tracks whether the user explicitly paused playback (as opposed to script completion or overload pause). */
    private var userPaused = false

    private val _isDetailed = MutableStateFlow(true)
    val isDetailed: StateFlow<Boolean> = _isDetailed.asStateFlow()

    private val _isAutoMode = MutableStateFlow(true)
    val isAutoMode: StateFlow<Boolean> = _isAutoMode.asStateFlow()

    private val _isLargeImageMode = MutableStateFlow(false)
    val isLargeImageMode: StateFlow<Boolean> = _isLargeImageMode.asStateFlow()

    private val _isManualGpsMode = MutableStateFlow(false)
    val isManualGpsMode: StateFlow<Boolean> = _isManualGpsMode.asStateFlow()

    private val _manualLocationLat = MutableStateFlow<Double?>(null)
    val manualLocationLat: StateFlow<Double?> = _manualLocationLat.asStateFlow()

    private val _manualLocationLon = MutableStateFlow<Double?>(null)
    val manualLocationLon: StateFlow<Double?> = _manualLocationLon.asStateFlow()

    private val _manualGpsResetTrigger = MutableStateFlow(0)
    val manualGpsResetTrigger: StateFlow<Int> = _manualGpsResetTrigger.asStateFlow()

    private val _isManualLoadMode = MutableStateFlow(false)
    val isManualLoadMode: StateFlow<Boolean> = _isManualLoadMode.asStateFlow()

    private val _manualLoadLevel = MutableStateFlow("Low")
    val manualLoadLevel: StateFlow<String> = _manualLoadLevel.asStateFlow()

    private var lastAutoLoadLevel: String = "Waiting..."
    private var lastIsSpeaking: Boolean = false

    private val _stopAndUploadTrigger = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val stopAndUploadTrigger = _stopAndUploadTrigger.asSharedFlow()

    private val _tourFinishedEvent = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val tourFinishedEvent = _tourFinishedEvent.asSharedFlow()

    val requiredPois = listOf("amphitheatre", "lake_memorial", "tosun_terzioglu_garden")
    private val _completedPois = MutableStateFlow<Set<String>>(emptySet())
    val completedPois: StateFlow<Set<String>> = _completedPois.asStateFlow()

    private val _isEndOfTourReached = MutableStateFlow(false)
    val isEndOfTourReached: StateFlow<Boolean> = _isEndOfTourReached.asStateFlow()

    fun setEndOfTourReached(reached: Boolean) {
        _isEndOfTourReached.value = reached
        if (reached) {
            _tourFinishedEvent.tryEmit(Unit)
        }
    }

    fun recordPoiCompleted(location: String) {
        if (location in requiredPois) {
            _completedPois.value = _completedPois.value + location
        }
        checkEndOfTour()
    }

    fun checkEndOfTour() {
        if (_completedPois.value.containsAll(requiredPois) && !_isEndOfTourReached.value) {
            _isEndOfTourReached.value = true
            _isTourActive.value = false
            _tourFinishedEvent.tryEmit(Unit)
        }
    }

    fun resetCompletedPois() {
        _completedPois.value = emptySet()
        _isEndOfTourReached.value = false
    }

    fun resetAppState() {
        if (_isPlaying.value) {
            delayJob?.cancel()
            auditoryModality.stop()
            _isPlaying.value = false
        }
        delayJob?.cancel()
        auditoryModality.stop()
        guideFinished = false
        _isTourActive.value = false
        userPaused = false
        _completedPois.value = emptySet()
        _isEndOfTourReached.value = false
        _currentArea.value = "None"
        _isLargeImageMode.value = false
        _isDetailed.value = true
        checkpointActive = false
        lastCheckpointRepeatedIndex = -1
        isRecapUtterance = false
        pausedByOverload = false
        lastSpokenText = null
        lastSpokenIndex = -1
        _loadLevel.value = if (_isManualLoadMode.value) _manualLoadLevel.value else "Waiting..."
        lastAutoLoadLevel = "Waiting..."
        modalityManager.resetAll()
        loadScripts("guide")
        _history.value = listOf(HistoryItem("Welcome to the Campus Tour! Press 'Start Tour' to begin."))
    }

    fun debugCompleteAllPois() {
        _completedPois.value = requiredPois.toSet()
        checkEndOfTour()
    }

    /** Participant-safe status string shown in the persistent foreground notification (no load/debug info). */
    fun notificationStatusText(): String {
        val locLabel = _currentLocation.value.replace('_', ' ')
            .split(" ")
            .joinToString(" ") { it.replaceFirstChar { c -> c.uppercase() } }
        return when {
            _isPlaying.value -> "Playing: $locLabel"
            _isTourActive.value && !userPaused -> "Tour active — running in background"
            else -> "Paused — $locLabel"
        }
    }

    fun setManualGpsMode(enabled: Boolean, defaultLat: Double?, defaultLon: Double?) {
        _isManualGpsMode.value = enabled
        if (enabled && _manualLocationLat.value == null) {
            _manualLocationLat.value = defaultLat ?: 40.892
            _manualLocationLon.value = defaultLon ?: 29.377
        }
    }

    fun resetManualLocation(defaultLat: Double?, defaultLon: Double?) {
        _manualLocationLat.value = defaultLat ?: 40.892
        _manualLocationLon.value = defaultLon ?: 29.377
        _manualGpsResetTrigger.value += 1
        checkLocation(_manualLocationLat.value!!, _manualLocationLon.value!!)
    }

    fun updateManualLocation(lat: Double, lon: Double) {
        _manualLocationLat.value = lat
        _manualLocationLon.value = lon
        checkLocation(lat, lon)
    }

    fun setManualLoadMode(enabled: Boolean) {
        _isManualLoadMode.value = enabled
        if (enabled) {
            updateContext(_manualLoadLevel.value, lastIsSpeaking, fromManual = true)
        } else {
            updateContext(lastAutoLoadLevel, lastIsSpeaking, fromManual = false)
        }
    }

    fun setManualLoadLevel(level: String) {
        _manualLoadLevel.value = level
        if (_isManualLoadMode.value) {
            updateContext(level, lastIsSpeaking, fromManual = true)
        }
    }

    private var currentLoadLevel = "Waiting..."
    private var delayJob: Job? = null
    private var currentDelay = 0L

    private val scope = CoroutineScope(
        try {
            Dispatchers.Main.also { it.isDispatchNeeded(kotlin.coroutines.EmptyCoroutineContext) }
        } catch (_: Throwable) {
            Dispatchers.Unconfined
        }
    )

    typealias POI = org.example.POI

    val pois: List<POI> by lazy { PoiRepository.loadPois(context) }

    private fun distanceMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val earthRadiusMeters = 6_371_000.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = kotlin.math.sin(dLat / 2.0).let { it * it } +
            kotlin.math.cos(Math.toRadians(lat1)) * kotlin.math.cos(Math.toRadians(lat2)) *
            kotlin.math.sin(dLon / 2.0).let { it * it }
        return 2.0 * earthRadiusMeters * kotlin.math.asin(kotlin.math.sqrt(a.coerceIn(0.0, 1.0)))
    }

    fun checkLocation(lat: Double, lon: Double) {
        var foundPoi: String? = null
        for (poi in pois) {
            val distMeters = distanceMeters(lat, lon, poi.lat, poi.lon)
            val effectiveRadius = if (_currentArea.value == poi.name) poi.radiusMeters + 5.0 else poi.radiusMeters
            if (distMeters <= effectiveRadius) {
                foundPoi = poi.name
                break
            }
        }
        _currentArea.value = foundPoi ?: "None"

        if (foundPoi == null) return

        // Each POI script plays at most once start-to-end per tour: never re-select or restart a completed POI.
        if (foundPoi in _completedPois.value) return

        // Select an uncompleted POI whenever it is not already the active script location.
        if (_currentLocation.value == "guide" || _currentLocation.value != foundPoi) {
            val shouldAutoPlay = _isPlaying.value || (_isTourActive.value && !userPaused)
            selectLocation(foundPoi)
            if (shouldAutoPlay) {
                _isPlaying.value = true
                _isTourActive.value = true
                if (isAudioMode) {
                    // POI arrival earcon just before the first line of the POI script (§7.2)
                    auditoryModality.playPoiArrival()
                    playCurrentIndexWithDelay(extraLeadInMs = auditoryModality.config.poiArrivalLeadInMs)
                } else {
                    playCurrentIndexWithDelay()
                }
            }
        }
    }

    init {
        modalityManager.register(auditoryModality)
        loadScripts("guide")

        scope.launch {
            ttsManager.onUtteranceCompleted.collect { utteranceId ->
                if (currentUtteranceId != null && utteranceId == currentUtteranceId) {
                    if (isRecapUtterance) {
                        // A recap re-spoke the last completed line; continue from where the tour left off
                        isRecapUtterance = false
                        lastCheckpointRepeatedIndex = currentIndex
                        if (currentIndex == lastSpokenIndex) {
                            currentIndex++
                        }
                        if (_isPlaying.value) {
                            if (currentIndex < maxIndex) {
                                playCurrentIndexWithDelay()
                            } else {
                                endOfScriptReached()
                            }
                        }
                    } else if (_isPlaying.value && checkpointActive && currentLoadLevel != "Overload" &&
                        currentIndex != lastCheckpointRepeatedIndex && isCheckpointLine(currentIndex)
                    ) {
                        // High-load checkpoint (§7.1): re-speak the just-finished key line once
                        lastCheckpointRepeatedIndex = currentIndex
                        speakCurrentLineAsCheckpoint()
                    } else {
                        if (_isPlaying.value) {
                            currentIndex++
                            if (currentIndex < maxIndex) {
                                playCurrentIndexWithDelay()
                            } else {
                                endOfScriptReached()
                            }
                        }
                    }
                }
            }
        }
    }

    private fun loadScripts(location: String) {
        detailedScript.clear()
        simplifiedScript.clear()

        detailedScript.addAll(parseScript("scripts/${location}_detailed.txt"))
        simplifiedScript.addAll(parseScript("scripts/${location}_simplified.txt"))

        maxIndex = detailedScript.size.coerceAtLeast(simplifiedScript.size)
        currentIndex = 0
        lastCheckpointRepeatedIndex = -1
        lastSpokenIndex = -1
        _currentLocation.value = location
    }

    fun selectLocation(location: String) {
        if (_isPlaying.value) {
            delayJob?.cancel()
            auditoryModality.stop()
            _isPlaying.value = false
        }
        loadScripts(location)
        _history.value = listOf(HistoryItem(text = "Selected ${location.replace('_', ' ')}. Press Play to start.", isUtterance = false))
        if (location == "guide") {
            _completedPois.value = emptySet()
            _isEndOfTourReached.value = false
        } else if (!_completedPois.value.containsAll(requiredPois)) {
            _isEndOfTourReached.value = false
        }
    }

    /**
     * Parses a script asset. A leading `*` marks a key-fact line and is stripped from
     * the spoken text (content conventions, pipeline-spec.md §7.4). Key-fact markers
     * drive checkpoint repetition; when a script has none, checkpoints fall back to
     * repeating the previous line.
     */
    private fun parseScript(assetPath: String): List<ScriptLine> {
        val lines = mutableListOf<ScriptLine>()
        try {
            val inputStream = context.assets.open(assetPath)
            val reader = BufferedReader(InputStreamReader(inputStream))
            var index = 1
            reader.forEachLine { line ->
                if (line.isNotBlank()) {
                    val trimmed = line.trim()
                    val isKeyFact = trimmed.startsWith("*")
                    val text = if (isKeyFact) trimmed.removePrefix("*").trim() else trimmed
                    if (text.isNotBlank()) {
                        lines.add(ScriptLine(index++, text, isKeyFact))
                    }
                }
            }
            reader.close()
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return lines
    }

    private fun currentScript(): List<ScriptLine> =
        if (_isDetailed.value) detailedScript else simplifiedScript

    /** Checkpoint target check (§7.1): only key-fact lines marked with '*' repeat once before advancing. */
    private fun isCheckpointLine(index: Int): Boolean {
        val script = currentScript()
        if (index !in script.indices) return false
        return script[index].isKeyFact
    }

    private fun speakCurrentLineAsCheckpoint() {
        val script = currentScript()
        if (currentIndex !in script.indices) return
        val line = script[currentIndex]
        lastSpokenText = line.text
        val updatedHistory = _history.value.toMutableList()
        updatedHistory.add(
            HistoryItem(
                text = line.text,
                isUtterance = true,
                location = _currentLocation.value,
                utteranceIndex = line.index
            )
        )
        _history.value = updatedHistory
        currentUtteranceId = UUID.randomUUID().toString()
        auditoryModality.speak(line.text, currentUtteranceId!!)
    }

    private fun endOfScriptReached() {
        _isPlaying.value = false
        val updatedHistory = _history.value.toMutableList()
        updatedHistory.add(HistoryItem(text = "End of script reached. Waiting for next location...", isUtterance = false))
        _history.value = updatedHistory
        recordPoiCompleted(_currentLocation.value)
        if (isAudioMode) {
            auditoryModality.playEndOfTour()
        }
    }

    fun toggleAutoMode() {
        setAutoMode(!_isAutoMode.value)
    }

    fun toggleLargeImageMode() {
        // Only meaningful under MULTIMODAL (§7.6); audio modes have no visual tier.
        if (_presentationMode.value == PresentationMode.MULTIMODAL) {
            _isLargeImageMode.value = !_isLargeImageMode.value
        }
    }

    fun setPresentationMode(mode: PresentationMode) {
        _presentationMode.value = mode
        // Re-apply the current configuration under the new mode.
        updateContext(currentLoadLevel, false)
    }

    fun setAutoMode(enabled: Boolean) {
        _isAutoMode.value = enabled
        if (!enabled) {
            pausedByOverload = false
        }
        // Static mode: fixed at what we show to low cognitive load users (small images,
        // fast tts, detailed script).
        updateContext(currentLoadLevel, false)
    }

    fun startTour() {
        // Each POI script plays at most once per tour: do not restart a completed POI.
        if (_currentLocation.value in _completedPois.value) return
        if (!_isPlaying.value) {
            _isTourActive.value = true
            userPaused = false
            _isPlaying.value = true
            if (currentIndex < maxIndex) {
                playCurrentIndexWithDelay()
            } else {
                currentIndex = 0
                playCurrentIndexWithDelay()
            }
        }
    }

    fun finishTour() {
        delayJob?.cancel()
        auditoryModality.stop()
        _isPlaying.value = false
        _isTourActive.value = false
        userPaused = false
        guideFinished = true

        val updatedHistory = _history.value.toMutableList()
        updatedHistory.add(HistoryItem(text = "Tour finished.", isUtterance = false))
        _history.value = updatedHistory
        recordPoiCompleted(_currentLocation.value)
        _isEndOfTourReached.value = true
        if (isAudioMode) {
            auditoryModality.playEndOfTour()
        }
        _tourFinishedEvent.tryEmit(Unit)
    }

    private var lastNavClickTime = 0L
    private val navLock = Any()

    fun nextIndex() {
        synchronized(navLock) {
            val now = System.currentTimeMillis()
            if (now - lastNavClickTime < 200L) return
            lastNavClickTime = now

            delayJob?.cancel()
            delayJob = null
            auditoryModality.stop()
            currentUtteranceId = null

            if (currentIndex < maxIndex - 1) {
                currentIndex++
                if (_isPlaying.value) {
                    playCurrentIndexWithDelay()
                } else {
                    playCurrentIndex()
                }
            } else {
                endOfScriptReached()
            }
        }
    }

    fun prevIndex() {
        synchronized(navLock) {
            val now = System.currentTimeMillis()
            if (now - lastNavClickTime < 200L) return
            lastNavClickTime = now

            delayJob?.cancel()
            delayJob = null
            auditoryModality.stop()
            currentUtteranceId = null

            if (currentIndex > 0) {
                currentIndex--
                if (_isPlaying.value) {
                    playCurrentIndexWithDelay()
                } else {
                    playCurrentIndex()
                }
            } else {
                // If already at the first line, restart line 0 so playback does not stall or stop
                if (_isPlaying.value) {
                    playCurrentIndexWithDelay()
                } else {
                    playCurrentIndex()
                }
            }
        }
    }

    /**
     * Broadcasts cognitive load state to all registered presentation modalities
     * and coordinates playback state transitions (e.g. overload pause / recap).
     */
    fun updateContext(level: String, isSpeaking: Boolean = false, fromManual: Boolean = false) {
        lastIsSpeaking = isSpeaking
        if (!fromManual) {
            lastAutoLoadLevel = level
        }
        val effectiveLevel = if (_isManualLoadMode.value) _manualLoadLevel.value else level
        val previousLevel = currentLoadLevel
        currentLoadLevel = effectiveLevel
        _loadLevel.value = effectiveLevel

        val loadState = CognitiveLoadState(
            loadLevel = effectiveLevel,
            previousLevel = previousLevel,
            isSpeaking = isSpeaking,
            isAutoMode = _isAutoMode.value,
            isAudioMode = isAudioMode
        )
        modalityManager.notifyCognitiveLoadChanged(loadState)

        if (_isAutoMode.value) {
            val params = auditoryModality.currentParams.value
            currentDelay = params.pauseMs
            _isDetailed.value = params.detailed
            checkpointActive = params.checkpoint

            if (_presentationMode.value == PresentationMode.MULTIMODAL) {
                // Legacy v1 visual tier (§7.6)
                when (effectiveLevel) {
                    "Low", "Waiting..." -> _isLargeImageMode.value = false
                    "Medium", "High" -> _isLargeImageMode.value = true
                    "Overload" -> _isLargeImageMode.value = true
                }
            } else {
                _isLargeImageMode.value = false
            }

            // Overload transition (§7.1): pause immediately and remember that WE paused
            // playback so recovery can auto-resume with a recap.
            if (effectiveLevel == "Overload" && previousLevel != "Overload" && _isPlaying.value) {
                pausedByOverload = true
                delayJob?.cancel()
                delayJob = null
                auditoryModality.stop()
                currentUtteranceId = null
                _isPlaying.value = false
            }

            // Recovery: resume automatically; in audio modes lead with a one-line recap
            // because there is no visual cue showing where the tour resumed.
            if (previousLevel == "Overload" && effectiveLevel != "Overload" && effectiveLevel != "Waiting..." &&
                !_isPlaying.value && pausedByOverload
            ) {
                pausedByOverload = false
                if (currentIndex < maxIndex) {
                    _isPlaying.value = true
                    val recapText = lastSpokenText
                    if (isAudioMode && recapText != null && params.recapOnResume) {
                        val updatedHistory = _history.value.toMutableList()
                        updatedHistory.add(HistoryItem(text = "(recap) $recapText", isUtterance = false, location = _currentLocation.value))
                        _history.value = updatedHistory
                        isRecapUtterance = true
                        currentUtteranceId = UUID.randomUUID().toString()
                        auditoryModality.speak(recapText, currentUtteranceId!!)
                    } else {
                        playCurrentIndexWithDelay()
                    }
                }
            }
        } else {
            // Static mode (§7.5): fixed at the Low configuration, no adaptation.
            val staticParams = auditoryModality.currentParams.value
            currentDelay = staticParams.pauseMs
            _isDetailed.value = true
            checkpointActive = false
            _isLargeImageMode.value = false
        }
    }

    private fun playCurrentIndexWithDelay(extraLeadInMs: Long = 0L) {
        delayJob?.cancel()
        currentUtteranceId = null
        delayJob = scope.launch {
            if (extraLeadInMs + currentDelay > 0) {
                delay(extraLeadInMs + currentDelay)
            }
            playCurrentIndex()
        }
    }

    fun togglePlayPause() {
        synchronized(navLock) {
            val now = System.currentTimeMillis()
            if (now - lastNavClickTime < 200L) return
            lastNavClickTime = now

            if (_isPlaying.value) {
                _isPlaying.value = false
                userPaused = true
                delayJob?.cancel()
                delayJob = null
                auditoryModality.stop()
                currentUtteranceId = null
            } else {
                if (_currentLocation.value in _completedPois.value) return
                _isTourActive.value = true
                userPaused = false
                _isPlaying.value = true
                if (currentIndex < maxIndex) {
                    playCurrentIndexWithDelay()
                } else {
                    currentIndex = 0
                    playCurrentIndexWithDelay()
                }
            }
        }
    }

    fun toggleScript() {
        _isDetailed.value = !_isDetailed.value
    }

    private fun playCurrentIndex() {
        if (_isAutoMode.value) {
            when (currentLoadLevel) {
                "Low", "Medium", "Waiting..." -> _isDetailed.value = true
                "High" -> _isDetailed.value = false
                "Overload" -> {
                    _isPlaying.value = false
                    return
                }
            }
        } else {
            // Static mode: always detailed script
            _isDetailed.value = true
        }

        val script = if (_isDetailed.value) detailedScript else simplifiedScript
        if (currentIndex < script.size) {
            val line = script[currentIndex]
            lastSpokenText = line.text
            lastSpokenIndex = currentIndex

            val nonUtterances = _history.value.filter { !it.isUtterance }
            val utterances = script.take(currentIndex + 1).map {
                HistoryItem(
                    text = it.text,
                    isUtterance = true,
                    location = _currentLocation.value,
                    utteranceIndex = it.index
                )
            }
            _history.value = nonUtterances + utterances

            val newId = UUID.randomUUID().toString()
            currentUtteranceId = newId
            auditoryModality.speak(line.text, newId)
        } else {
            // In case the scripts have different lengths
            endOfScriptReached()
        }
    }

    fun toggleImageForUtterance(index: Int, currentExpandedState: Boolean) {
        val updatedHistory = _history.value.toMutableList()
        if (index in updatedHistory.indices) {
            val item = updatedHistory[index]
            if (item.isUtterance) {
                updatedHistory[index] = item.copy(showImage = !currentExpandedState)
                _history.value = updatedHistory
            }
        }
    }
}
