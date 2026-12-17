package org.example

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** A required runtime permission that is currently not granted. */
data class PermissionIssue(
    val permission: String,
    val label: String,
    /** True when the system will no longer show the runtime dialog (must be enabled in Settings). */
    val permanentlyDenied: Boolean
)

class MainActivity : ComponentActivity() {

    private val analyzer = GaitAnalyzer()
    private val scanThrottler = BleScanThrottler()
    private lateinit var sensorManager: GaitSensorManager
    private lateinit var bleManager: BleHeartRateManager
    private lateinit var ambientScanManager: AmbientScanManager
    private lateinit var voiceManager: VoiceSensorManager
    private lateinit var locationSensorManager: LocationSensorManager
    private lateinit var ttsManager: TTSManager
    private lateinit var tourManager: TourManager
    private lateinit var dataManager: ExperimentDataManager

    private val _missingPermissions = MutableStateFlow<List<PermissionIssue>>(emptyList())
    val missingPermissions: StateFlow<List<PermissionIssue>> = _missingPermissions.asStateFlow()

    /** Set once the runtime dialog has been shown at least once, so "permanently denied" detection is reliable. */
    private var hasRequestedPermissions = false

    private val requestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        refreshPermissionState()
        if (_missingPermissions.value.isEmpty()) {
            startSensorsRequiringPermissions()
        } else {
            val deniedAgain = permissions.entries.count { !it.value }
            Toast.makeText(
                this,
                "$deniedAgain permission(s) still not granted. Grant them in Settings if the dialog no longer appears.",
                Toast.LENGTH_LONG
            ).show()
        }
        ambientScanManager.onPermissionsUpdated()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        volumeControlStream = AudioManager.STREAM_MUSIC
        ensureOsmDroidConfigured(applicationContext)

        sensorManager = GaitSensorManager(this, analyzer)
        bleManager = BleHeartRateManager(this, scanThrottler)
        ambientScanManager = AmbientScanManager(this, scanThrottler)
        voiceManager = VoiceSensorManager(this)
        locationSensorManager = LocationSensorManager(this)
        ttsManager = TTSManager(this)
        tourManager = TourManager(this, ttsManager)
        dataManager = ExperimentDataManager(this)

        // Eyes-free playback control (§7.3): media notification / MediaSession in TourService
        TourControlBridge.playPause = {
            if (tourManager.isPlaying.value) tourManager.togglePlayPause() else tourManager.startTour()
        }
        TourControlBridge.next = { tourManager.nextIndex() }
        TourControlBridge.previous = { tourManager.prevIndex() }
        TourControlBridge.isPlaying = { tourManager.isPlaying.value }
        TourControlBridge.isKeepAlive = { shouldKeepSessionAlive() }
        TourControlBridge.statusText = {
            if (analyzer.calibrationState.value.phase == CalibrationPhase.CALIBRATING) {
                "Calibration in progress"
            } else {
                tourManager.notificationStatusText()
            }
        }

        checkAndRequestPermissions()

