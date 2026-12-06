package org.example

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class RetentionSurveyManager(
    private val context: Context,
    private val experimentDataManager: ExperimentDataManager? = null
) {

    data class SaveAndUploadResult(
        val saveSuccess: Boolean,
        val filePath: String,
        val uploadSuccess: Boolean,
        val uploadMessage: String
    )

    suspend fun saveAndUploadSurveyAndExperimentData(
        result: SurveyScoringResult,
        metadata: SurveyMetadata,
        answers: Map<Int, String>,
        serverUrl: String? = null
    ): SaveAndUploadResult = withContext(Dispatchers.IO) {
        try {
            val surveyObject = result.toJsonObject(metadata, answers)
            val safeParticipantId = metadata.participantId.replace(Regex("[^a-zA-Z0-9_-]"), "_")
            val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val appDir = context.getExternalFilesDir(null)

            // 1. Fetch recorded tour + calibration telemetry and combine with survey into one unified file
            val experimentData: JSONArray = experimentDataManager?.getRecordedDataArray() ?: JSONArray()
            val unifiedObject = JSONObject().apply {
                put("participant_id", metadata.participantId)
                put("condition", metadata.condition.label)
                put("date_time", metadata.dateTime)
                put("phase_order", metadata.phaseOrder)
                put("survey", surveyObject)
                put("experiment_data", experimentData)
            }
            val unifiedJsonString = unifiedObject.toString(2)

            // Save unified experiment file locally in app-private storage
            val unifiedFilename = "experiment_unified_${safeParticipantId}_${timestamp}.json"
            val unifiedFile = File(appDir, unifiedFilename)
            FileWriter(unifiedFile, false).use { writer ->
                writer.write(unifiedJsonString)
                writer.flush()
            }
            Log.d("RetentionSurveyManager", "Unified experiment file saved locally to: ${unifiedFile.absolutePath}")

            // Update experimentDataManager's file with unified data
            experimentDataManager?.updateWithUnifiedData(unifiedJsonString)

            // Save ONLY the unified file to public Downloads/CAMCSCHAR (MediaStore on Android 10+, no overwrite)
            val savedPublic = DownloadsExporter.saveJsonToDownloads(context, unifiedFilename, unifiedJsonString)
            if (!savedPublic) {
                Log.w("RetentionSurveyManager", "Could not export unified file to Downloads/${DownloadsExporter.SUBFOLDER}")
            }

            // 2. Perform JSON upload now that survey is complete
            var uploadSuccess = false
            var uploadMsg = "No server configured"
            if (!serverUrl.isNullOrBlank()) {
                val uploadResult = NetworkUploader.postJson(serverUrl, unifiedJsonString)
                uploadSuccess = uploadResult.success
                uploadMsg = uploadResult.message
            }

            return@withContext SaveAndUploadResult(
                saveSuccess = true,
                filePath = unifiedFile.absolutePath,
                uploadSuccess = uploadSuccess,
                uploadMessage = uploadMsg
            )
        } catch (e: Exception) {
            Log.e("RetentionSurveyManager", "Failed to save and upload survey and experiment data", e)
            return@withContext SaveAndUploadResult(
                saveSuccess = false,
                filePath = "",
                uploadSuccess = false,
                uploadMessage = e.message ?: "Unknown error"
            )
        }
    }

    suspend fun saveSurveyResult(
        result: SurveyScoringResult,
        metadata: SurveyMetadata,
        answers: Map<Int, String>,
        serverUrl: String? = null
    ): Pair<Boolean, String> {
        val res = saveAndUploadSurveyAndExperimentData(result, metadata, answers, serverUrl)
        return Pair(res.saveSuccess, res.filePath.ifEmpty { res.uploadMessage })
    }
}
