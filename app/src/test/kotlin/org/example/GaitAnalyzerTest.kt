package org.example

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class GaitAnalyzerTest {

    private fun feedStepsAtInterval(
        analyzer: GaitAnalyzer,
        nowNanos: Long,
        count: Int,
        intervalsMs: List<Long>
    ): Long {
        var t = nowNanos
        for (i in 0 until count) {
            val stepMs = intervalsMs[i % intervalsMs.size]
            t += stepMs * 1_000_000L
            analyzer.addStep(t)
        }
        return t
    }

    @Test
    fun testGaitAnalysisWithSimulatedWalking() {
        val analyzer = GaitAnalyzer()

        val startNanos = System.nanoTime()
        val stepIntervalMs = 500L

        for (i in 0 until 6) {
            val currentNanos = startNanos + (i * stepIntervalMs * 1_000_000L)
            analyzer.addStep(currentNanos)
        }

        val features = analyzer.analyze(70)

        assertNotNull(features, "Analysis should return features")
        assertTrue(features.stepTime in 499.0..501.0, "Step time should be ~500ms, got ${features.stepTime}")
        assertTrue(features.strideTime in 998.0..1002.0, "Stride time should be ~1000ms, got ${features.strideTime}")
        assertEquals("Low", features.loadLevel, "Calm regular walking at resting HR should remain Low")
    }

    @Test
    fun testStrideTimeCancelsUnilateralLeftRightAsymmetry() {
        val analyzer = GaitAnalyzer()
        analyzer.bypassCalibrationWithNorms(seatedHrBpm = 70)
        var t = 50_000_000_000L

        // Alternating 460ms / 540ms steps = 8% step-time asymmetry (typical unilateral handheld/pocket bias),
        // but same-foot stride time t[i] - t[i-2] is a rock-steady 1000ms (0% stride-time CV).
        repeat(10) {
            t = feedStepsAtInterval(analyzer, t, 2, listOf(460L, 540L))
            analyzer.analyze(currentHr = 75, isSpeaking = false, speechDutyCycle = 0f, nowNanos = t)
        }
        val feat = analyzer.analyze(currentHr = 75, isSpeaking = false, speechDutyCycle = 0f, nowNanos = t)!!
        assertTrue(feat.strideTime in 999.0..1001.0, "Expected 1000ms stride time, got ${feat.strideTime}")
        assertEquals(0.0, feat.stepCvPercent, 1e-6, "Periodic L/R asymmetry must cancel to 0% stride CV")
        assertEquals(0.0, feat.gaitZScore, 1e-6)
        assertEquals("Low", feat.loadLevel)
    }

    @Test
    fun testRestingHrLocksOnBeginCalibrationWithoutDriftAndResetsForNextParticipant() {
        val analyzer = GaitAnalyzer(restingHrSeed = 70.0)
        var t = 10_000_000_000L

        // Participant 1 seated baseline stabilizes at 82 bpm -> press Begin Calibration
        analyzer.startCalibration(seatedHrBpm = 82)
        assertEquals(82.0, analyzer.currentRestingHr, 1e-6)

        // Walk for 120 seconds at elevated HR (145 bpm), including a bogus PPG drop (18 bpm)
        repeat(120) { tick ->
            t = feedStepsAtInterval(analyzer, t, 2, listOf(500L))
            val hr = if (tick == 40) 18 else 145
            analyzer.analyze(currentHr = hr, isSpeaking = false, speechDutyCycle = 0f, nowNanos = t)
        }
        assertEquals(82.0, analyzer.currentRestingHr, 1e-6, "Locked restingHr must never drift during walking or PPG glitches")

        // Reset load controller on tour start must preserve locked restingHr and locked gait baseline
        analyzer.resetLoadController()
        assertEquals(82.0, analyzer.currentRestingHr, 1e-6)
        assertEquals(CalibrationPhase.LOCKED, analyzer.calibrationState.value.phase)

        // Next participant wears sensor, sits calmly at 64 bpm, and presses Begin Calibration
        analyzer.startCalibration(seatedHrBpm = 64)
        assertEquals(64.0, analyzer.currentRestingHr, 1e-6, "Next participant must lock their own seated restingHr")
    }

    @Test
    fun testSustainedVoiceDutyEscalatesToMediumWithoutWindingUpToOverload() {
        val analyzer = GaitAnalyzer()
        analyzer.bypassCalibrationWithNorms(seatedHrBpm = 70)
        var t = 1_000_000_000_000L

        // Feed steady 500ms steps so gait departure is 0
        t = feedStepsAtInterval(analyzer, t, 6, listOf(500L))

        // Brief vocal transient (4% duty < 5% deadzone) while walking must NOT spike tier
        t = feedStepsAtInterval(analyzer, t, 2, listOf(500L))
        val transientOut = analyzer.analyze(currentHr = 70, isSpeaking = true, speechDutyCycle = 0.04f, nowNanos = t)
        assertNotNull(transientOut)
        assertEquals(0.0, transientOut.voiceZScore, 1e-6)
        assertEquals("Low", transientOut.loadLevel, "Brief <5% speech transient should stay Low")

        // Sustained ITU-T P.59 conversational speech (~28% raw duty without hangover) saturates zVoice=2.5
        // and settles cleanly at Medium without spiraling into High or Overload.
        var lastRes = requireNotNull(transientOut)
        repeat(60) {
            t = feedStepsAtInterval(analyzer, t, 2, listOf(500L))
            lastRes = analyzer.analyze(currentHr = 70, isSpeaking = true, speechDutyCycle = 0.28f, nowNanos = t)!!
            assertTrue(
                lastRes.loadLevel in listOf("Low", "Medium"),
                "Continuous speech alone must never spiral into ${lastRes.loadLevel}"
            )
        }
        assertEquals(2.5, lastRes.voiceZScore, 1e-6, "ITU-T P.59 ~28% conversational duty should saturate zVoice at 2.5")
        assertEquals("Medium", lastRes.loadLevel, "Sustained speech should converge smoothly to Medium")
    }

    @Test
    fun testStopBrakingTailDoesNotSpikeTo200AndRespectsFourSecondTimeout() {
        val analyzer = GaitAnalyzer()
        analyzer.bypassCalibrationWithNorms()
        var t = 200_000_000_000L

        // 1. Steady walking (~1000ms strides +/- 16ms -> ~1.6% stride CV)
        repeat(10) {
            t = feedStepsAtInterval(analyzer, t, 4, listOf(492L, 492L, 508L, 508L))
            analyzer.analyze(currentHr = null, isSpeaking = false, speechDutyCycle = 0f, nowNanos = t)
        }
        val walkFeat = analyzer.analyze(currentHr = null, isSpeaking = false, speechDutyCycle = 0f, nowNanos = t)!!
        assertTrue(walkFeat.isWalking)
        assertTrue((walkFeat.gaitLoadIndex ?: 0.0) <= 30.0, "Steady gait index should be ~0..25, got ${walkFeat.gaitLoadIndex}")

        // 2. Come to a sudden stop with slow deceleration tail steps (980ms, 1120ms -> 2100ms stride outlier)
        t += 980_000_000L
        analyzer.addStep(t)
        t += 1_120_000_000L
        analyzer.addStep(t)
        val brakingFeat = analyzer.analyze(currentHr = null, isSpeaking = false, speechDutyCycle = 0f, nowNanos = t)!!
        assertTrue((brakingFeat.gaitLoadIndex ?: 0.0) < 40.0, "Braking tail steps must not spike Gait to 200, got ${brakingFeat.gaitLoadIndex}")

        // 3. Standing idle: freshness > 1.5s drops gait departure to 0 immediately while isWalking remains true up to 4.0s
        val idle2s = analyzer.analyze(currentHr = null, isSpeaking = false, speechDutyCycle = 0f, nowNanos = t + 2_000_000_000L)!!
        assertTrue(idle2s.isWalking, "isWalking should remain true prior to 4s stop timeout")
        assertEquals(0.0, idle2s.gaitZScore, 1e-6)
        assertEquals(0.0, idle2s.gaitLoadIndex ?: -1.0, 1e-6)

        val idle39s = analyzer.analyze(currentHr = null, isSpeaking = false, speechDutyCycle = 0f, nowNanos = t + 3_900_000_000L)!!
        assertTrue(idle39s.isWalking, "isWalking should still be true at 3.9s < 4.0s")

        val stopped41s = analyzer.analyze(currentHr = null, isSpeaking = false, speechDutyCycle = 0f, nowNanos = t + 4_100_000_000L)!!
        assertFalse(stopped41s.isWalking, "isWalking must turn false after 4.0s stop timeout")
        assertEquals("Low", stopped41s.loadLevel)
    }

    @Test
    fun testBaselineCalibratorManualGateMadRobustnessAndReset() {
        val analyzer = GaitAnalyzer()
        var cal = analyzer.calibrationState.value
        assertEquals(CalibrationPhase.IDLE, cal.phase)
        assertFalse(cal.isReadyForTour, "TourScreen must stay gated before manual calibration")

        analyzer.startCalibration(seatedHrBpm = 70)
        assertEquals(CalibrationPhase.CALIBRATING, analyzer.calibrationState.value.phase)

        var t = 10_000_000_000L
        // Seed initial steps with ~1.5% stride-time CV (alternating 984ms / 1016ms strides)
        t = feedStepsAtInterval(analyzer, t, 8, listOf(492L, 492L, 508L, 508L))

        // Speech ticks must not count toward calm walking calibration
        t += 500_000_000L
        analyzer.addStep(t)
        analyzer.analyze(70, isSpeaking = true, speechDutyCycle = 0.25f, nowNanos = t)
        assertEquals(0, analyzer.calibrationState.value.collectedTicks, "Speaking ticks must be ignored during calibration")

        // Collect 60 valid calm walking ticks, with 2 transient outlier ticks injected mid-walk
        for (tick in 0 until 60) {
            val steps = if (tick in 20..21) listOf(420L, 420L, 580L, 580L) else listOf(492L, 492L, 508L, 508L)
            t = feedStepsAtInterval(analyzer, t, 2, steps.subList((tick * 2) % 4, (tick * 2) % 4 + 2))
            val feat = analyzer.analyze(70, isSpeaking = false, speechDutyCycle = 0f, nowNanos = t)
            assertNotNull(feat)
        }

        cal = analyzer.calibrationState.value
        assertEquals(CalibrationPhase.LOCKED, cal.phase)
        assertTrue(cal.isReadyForTour, "TourScreen should unlock once 60 ticks finish")
        assertTrue(cal.stepCvPct in 1.0..2.2, "Median stride CV should resist transient outliers, got ${cal.stepCvPct}")
        assertTrue(cal.sigmaStepCvPct >= analyzer.config.sigmaStepCvFloor, "Variance floor must hold")

        analyzer.resetSession()
        cal = analyzer.calibrationState.value
        assertEquals(CalibrationPhase.IDLE, cal.phase)
        assertFalse(cal.isReadyForTour)
    }

    @Test
    fun testAcsmStrainHingeAndCombinedPhysicalCognitiveEscalation() {
        val analyzer = GaitAnalyzer(restingHrSeed = 65.0, participantAge = 25)
        analyzer.bypassCalibrationWithNorms(seatedHrBpm = 65)
        var t = 100_000_000_000L

        // Feed vigorous HR (~155 bpm -> HRR ~ (155-65)/(190.5-65) ~ 72% HRR >= 60% Vigorous)
        // for 40 ticks while walking with completely calm stride (CV ~ 1.5%) and zero speech.
        var lastFeat: GaitFeatures? = null
        repeat(40) { tick ->
            val pair = if (tick % 2 == 0) listOf(493L, 493L) else listOf(507L, 507L)
            t = feedStepsAtInterval(analyzer, t, 2, pair)
            lastFeat = analyzer.analyze(currentHr = 155, isSpeaking = false, speechDutyCycle = 0f, nowNanos = t)
        }

        val resolvedFeat = requireNotNull(lastFeat)
        assertEquals(0.0, resolvedFeat.cusumScore, 1e-6, "Aerobic exertion with calm stride must not accumulate cognitive EWMA")
        assertTrue(
            resolvedFeat.strainReserveBonus <= analyzer.config.maxStrainReserveBonus + 1e-6,
            "Reserve boost must respect structural cap"
        )
        assertEquals("Low", resolvedFeat.loadLevel, "Vigorous HR alone without gait/vocal departure stays Low (<2.0)")

        // Now add genuine stride-to-stride disruption (~4% stride CV) + speaking on top of vigorous HR
        var escalated = "Low"
        repeat(15) { tick ->
            val pair = if (tick % 2 == 0) listOf(480L, 480L) else listOf(520L, 520L)
            t = feedStepsAtInterval(analyzer, t, 2, pair)
            val f = analyzer.analyze(currentHr = 155, isSpeaking = true, speechDutyCycle = 0.25f, nowNanos = t)!!
            escalated = f.loadLevel
        }
        assertTrue(escalated in listOf("High", "Overload"), "High exertion + dual-task load should escalate, got $escalated")
    }

    @Test
    fun testCusumRejectsSingleGlitchEnforcesDownwardDwellAndIgnoresPaceChangesInMentalHr() {
        val analyzer = GaitAnalyzer(restingHrSeed = 65.0)
        analyzer.bypassCalibrationWithNorms(seatedHrBpm = 65)
        var t = 500_000_000_000L

        // Steady warm-up at HR 85 while walking
        repeat(10) { tick ->
            val pair = if (tick % 2 == 0) listOf(495L, 495L) else listOf(505L, 505L)
            t = feedStepsAtInterval(analyzer, t, 2, pair)
            analyzer.analyze(currentHr = 85, isSpeaking = false, speechDutyCycle = 0f, nowNanos = t)
        }

        // Single missed/outlier 1000ms step interval must NOT flip out of Low in 1 tick
        t += 1_000_000_000L
        analyzer.addStep(t)
        val spikeFeat = analyzer.analyze(currentHr = 85, isSpeaking = false, speechDutyCycle = 0f, nowNanos = t)!!
        assertEquals("Low", spikeFeat.loadLevel, "Single missed/noisy step must not spike load level")

        // Push up into High / Overload via simultaneous dual-task load (stride jitter + sustained speech),
        // then test downward dwell hysteresis and recovery
        repeat(20) { tick ->
            val pair = if (tick % 2 == 0) listOf(475L, 475L) else listOf(525L, 525L) // ~5% stride CV -> zGait = 3.0
            t = feedStepsAtInterval(analyzer, t, 2, pair)
            analyzer.analyze(currentHr = 85, isSpeaking = true, speechDutyCycle = 0.30f, nowNanos = t)
        }
        val peakLevel = analyzer.analyze(currentHr = 85, isSpeaking = true, speechDutyCycle = 0.30f, nowNanos = t)!!.loadLevel
        assertTrue(peakLevel in listOf("High", "Overload"), "Expected combined dual-task High/Overload, got $peakLevel")

        // First calm recovery tick must stay elevated due to EWMA + minDownDwellTicks hysteresis
        t = feedStepsAtInterval(analyzer, t, 2, listOf(495L, 495L))
        val firstCalmFeat = analyzer.analyze(currentHr = 85, isSpeaking = false, speechDutyCycle = 0f, nowNanos = t)!!
        assertEquals(peakLevel, firstCalmFeat.loadLevel, "First calm tick must not instantly drop tier")

        // Continuous walking slowdown (500ms -> 620ms = ~23 spm cadence drop while still walking!)
        // Must NOT trigger a stop recovery mute on mentalHrScore if HR is elevated above target
        var calmWalkFeat: GaitFeatures? = null
        repeat(12) { tick ->
            val pair = if (tick % 2 == 0) listOf(615L, 615L) else listOf(625L, 625L)
            t = feedStepsAtInterval(analyzer, t, 2, pair)
            calmWalkFeat = analyzer.analyze(currentHr = 120, isSpeaking = false, speechDutyCycle = 0f, nowNanos = t)
        }
        val slowWalkFeat = requireNotNull(calmWalkFeat)
        assertTrue(slowWalkFeat.isWalking)
        assertTrue(slowWalkFeat.mentalHrScore > 0.0, "Continuous walking slowdown should not zero mentalHrScore via false stop reset")

        // Sustained calm ticks past EWMA decay + dwell hysteresis must recover back to Low
        var recoveredFeat = slowWalkFeat
        repeat(35) { tick ->
            val pair = if (tick % 2 == 0) listOf(495L, 495L) else listOf(505L, 505L)
            t = feedStepsAtInterval(analyzer, t, 2, pair)
            recoveredFeat = analyzer.analyze(currentHr = 85, isSpeaking = false, speechDutyCycle = 0f, nowNanos = t)!!
        }
        assertEquals("Low", recoveredFeat.loadLevel, "Sustained calm walking must recover back to Low")

        // Actual walking -> stopped transition (>=4s gap without steps) DOES engage recovery mute
        t += 4_500_000_000L
        val stoppedFeat = analyzer.analyze(currentHr = 120, isSpeaking = false, speechDutyCycle = 0f, nowNanos = t)!!
        assertFalse(stoppedFeat.isWalking)
        assertEquals(0.0, stoppedFeat.mentalHrScore, 1e-6)
        assertEquals(0.0, stoppedFeat.gaitZScore, 1e-6, "Stopped state should keep gait departure neutral")
    }

    @Test
    fun testDrainRecentRawStepTimestampsAndRrIntervals() {
        val analyzer = GaitAnalyzer()
        analyzer.addStep(1_000_000_000L)
        analyzer.addStep(1_520_000_000L)
        analyzer.addRRIntervals(listOf(800, 810, 120)) // 120ms rejected by filter, still captured in raw log

        assertEquals(listOf(1_000_000_000L, 1_520_000_000L), analyzer.drainRecentStepTimestamps())
        assertTrue(analyzer.drainRecentStepTimestamps().isEmpty(), "Second drain should be empty")

        assertEquals(listOf(800, 810, 120), analyzer.drainRecentRawRrIntervals())
        assertTrue(analyzer.drainRecentRawRrIntervals().isEmpty(), "Second RR drain should be empty")

        val tmpDir = kotlin.io.path.createTempDirectory("downloads_test").toFile()
        try {
            val first = DownloadsExporter.uniqueNonOverwritingFile(tmpDir, "run.json")
            assertEquals("run.json", first.name)
            first.writeText("{}")
            val second = DownloadsExporter.uniqueNonOverwritingFile(tmpDir, "run.json")
            assertEquals("run_1.json", second.name)
            second.writeText("{}")
            val third = DownloadsExporter.uniqueNonOverwritingFile(tmpDir, "run.json")
            assertEquals("run_2.json", third.name)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun testNoisyBaselineWarningThresholds() {
        fun snap(cv: Double, sigma: Double, phase: CalibrationPhase = CalibrationPhase.LOCKED) =
            BaselineSnapshot(
                stepTimeMs = 500.0,
                stepCvPct = cv,
                sigmaStepCvPct = sigma,
                phase = phase,
                collectedTicks = 60,
                targetTicks = 60
            )

        // Clean locked calibrations (including Dec 14 Ada baseline & Alara runs) must not warn
        assertFalse(snap(2.13, 0.59).hasNoisyBaselineWarning)
        assertFalse(snap(3.44, 0.40).hasNoisyBaselineWarning)
        assertFalse(snap(4.50, 1.50).hasNoisyBaselineWarning, "Exact boundary values should not warn")

        // Exceeding CV0 > 4.5% or sigma > 1.5% on a locked calibration must warn
        assertTrue(snap(4.51, 0.50).hasNoisyBaselineWarning)
        assertTrue(snap(2.50, 1.51).hasNoisyBaselineWarning)
        assertTrue(snap(5.79, 2.13).hasNoisyBaselineWarning)

        // Non-locked phases must never show the locked noisy-baseline warning
        assertFalse(snap(6.0, 2.5, CalibrationPhase.IDLE).hasNoisyBaselineWarning)
        assertFalse(snap(6.0, 2.5, CalibrationPhase.CALIBRATING).hasNoisyBaselineWarning)
        assertFalse(snap(6.0, 2.5, CalibrationPhase.NORMATIVE_BYPASS).hasNoisyBaselineWarning)
    }
}