        setContent {
            MaterialTheme {
                Surface(color = Color.White) {
                    MainAppScreen(
                        activity = this,
                        analyzer = analyzer,
                        bleManager = bleManager,
                        ambientScanManager = ambientScanManager,
                        voiceManager = voiceManager,
                        locationSensorManager = locationSensorManager,
                        tourManager = tourManager,
                        dataManager = dataManager,
                        ttsManager = ttsManager
                    )
                }
            }
        }
    }

    /**
     * Canonical list of runtime permissions the app requires. SDK-gated so the list
     * exactly matches what the manifest requests for the running Android version.
     */
    private fun requiredRuntimePermissions(): List<String> {
        val permissionsList = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.RECORD_AUDIO
        )

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissionsList.add(Manifest.permission.POST_NOTIFICATIONS)
            permissionsList.add(Manifest.permission.NEARBY_WIFI_DEVICES)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            permissionsList.add(Manifest.permission.BLUETOOTH_SCAN)
            permissionsList.add(Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            permissionsList.add(Manifest.permission.BLUETOOTH)
            permissionsList.add(Manifest.permission.BLUETOOTH_ADMIN)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            permissionsList.add(Manifest.permission.ACTIVITY_RECOGNITION)
            // NOTE: ACCESS_BACKGROUND_LOCATION is deliberately NOT requested here.
            // On Android 11+ (API 30) the system auto-denies it in the standard runtime
            // dialog (it can only be granted via Settings > Location > Allow all the time),
            // and repeated denials set USER_FIXED. Including it made this whole batch fail,
            // which blocked the BLE auto-connect and location startup entirely.
            // Nothing in the app currently reads it, so it stays declared in the manifest only.
        }

        return permissionsList
    }

    private fun permissionLabel(permission: String): String = when (permission) {
        Manifest.permission.ACCESS_FINE_LOCATION -> "Precise location"
        Manifest.permission.ACCESS_COARSE_LOCATION -> "Approximate location"
        Manifest.permission.RECORD_AUDIO -> "Microphone"
        Manifest.permission.POST_NOTIFICATIONS -> "Notifications"
        Manifest.permission.NEARBY_WIFI_DEVICES -> "Nearby Wi-Fi devices"
        Manifest.permission.BLUETOOTH_SCAN -> "Bluetooth scanning"
        Manifest.permission.BLUETOOTH_CONNECT -> "Bluetooth connect"
        Manifest.permission.BLUETOOTH -> "Bluetooth"
        Manifest.permission.BLUETOOTH_ADMIN -> "Bluetooth administration"
        Manifest.permission.ACTIVITY_RECOGNITION -> "Physical activity"
        else -> permission
    }

    /**
     * Re-evaluates every required permission and publishes the missing ones to
     * [missingPermissions] (which drives the in-app banner).
     *
     * "Permanently denied" heuristic: after the runtime dialog has been shown once,
     * a still-missing permission that no longer offers a rationale dialog can only
     * be granted through system Settings.
     */
    private fun refreshPermissionState(): List<PermissionIssue> {
        val missing = requiredRuntimePermissions()
            .filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
            .map { permission ->
                val permanentlyDenied = hasRequestedPermissions &&
                    !shouldShowRequestPermissionRationale(permission)
                PermissionIssue(permission, permissionLabel(permission), permanentlyDenied)
            }
        _missingPermissions.value = missing
        return missing
    }

    private fun startSensorsRequiringPermissions() {
        bleManager.startScan()
        locationSensorManager.start()
        ambientScanManager.start()
    }

    private fun checkAndRequestPermissions() {
        val missing = refreshPermissionState()
        if (missing.isEmpty()) {
            startSensorsRequiringPermissions()
        } else {
            hasRequestedPermissions = true
            requestPermissionLauncher.launch(missing.map { it.permission }.toTypedArray())
        }
    }

    /** Re-asks askable permissions via the dialog, or falls back to the Settings page. */
    fun grantMissingPermissions() {
        val missing = refreshPermissionState()
        if (missing.isEmpty()) return
        if (missing.any { it.permanentlyDenied }) {
            // At least one permission can no longer be requested via the dialog,
            // so send the user to Settings where everything can be granted at once.
            openAppSettings()
        } else {
            hasRequestedPermissions = true
            requestPermissionLauncher.launch(missing.map { it.permission }.toTypedArray())
        }
    }

    private fun openAppSettings() {
        try {
            startActivity(
                Intent(
                    android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", packageName, null)
                )
            )
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    override fun onResume() {
        super.onResume()
        try {
            // Re-check after returning from the permission dialog or system Settings,
            // and refresh the missing-permissions banner. If everything is now granted,
            // kick off the HR scan that was previously blocked (the sensors below are
            // started unconditionally and internally no-op without permissions).
            if (refreshPermissionState().isEmpty() && hasRequestedPermissions) {
                bleManager.startScan()
            }
            sensorManager.start()
            voiceManager.start()
            locationSensorManager.start()
            ambientScanManager.start()
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    /** True while calibration or a tour session is active and sensors/service must survive screen-off. */
    fun shouldKeepSessionAlive(): Boolean =
        analyzer.calibrationState.value.phase == CalibrationPhase.CALIBRATING ||
            tourManager.isTourActive.value ||
            tourManager.isPlaying.value

    override fun onPause() {
        super.onPause()
        if (!shouldKeepSessionAlive()) {
            try {
                sensorManager.stop()
                voiceManager.stop()
                locationSensorManager.stop()
                ambientScanManager.stop()
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    override fun onStop() {
        super.onStop()
        if (!shouldKeepSessionAlive()) {
            try {
                sensorManager.stop()
                voiceManager.stop()
                locationSensorManager.stop()
                ambientScanManager.stop()
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        TourControlBridge.reset()
        bleManager.disconnect()
        ambientScanManager.destroy()
        ttsManager.shutdown()
    }
}

@Composable
fun MainAppScreen(
    activity: MainActivity,
    analyzer: GaitAnalyzer,
    bleManager: BleHeartRateManager,
    ambientScanManager: AmbientScanManager,
    voiceManager: VoiceSensorManager,
    locationSensorManager: LocationSensorManager,
    tourManager: TourManager,
    dataManager: ExperimentDataManager,
    ttsManager: TTSManager
) {
    var selectedTabIndex by remember { mutableStateOf(0) }
    val tabs = listOf("Tour", "Debug")
    val location by locationSensorManager.location.collectAsState()
    val missingPermissions by activity.missingPermissions.collectAsState()

    val context = androidx.compose.ui.platform.LocalContext.current
    val sharedPreferences = context.getSharedPreferences("CAMCSCHAR_PREFS", Context.MODE_PRIVATE)
    var serverUrl by remember {
        mutableStateOf(sharedPreferences.getString("server_url", "http://192.168.1.5:3000") ?: "http://192.168.1.5:3000")
    }
    val coroutineScope = rememberCoroutineScope()
    var showSurvey by remember { mutableStateOf(false) }
    var prefillTestSurvey by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        tourManager.tourFinishedEvent.collect {
            if (dataManager.isRecording) {
                dataManager.stopRecording()
            }
            try {
                TourService.stopService(context)
            } catch (e: Exception) {
                e.printStackTrace()
            }
            prefillTestSurvey = false
            showSurvey = true
        }
    }

    val isManualGpsMode by tourManager.isManualGpsMode.collectAsState()
    val manualLat by tourManager.manualLocationLat.collectAsState()
    val manualLon by tourManager.manualLocationLon.collectAsState()
    val isAutoMode by tourManager.isAutoMode.collectAsState()

    val effectiveLat = if (isManualGpsMode) manualLat else location?.latitude
    val effectiveLon = if (isManualGpsMode) manualLon else location?.longitude

    val isPlaying by tourManager.isPlaying.collectAsState()
    val isTourActive by tourManager.isTourActive.collectAsState()
    val rrIntervals by bleManager.rrIntervals.collectAsState()
    val calibrationState by analyzer.calibrationState.collectAsState()

    LaunchedEffect(effectiveLat, effectiveLon, calibrationState.isReadyForTour, showSurvey) {
        if (effectiveLat != null && effectiveLon != null && calibrationState.isReadyForTour && !showSurvey) {
            tourManager.checkLocation(effectiveLat, effectiveLon)
        }
    }

    // Keep the foreground service + persistent notification alive across the entire active session
    // (calibration, active playback, inter-POI transit, and overload pauses) so sensors and GPS
    // never stop when the screen turns off or the app goes into the background.
    val keepServiceAlive = (calibrationState.phase == CalibrationPhase.CALIBRATING) || isTourActive || isPlaying
    LaunchedEffect(keepServiceAlive) {
        if (keepServiceAlive) {
            val hasLocation = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.ACCESS_FINE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED || ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.ACCESS_COARSE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED

            if (hasLocation) {
                try {
                    TourService.startService(context)
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
        } else {
            try {
                TourService.stopService(context)
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    // Start O(1) NDJSON recording as soon as calibration OR the tour begins so the 60s
    // calibration walk is logged alongside the tour for exact offline baseline replay.
    val isCalibrating = calibrationState.phase == CalibrationPhase.CALIBRATING
    LaunchedEffect(isCalibrating, isPlaying, isTourActive) {
        if ((isCalibrating || isPlaying || isTourActive) && !dataManager.isRecording) {
            dataManager.startRecording()
        }
    }

    // Reset EWMA/hysteresis once when the actual tour starts (preserving locked baseline & restingHr).
    LaunchedEffect(isTourActive) {
        if (isTourActive) {
            analyzer.resetLoadController()
        }
    }
    val bleHeartRate by bleManager.heartRate.collectAsState()
    val bleConnectionState by bleManager.connectionState.collectAsState()
    val isSpeakingNow by voiceManager.isSpeaking.collectAsState()
    val speechDutyNow by voiceManager.speechDutyCycle10s.collectAsState()

    var features by remember { mutableStateOf<GaitFeatures?>(null) }
    var stepIntervals by remember { mutableStateOf<List<Float>>(emptyList()) }
    var pilotRunTag by remember { mutableStateOf("study") }

    LaunchedEffect(rrIntervals) {
        analyzer.addRRIntervals(rrIntervals)
    }

    // Steady 1 Hz ticker loop: reading latest state without restarting on speech toggle
    LaunchedEffect(Unit) {
        while (true) {
            try {
                val currentHr = bleManager.heartRate.value
                val speaking = voiceManager.isSpeaking.value
                val speechDuty10s = voiceManager.speechDutyCycle10s.value
                val liveLoc = locationSensorManager.location.value
                val isManualGps = tourManager.isManualGpsMode.value
                val curLat = if (isManualGps) tourManager.manualLocationLat.value else liveLoc?.latitude
                val curLon = if (isManualGps) tourManager.manualLocationLon.value else liveLoc?.longitude

                // Re-verify POI geofence membership at 1 Hz once calibrated so standing inside
                // a POI after a brief GPS flicker or post-calibration transition always selects it.
                if (curLat != null && curLon != null && analyzer.calibrationState.value.isReadyForTour && !showSurvey) {
                    tourManager.checkLocation(curLat, curLon)
                }

                ambientScanManager.updateAcousticContext(
                    noiseDbfs = voiceManager.ambientNoiseDbfs.value,
                    noisePeakDbfs = voiceManager.ambientNoisePeakDbfs.value,
                    midbandRatio = voiceManager.ambientMidbandRatio.value,
                    speechDuty10s = speechDuty10s
                )
                val ambientSnapshot = ambientScanManager.snapshot.value

                val computedFeatures = analyzer.analyze(currentHr, speaking, speechDuty10s)
                val recentStepTimestamps = analyzer.drainRecentStepTimestamps()
                val recentRawRrIntervals = analyzer.drainRecentRawRrIntervals()
                val vadWindowStats = voiceManager.drainVadWindowStats()
                val sessionPhase = when {
                    analyzer.calibrationState.value.phase == CalibrationPhase.CALIBRATING -> "calibration"
                    tourManager.isTourActive.value || tourManager.isPlaying.value -> "tour"
                    else -> "pre_tour"
                }

                val effectiveLevel = if (tourManager.isManualLoadMode.value) {
                    tourManager.manualLoadLevel.value
                } else {
                    computedFeatures?.loadLevel ?: "Waiting..."
                }
                val effectiveFeatures = computedFeatures?.copy(loadLevel = effectiveLevel)
                features = effectiveFeatures
                stepIntervals = analyzer.getStepIntervals()
                tourManager.updateContext(computedFeatures?.loadLevel ?: "Waiting...", speaking)

                dataManager.recordData(
                    hr = currentHr,
                    hrv = computedFeatures?.rmssd ?: 0.0,
                    stepVariance = computedFeatures?.stepTimeVariability ?: 0.0,
                    isSpeaking = speaking,
                    lat = curLat,
                    lon = curLon,
                    poi = tourManager.currentArea.value,
                    loadLevel = effectiveLevel,
                    combinedLoadIndex = computedFeatures?.combinedLoadIndex,
                    physicalStrain = computedFeatures?.physicalStrainScore ?: 0.0,
                    mentalHr = computedFeatures?.mentalHrBpm ?: 0.0,
                    isAutoMode = tourManager.isAutoMode.value,
                    isDetailed = tourManager.isDetailed.value,
                    isLargeImageMode = tourManager.isLargeImageMode.value,
                    scriptLine = tourManager.currentIndex + 1,
                    ttsSpeed = tourManager.audioParams.value.speed,
                    interLineDelayMs = tourManager.audioParams.value.pauseMs,
                    isCheckpointActive = tourManager.audioParams.value.checkpoint,
                    presentationMode = tourManager.presentationMode.value.name.lowercase(),
                    ambientContext = ambientSnapshot,
                    hrrFraction = computedFeatures?.hrrFraction ?: 0.0,
                    stepTimeMs = computedFeatures?.stepTime ?: 0.0,
                    strideTimeMs = computedFeatures?.strideTime ?: 0.0,
                    cadenceSpm = computedFeatures?.cadence ?: 0.0,
                    isWalking = computedFeatures?.isWalking ?: false,
                    stepCvPct = computedFeatures?.stepCvPercent ?: 0.0,
                    gaitZScore = computedFeatures?.gaitZScore ?: 0.0,
                    voiceZScore = computedFeatures?.voiceZScore ?: 0.0,
                    strainReserveBonus = computedFeatures?.strainReserveBonus ?: 0.0,
                    cusumScore = computedFeatures?.cusumScore ?: 0.0,
                    baselineCalibrated = computedFeatures?.baselineCalibrated ?: false,
                    baselineStepCvPct = computedFeatures?.baselineStepCvPct ?: 1.5,
                    baselineSigmaStepCvPct = computedFeatures?.baselineSigmaStepCvPct ?: 0.5,
                    restingHrBpm = computedFeatures?.restingHrBpm ?: analyzer.currentRestingHr,
                    activeScriptPoi = tourManager.currentLocation.value,
                    pilotRunTag = pilotRunTag,
                    sessionPhase = sessionPhase,
                    recentStepTimestampsNs = recentStepTimestamps,
                    recentRawRrIntervalsMs = recentRawRrIntervals,
                    vadWindowStats = vadWindowStats,
                    gpsAccuracyMeters = if (!isManualGps && liveLoc?.hasAccuracy() == true) liveLoc.accuracy else null,
                    gpsProvider = if (isManualGps) "manual" else liveLoc?.provider,
                    gpsSpeedMps = if (!isManualGps && liveLoc?.hasSpeed() == true) liveLoc.speed else null,
                    gpsAltitudeMeters = if (!isManualGps && liveLoc?.hasAltitude() == true) liveLoc.altitude else null
                )
            } catch (e: Exception) {
                e.printStackTrace()
            }
            delay(1000)
        }
    }

    if (showSurvey) {
        RetentionSurveyScreen(
            initialIsAutoMode = isAutoMode,
            serverUrl = serverUrl,
            dataManager = dataManager,
            prefillTestData = prefillTestSurvey,
            onSurveySubmitted = {
                showSurvey = false
                prefillTestSurvey = false
                analyzer.resetSession()
                tourManager.resetAppState()
                dataManager.resetState()
            },
            onDismiss = {
                showSurvey = false
                prefillTestSurvey = false
            }
        )
    } else {
        Column(modifier = Modifier.fillMaxSize().systemBarsPadding()) {
            if (missingPermissions.isNotEmpty()) {
                MissingPermissionsBanner(
                    missing = missingPermissions,
                    onGrant = { activity.grantMissingPermissions() }
                )
            }
            TabRow(
                selectedTabIndex = selectedTabIndex,
                modifier = Modifier.height(72.dp),
                containerColor = MaterialTheme.colorScheme.surfaceVariant,
                contentColor = MaterialTheme.colorScheme.primary
            ) {
                tabs.forEachIndexed { index, title ->
                    Tab(
                        selected = selectedTabIndex == index,
                        onClick = { selectedTabIndex = index },
                        text = {
                            Text(
                                text = title,
                                fontSize = 18.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    )
                }
            }

            when (selectedTabIndex) {
                0 -> {
                    if (!calibrationState.isReadyForTour) {
                        CalibrationScreen(
                            calibrationState = calibrationState,
                            features = features,
                            hrValue = bleHeartRate,
                            bleState = bleConnectionState,
                            restingHrBpm = analyzer.currentRestingHr,
                            isSpeaking = isSpeakingNow,
                            onStartCalibration = { analyzer.startCalibration(bleHeartRate) },
                            onResetCalibration = { analyzer.resetCalibration() }
                        )
                    } else {
                        TourScreen(
                            tourManager = tourManager,
                            location = location,
                            isManualGpsMode = isManualGpsMode,
                            manualLat = manualLat,
                            manualLon = manualLon,
                            calibrationState = calibrationState,
                            onResetCalibration = { analyzer.resetCalibration() },
                            onOpenSurvey = {
                                prefillTestSurvey = false
                                showSurvey = true
                            }
                        )
                    }
                }
                1 -> GaitApp(
                    features = features,
                    stepIntervals = stepIntervals,
                    analyzer = analyzer,
                    bleManager = bleManager,
                    ambientScanManager = ambientScanManager,
                    voiceManager = voiceManager,
                    locationSensorManager = locationSensorManager,
                    tourManager = tourManager,
                    isManualGpsMode = isManualGpsMode,
                    manualLat = manualLat,
                    manualLon = manualLon,
                    location = location,
                    serverUrl = serverUrl,
                    calibrationState = calibrationState,
                    speechDuty10s = speechDutyNow,
                    pilotRunTag = pilotRunTag,
                    onPilotRunTagChange = { pilotRunTag = it },
                    onServerUrlChange = {
                        serverUrl = it
                        sharedPreferences.edit().putString("server_url", it).apply()
                    },
                    onUploadClicked = {
                        coroutineScope.launch {
                            val success = dataManager.uploadLatestFile(serverUrl)
                            Toast.makeText(context, if (success) "Upload successful" else "Upload failed", Toast.LENGTH_SHORT).show()
                        }
                    },
                    onSaveToDownloadsClicked = {
                        coroutineScope.launch {
                            val success = dataManager.saveLatestToDownloads()
                            Toast.makeText(
                                context,
                                if (success) "Saved to Downloads/${DownloadsExporter.SUBFOLDER}" else "Save failed",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    },
                    onOpenSurvey = {
                        prefillTestSurvey = false
                        showSurvey = true
                    },
                    onOpenPrefilledTestSurvey = {
                        prefillTestSurvey = true
                        showSurvey = true
                    }
                )
            }
        }
    }
}

@Composable
fun MissingPermissionsBanner(
    missing: List<PermissionIssue>,
    onGrant: () -> Unit
) {
    val anyPermanentlyDenied = missing.any { it.permanentlyDenied }
    Surface(
        color = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
            Text(
                text = "Missing permissions (${missing.size})",
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = if (anyPermanentlyDenied) {
                    "These permissions were denied. Enable them in Settings for the app to work:"
                } else {
                    "These permissions are needed for the tour, sensors and Bluetooth to work:"
                },
                fontSize = 13.sp
            )
            missing.forEach { issue ->
                Text(
                    text = if (issue.permanentlyDenied) {
                        "• ${issue.label} (enable in Settings)"
                    } else {
                        "• ${issue.label}"
                    },
                    fontSize = 13.sp
                )
            }
            Button(
                onClick = onGrant,
                modifier = Modifier.padding(top = 8.dp)
            ) {
                Text(if (anyPermanentlyDenied) "Open Settings" else "Grant permissions")
            }
        }
    }
}
