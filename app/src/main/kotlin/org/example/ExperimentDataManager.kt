package org.example

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.Objects

/**
 * Scoped-storage-compliant exporter writing JSON files into public `Downloads/CAMCSCHAR/`
 * without ever overwriting existing files (zero storage permissions needed on Android 10–15 / API 29+).
 */
object DownloadsExporter {
    private const val TAG = "DownloadsExporter"
    const val SUBFOLDER = "CAMCSCHAR"

    fun saveJsonToDownloads(context: Context, filename: String, content: String): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = context.contentResolver
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, filename)
                    put(MediaStore.Downloads.MIME_TYPE, "application/json")
                    put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/$SUBFOLDER")
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: return false
                try {
                    resolver.openOutputStream(uri)?.use { stream ->
                        stream.write(content.toByteArray(Charsets.UTF_8))
                        stream.flush()
                    } ?: run {
                        resolver.delete(uri, null, null)
                        return false
                    }
                    val doneValues = ContentValues().apply {
                        put(MediaStore.Downloads.IS_PENDING, 0)
                    }
                    resolver.update(uri, doneValues, null, null)
                    Log.d(TAG, "Saved via MediaStore to Downloads/$SUBFOLDER/$filename ($uri)")
                    true
                } catch (e: Exception) {
                    resolver.delete(uri, null, null)
                    throw e
                }
            } else {
                @Suppress("DEPRECATION")
                val baseDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                val targetDir = File(baseDir, SUBFOLDER).apply { if (!exists()) mkdirs() }
                val destFile = uniqueNonOverwritingFile(targetDir, filename)
                FileWriter(destFile, false).use { writer ->
                    writer.write(content)
                    writer.flush()
                }
                Log.d(TAG, "Saved legacy file to ${destFile.absolutePath}")
                true
            }
        } catch (e: Exception) {
            e.printStackTrace()
            Log.e(TAG, "Failed to save $filename to Downloads/$SUBFOLDER: ${e.message}")
            false
        }
    }

    internal fun uniqueNonOverwritingFile(dir: File, filename: String): File {
        var candidate = File(dir, filename)
        if (!candidate.exists()) return candidate
        val dot = filename.lastIndexOf('.')
        val stem = if (dot > 0) filename.substring(0, dot) else filename
        val ext = if (dot > 0) filename.substring(dot) else ""
        var counter = 1
        while (candidate.exists()) {
            candidate = File(dir, "${stem}_${counter}${ext}")
            counter++
        }
        return candidate
    }
}

