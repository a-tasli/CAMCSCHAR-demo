package org.example

import android.content.Context
import android.content.ContextWrapper
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.Test
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ExperimentDataManagerBackupTest {

    private class FakeStorageContext(
        private val internalDir: File,
        private val externalDir: File
    ) : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = internalDir
        override fun getExternalFilesDir(type: String?): File = externalDir
    }

    private suspend fun recordOneTick(manager: ExperimentDataManager, poi: String, scriptLine: Int) {
        manager.recordData(
            hr = 100,
            hrv = 20.0,
            stepVariance = 10.0,
            isSpeaking = false,
            lat = 40.892,
            lon = 29.377,
            poi = poi,
            loadLevel = "Low",
            combinedLoadIndex = 10.0,
            physicalStrain = 15.0,
            mentalHr = 0.0,
            isAutoMode = true,
            isDetailed = true,
            isLargeImageMode = false,
            scriptLine = scriptLine,
            ttsSpeed = 1.0f,
            interLineDelayMs = 300L,
            isCheckpointActive = false,
            presentationMode = "audio_first"
        )
    }

    @Test
    fun backsUpBufferedDataToInternalMemoryBeforeWipingOnStartAndReset() = runBlocking {
        val rootDir = createTempDirectory("exp_backup_test").toFile()
        val internalDir = File(rootDir, "internal").apply { mkdirs() }
        val externalDir = File(rootDir, "external").apply { mkdirs() }
        try {
            val ctx = FakeStorageContext(internalDir, externalDir)
            val manager = ExperimentDataManager(ctx)
            val backupDir = File(internalDir, ExperimentDataManager.INTERNAL_BACKUP_SUBFOLDER)

            // First startRecording() with empty buffer should not create a backup file
            manager.startRecording()
            assertTrue(backupDir.listFiles().isNullOrEmpty(), "Empty buffer must not emit backup files")

            // Record two distinct ticks and stop recording (simulating mid-tour stop/dismiss)
            recordOneTick(manager, poi = "amphitheatre", scriptLine = 1)
            recordOneTick(manager, poi = "amphitheatre", scriptLine = 2)
            manager.stopRecording()

            // Calling startRecording() again wipes the in-memory buffer, so it MUST back it up first
            manager.startRecording()
            val afterRestartBackups = backupDir.listFiles()?.sortedBy { it.name }.orEmpty()
            assertEquals(1, afterRestartBackups.size, "Expected 1 internal backup before startRecording() wipe")
            assertTrue(afterRestartBackups[0].name.startsWith("experiment_backup_before_start_"))
            val savedFirst = JSONArray(afterRestartBackups[0].readText())
            assertEquals(2, savedFirst.length(), "Backup must preserve all buffered ticks")
            assertEquals("amphitheatre", savedFirst.getJSONObject(0).getString("poi"))
            assertEquals(2, savedFirst.getJSONObject(1).getInt("script_line"))

            // Record a new tick, then resetState() — must write a second distinct backup without overwriting
            recordOneTick(manager, poi = "lake_memorial", scriptLine = 1)
            manager.resetState()
            val afterResetBackups = backupDir.listFiles()?.sortedBy { it.name }.orEmpty()
            assertEquals(2, afterResetBackups.size, "Expected a second non-overwriting backup before resetState() wipe")
            val resetBackup = afterResetBackups.first { it.name.startsWith("experiment_backup_before_reset_") }
            val savedSecond = JSONArray(resetBackup.readText())
            assertEquals(1, savedSecond.length())
            assertEquals("lake_memorial", savedSecond.getJSONObject(0).getString("poi"))

            // A subsequent resetState() on an already-empty buffer must not create a third file
            manager.resetState()
            assertEquals(2, backupDir.listFiles()?.size ?: 0)
        } finally {
            rootDir.deleteRecursively()
        }
    }
}