class ExperimentDataManager(
    private val context: Context,
    private val internalBackupDirProvider: () -> File = { File(context.filesDir, INTERNAL_BACKUP_SUBFOLDER) }
) {
    companion object {
        const val INTERNAL_BACKUP_SUBFOLDER = "experiment_backups"
    }

    private val bufferLock = Any()
    private var dataArray = JSONArray()
    private var lastRecordedStateHash: Int = 0
    private var lastRecordTime: Long = 0

    private val dateFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSZ", Locale.US)
    private var currentFile: File? = null
    private var currentNdjsonFile: File? = null
    private var ndjsonWriter: BufferedWriter? = null
    @Volatile
    var isRecording = false
        private set

    /**
     * Persists any buffered telemetry in [dataArray] to app-private internal memory
     * (`filesDir/experiment_backups/`) using a unique non-overwriting filename before
     * the in-memory buffer is wiped, guaranteeing no recorded ticks are lost.
     */
    internal fun backupBufferToInternalStorage(reason: String): File? {
        val snapshot: String
        val count: Int
        synchronized(bufferLock) {
            count = dataArray.length()
            if (count == 0) return null
            snapshot = dataArray.toString(2)
        }
        return try {
            val backupDir = internalBackupDirProvider().apply { if (!exists()) mkdirs() }
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
            val backupFile = DownloadsExporter.uniqueNonOverwritingFile(
                backupDir,
                "experiment_backup_${reason}_${stamp}.json"
            )
            FileWriter(backupFile, false).use { writer ->
                writer.write(snapshot)
                writer.flush()
            }
            Log.d("ExperimentDataManager", "Backed up $count buffered ticks to internal storage: ${backupFile.absolutePath}")
            backupFile
        } catch (e: Exception) {
            e.printStackTrace()
            Log.e("ExperimentDataManager", "Failed to back up buffer ($reason) to internal storage: ${e.message}")
            null
        }
    }

    fun startRecording() {
        if (isRecording) return
        closeNdjsonWriter()
        backupBufferToInternalStorage("before_start")
        synchronized(bufferLock) {
            dataArray = JSONArray()
            lastRecordedStateHash = 0
            lastRecordTime = 0
        }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val baseDir = context.getExternalFilesDir(null)
        currentFile = File(baseDir, "experiment_${stamp}.json")
        currentNdjsonFile = File(baseDir, "experiment_${stamp}.ndjson")
        ndjsonWriter = try {
            currentNdjsonFile?.let { BufferedWriter(FileWriter(it, true)) }
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
        isRecording = true
        Log.d("ExperimentDataManager", "Started O(1) append recording to ${currentNdjsonFile?.absolutePath}")
    }

    fun stopRecording() {
        if (!isRecording) return
        closeNdjsonWriter()
        saveFinalJsonFile()
        isRecording = false
        Log.d("ExperimentDataManager", "Stopped recording; wrote ${currentFile?.absolutePath}")
    }

    suspend fun recordData(
        hr: Int?,
        hrv: Double, // Using rmssd
        stepVariance: Double,
        isSpeaking: Boolean,
        lat: Double?,
        lon: Double?,
        poi: String,
        loadLevel: String,
        combinedLoadIndex: Double?,
        physicalStrain: Double,
        mentalHr: Double,
        isAutoMode: Boolean,
        isDetailed: Boolean,
        isLargeImageMode: Boolean,
        scriptLine: Int,
        // v2 audio-first pivot fields (pipeline-spec.md §8)
        ttsSpeed: Float,
        interLineDelayMs: Long,
        isCheckpointActive: Boolean,
        presentationMode: String,
        // v3 IRB-safe ambient covariates (aggregate scalars only, zero PII)
        ambientContext: AmbientContextSnapshot? = null,
        // Statistical baseline-normalized + EWMA telemetry (design-choices.md)
        hrrFraction: Double = 0.0,
        stepTimeMs: Double = 0.0,
        strideTimeMs: Double = 0.0,
        cadenceSpm: Double = 0.0,
        isWalking: Boolean = false,
        stepCvPct: Double = 0.0,
        gaitZScore: Double = 0.0,
        voiceZScore: Double = 0.0,
        strainReserveBonus: Double = 0.0,
        cusumScore: Double = 0.0,
        baselineCalibrated: Boolean = false,
        baselineStepCvPct: Double = 1.5,
        baselineSigmaStepCvPct: Double = 0.5,
        restingHrBpm: Double = 70.0,
        activeScriptPoi: String = "guide",
        pilotRunTag: String = "study",
        // Tier 1 raw replay primitives (zero PII, ~250 KB/tour)
        sessionPhase: String = "tour",
        recentStepTimestampsNs: List<Long> = emptyList(),
        recentRawRrIntervalsMs: List<Int> = emptyList(),
        vadWindowStats: VadWindowStats? = null,
        gpsAccuracyMeters: Float? = null,
        gpsProvider: String? = null,
        gpsSpeedMps: Float? = null,
        gpsAltitudeMeters: Double? = null
    ) = withContext(Dispatchers.IO) {
        if (!isRecording) return@withContext

        val currentTime = System.currentTimeMillis()

        // Hash discrete state parameters to detect structural/mode changes (excluding continuous
        // combinedLoadIndex so periodic 1 Hz sampling stays true periodic).
        val stateHash = Objects.hash(
            sessionPhase, poi, activeScriptPoi, loadLevel, isAutoMode, isDetailed, isLargeImageMode,
            isSpeaking, scriptLine, ttsSpeed, interLineDelayMs, isCheckpointActive, presentationMode,
            baselineCalibrated, pilotRunTag,
            ambientContext?.isAmbientSensingEnabled, ambientContext?.envBusynessTier,
            ambientContext?.bleRecallProbe?.probeTimestampMs
        )

        val isStateChange = stateHash != lastRecordedStateHash
        val isPeriodic = currentTime - lastRecordTime >= 1000

        if (isStateChange || isPeriodic) {
            val obj = JSONObject().apply {
                put("timestamp", dateFormat.format(Date(currentTime)))
                put("session_phase", sessionPhase)
                put("hr", hr ?: JSONObject.NULL)
                put("hrv_rmssd", hrv)
                put("step_variance", stepVariance)
                putFiniteDouble("hrr_fraction", hrrFraction)
                putFiniteDouble("resting_hr_bpm", restingHrBpm)
                putFiniteDouble("step_time_ms", stepTimeMs)
                putFiniteDouble("stride_time_ms", strideTimeMs)
                putFiniteDouble("cadence_spm", cadenceSpm)
                put("is_walking", isWalking)
                putFiniteDouble("step_cv_pct", stepCvPct)
                putFiniteDouble("gait_z_score", gaitZScore)
                putFiniteDouble("voice_z_score", voiceZScore)
                putFiniteDouble("strain_reserve_bonus", strainReserveBonus)
                putFiniteDouble("cusum_score", cusumScore)
                put("baseline_calibrated", baselineCalibrated)
                putFiniteDouble("baseline_step_cv_pct", baselineStepCvPct)
                putFiniteDouble("baseline_sigma_step_cv_pct", baselineSigmaStepCvPct)
                put("pilot_run_tag", pilotRunTag)
                put("is_speaking", isSpeaking)
                put("lat", lat ?: JSONObject.NULL)
                put("lon", lon ?: JSONObject.NULL)
                putFiniteDouble("gps_accuracy_m", gpsAccuracyMeters?.toDouble())
                put("gps_provider", gpsProvider ?: JSONObject.NULL)
                putFiniteDouble("gps_speed_mps", gpsSpeedMps?.toDouble())
                putFiniteDouble("gps_altitude_m", gpsAltitudeMeters)
                put("poi", poi)
                put("active_script_poi", activeScriptPoi)
                put("load_level", loadLevel)
                put("combined_load_index", combinedLoadIndex ?: JSONObject.NULL)
                put("physical_strain_score", physicalStrain)
                put("mental_hr_bpm", mentalHr)
                put("is_auto_mode", isAutoMode)
                put("is_detailed_script", isDetailed)
                put("is_large_image_mode", isLargeImageMode)
                put("script_line", scriptLine)
                put("tts_speed", ttsSpeed)
                put("inter_line_delay_ms", interLineDelayMs)
                put("is_checkpoint_active", isCheckpointActive)
                put("presentation_mode", presentationMode)
                put("step_timestamps_ns", JSONArray().apply { recentStepTimestampsNs.forEach { put(it) } })
                put("rr_intervals_ms", JSONArray().apply { recentRawRrIntervalsMs.forEach { put(it) } })
                put("vad_speech_chunks_1s", vadWindowStats?.speechChunks ?: JSONObject.NULL)
                put("vad_total_chunks_1s", vadWindowStats?.totalChunks ?: JSONObject.NULL)
                putFiniteDouble("vad_prob_mean_1s", vadWindowStats?.meanProb)
                putFiniteDouble("vad_prob_max_1s", vadWindowStats?.maxProb)
                putAmbientFields(ambientContext)
                put("trigger", if (isStateChange) "event" else "periodic")
            }

            synchronized(bufferLock) {
                dataArray.put(obj)
                lastRecordedStateHash = stateHash
                lastRecordTime = currentTime
            }

            // O(1) incremental append to NDJSON for crash safety without full-file rewrites
            appendLineToNdjson(obj)
        }
    }

    private fun appendLineToNdjson(obj: JSONObject) {
        try {
            val writer = ndjsonWriter ?: currentNdjsonFile?.let {
                BufferedWriter(FileWriter(it, true)).also { w -> ndjsonWriter = w }
            }
            writer?.apply {
                write(obj.toString())
                newLine()
                flush()
            }
        } catch (e: Exception) {
            e.printStackTrace()
            Log.e("ExperimentDataManager", "Error appending NDJSON tick: ${e.message}")
        }
    }

    private fun closeNdjsonWriter() {
        try {
            ndjsonWriter?.flush()
            ndjsonWriter?.close()
        } catch (e: Exception) {
            e.printStackTrace()
        } finally {
            ndjsonWriter = null
        }
    }

    private fun JSONObject.putFiniteDouble(key: String, value: Double?) {
        if (value == null || !value.isFinite()) {
            put(key, JSONObject.NULL)
        } else {
            put(key, value)
        }
    }

    private fun JSONObject.putAmbientFields(ctx: AmbientContextSnapshot?) {
        if (ctx == null) return
        val enabled = ctx.isAmbientSensingEnabled
        put("ambient_sensing_enabled", enabled)
        put("env_enclosure_hint", ctx.envEnclosureHint)
        put("env_busyness_tier", ctx.envBusynessTier)

        // BLE aggregate covariates (zero MACs / zero device names / zero payload bytes)
        put("ble_filter_mode", ctx.bleFilterMode)
        put("ble_filter_count", ctx.bleFilterCount)
        put("ble_total_count", if (enabled) ctx.bleTotalCount else JSONObject.NULL)
        put("ble_near_count", if (enabled) ctx.bleNearCount else JSONObject.NULL)
        put("ble_mid_count", if (enabled) ctx.bleMidCount else JSONObject.NULL)
        put("ble_far_count", if (enabled) ctx.bleFarCount else JSONObject.NULL)
        putFiniteDouble("ble_mean_rssi", if (enabled) ctx.bleMeanRssi else null)
        put("ble_max_rssi", if (enabled) (ctx.bleMaxRssi ?: JSONObject.NULL) else JSONObject.NULL)
        putFiniteDouble("ble_turnover_rate", if (enabled) ctx.bleTurnoverRate else null)
        put("ble_persistent_count", if (enabled) ctx.blePersistentCount else JSONObject.NULL)
        putFiniteDouble("ble_packet_rate_hz", if (enabled) ctx.blePacketRateHz else null)
        put("ble_phone_ecosystem_count", if (enabled) ctx.blePhoneEcosystemCount else JSONObject.NULL)
        put("ble_audio_wearable_count", if (enabled) ctx.bleAudioWearableCount else JSONObject.NULL)
        put("ble_tracker_beacon_count", if (enabled) ctx.bleTrackerBeaconCount else JSONObject.NULL)
        put("ble_chipset_other_count", if (enabled) ctx.bleChipsetOtherCount else JSONObject.NULL)

        // BLE screen-on recall probe summary
        put("ble_probe_total_count", ctx.bleRecallProbe?.probeTotalCount ?: JSONObject.NULL)
        put("ble_probe_matched_count", ctx.bleRecallProbe?.probeMatchedCount ?: JSONObject.NULL)
        putFiniteDouble("ble_probe_coverage_ratio", ctx.bleRecallProbe?.probeCoverageRatio)

        // Wi-Fi AP aggregate covariates (100% SSID-blind, zero BSSIDs)
        put("wifi_ap_count", if (enabled) (ctx.wifiApCount ?: JSONObject.NULL) else JSONObject.NULL)
        put("wifi_strong_ap_count", if (enabled) (ctx.wifiStrongApCount ?: JSONObject.NULL) else JSONObject.NULL)
        putFiniteDouble("wifi_5ghz_ratio", if (enabled) ctx.wifi5GhzRatio else null)
        putFiniteDouble("wifi_mean_rssi", if (enabled) ctx.wifiMeanRssi else null)
        putFiniteDouble("wifi_rssi_std", if (enabled) ctx.wifiRssiStd else null)
        putFiniteDouble("wifi_rssi_delta_abs_mean", if (enabled) ctx.wifiRssiDeltaAbsMean else null)
        put("wifi_laa_bssid_count", if (enabled) (ctx.wifiLaaBssidCount ?: JSONObject.NULL) else JSONObject.NULL)
        put("wifi_transient_ap_count", if (enabled) (ctx.wifiTransientApCount ?: JSONObject.NULL) else JSONObject.NULL)
        put("wifi_rtt_ap_count", if (enabled) (ctx.wifiRttApCount ?: JSONObject.NULL) else JSONObject.NULL)
        put("wifi_scan_age_ms", if (enabled) (ctx.wifiScanAgeMs ?: JSONObject.NULL) else JSONObject.NULL)

        // Acoustic non-speech covariates (RAM-only scalars)
        putFiniteDouble("ambient_noise_dbfs", ctx.ambientNoiseDbfs)
        putFiniteDouble("ambient_noise_peak_dbfs", ctx.ambientNoisePeakDbfs)
        putFiniteDouble("ambient_midband_ratio", ctx.ambientMidbandRatio)
        putFiniteDouble("speech_duty_cycle_10s", ctx.speechDutyCycle10s?.toDouble())
    }

    private fun saveFinalJsonFile() {
        try {
            val serialized = synchronized(bufferLock) { dataArray.toString(2) }
            currentFile?.let { file ->
                FileWriter(file, false).use { writer ->
                    writer.write(serialized)
                    writer.flush()
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
            Log.e("ExperimentDataManager", "Error saving final JSON data: ${e.message}")
        }
    }

    private fun readNdjsonAsArray(file: File): JSONArray {
        val arr = JSONArray()
        file.forEachLine { line ->
            val trimmed = line.trim()
            if (trimmed.isNotEmpty()) {
                try {
                    arr.put(JSONObject(trimmed))
                } catch (_: Exception) {
                    // Ignore partial trailing line in case of abrupt process kill
                }
            }
        }
        return arr
    }

    fun getRecordedDataArray(): JSONArray {
        synchronized(bufferLock) {
            if (dataArray.length() > 0) return dataArray
        }
        val appDir = context.getExternalFilesDir(null)
        val fileToRead = currentFile?.takeIf { it.exists() }
            ?: appDir?.listFiles { file ->
                file.name.startsWith("experiment_") && (file.name.endsWith(".json") || file.name.endsWith(".ndjson"))
            }?.maxByOrNull { it.lastModified() }

        if (fileToRead != null && fileToRead.exists()) {
            try {
                if (fileToRead.name.endsWith(".ndjson")) {
                    return readNdjsonAsArray(fileToRead)
                }
                val content = fileToRead.readText()
                val parsed = org.json.JSONTokener(content).nextValue()
                if (parsed is JSONArray) return parsed
                if (parsed is JSONObject) {
                    if (parsed.has("experiment_data")) return parsed.getJSONArray("experiment_data")
                    if (parsed.has("sensor_data")) return parsed.getJSONArray("sensor_data")
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
        return JSONArray()
    }

    fun updateWithUnifiedData(unifiedJsonString: String) {
        try {
            currentFile?.let {
                FileWriter(it, false).use { writer ->
                    writer.write(unifiedJsonString)
                    writer.flush()
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
            Log.e("ExperimentDataManager", "Error updating file with unified data: ${e.message}")
        }
    }

    private fun resolveLatestJsonFileForExport(): File? {
        val hasBufferedData = synchronized(bufferLock) { dataArray.length() > 0 }
        if (isRecording && hasBufferedData) {
            saveFinalJsonFile()
        }
        val direct = currentFile?.takeIf { it.exists() }
        if (direct != null) return direct

        val appDir = context.getExternalFilesDir(null) ?: return null
        val jsonFiles = appDir.listFiles { file ->
            file.name.startsWith("experiment_") && file.name.endsWith(".json")
        }
        val newestJson = jsonFiles?.maxByOrNull { it.lastModified() }
        if (newestJson != null) return newestJson

        // Crash recovery: materialize latest .ndjson into .json if needed
        val newestNdjson = appDir.listFiles { file ->
            file.name.startsWith("experiment_") && file.name.endsWith(".ndjson")
        }?.maxByOrNull { it.lastModified() } ?: return null

        val recovered = readNdjsonAsArray(newestNdjson)
        val target = File(appDir, newestNdjson.name.removeSuffix(".ndjson") + ".json")
        FileWriter(target, false).use { it.write(recovered.toString(2)) }
        return target
    }

    suspend fun uploadLatestFile(urlStr: String): Boolean = withContext(Dispatchers.IO) {
        val fileToUpload = resolveLatestJsonFileForExport() ?: return@withContext false
        try {
            val fileContent = fileToUpload.readText()
            val result = NetworkUploader.postJson(urlStr, fileContent)
            return@withContext result.success
        } catch (e: Exception) {
            e.printStackTrace()
            Log.e("ExperimentDataManager", "Upload failed: ${e.message}")
            return@withContext false
        }
    }

    suspend fun saveLatestToDownloads(): Boolean = withContext(Dispatchers.IO) {
        val fileToSave = resolveLatestJsonFileForExport() ?: return@withContext false
        try {
            val content = fileToSave.readText()
            return@withContext DownloadsExporter.saveJsonToDownloads(context, fileToSave.name, content)
        } catch (e: Exception) {
            e.printStackTrace()
            Log.e("ExperimentDataManager", "Save to downloads failed: ${e.message}")
            return@withContext false
        }
    }

    fun resetState() {
        closeNdjsonWriter()
        backupBufferToInternalStorage("before_reset")
        isRecording = false
        synchronized(bufferLock) {
            dataArray = JSONArray()
            lastRecordedStateHash = 0
            lastRecordTime = 0
        }
        currentFile = null
        currentNdjsonFile = null
    }
}
