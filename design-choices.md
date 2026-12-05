# CAMCSCHAR — Statistical Pipeline Design Choices, Justifications, and Citations

**Date:** 2026-12-05 (updated from 2026-11-27 after researcher pilot audit)  
**Companion Files:** `pipeline-spec.md`, `scenario.md`, `app/src/main/kotlin/org/example/StatisticalLoadModel.kt`, `app/src/main/kotlin/org/example/GaitAnalyzer.kt`, `tools/analyze_pilot_calibration.py`  

This document records the engineering and methodological rationale—and supporting literature—for every modeling, sensing, calibration, and logging decision prior to the frozen `N = 30` field study.

---

## 1. Per-Participant Stride-Time CV Normalization for Handheld Carry (Instead of Step-Time or Raw ms Thresholds)

### Decision
- Replace `(avgStepTime − 500) / 200` and `(stepTimeVar − 20) / 50`—and subsequently alternate-foot step-time CV (`t[i] − t[i−1]`)—in [GaitAnalyzer.kt](app/src/main/kotlin/org/example/GaitAnalyzer.kt) with **same-foot Stride-Time Coefficient of Variation** computed from consecutive same-limb intervals **`t[i] − t[i−2]`** (plausible range `600–2400 ms`, filtered by relative-median inliers `0.65×median .. 1.45×median`): `strideCvPct = (strideTimeSD / avgStrideTime) × 100`, standardized against a frozen personal calm-walking baseline (`zGait = clamp((strideCvPct − baseline.stepCvPct) / baseline.sigmaStepCvPct, 0, 3.0)`).
- Derive `avgStepTime = avgStrideTime / 2.0` (`cadence = 60000 / avgStepTime`) to keep cadence and `mental_hr_bpm` consistent.
- Enforce healthy young-adult warm-start norms (`priorStepTimeMs = 500.0`, `priorStepCvPct = 1.5%`, `priorSigmaStepCvPct = 0.5%`) and a minimum dispersion floor (`sigmaStepCvFloor = 0.40%`), computed using outlier-robust **Median + scaled MAD (`1.4826 × MAD`)**.
- Use a **`4.0 s` walking timeout** (`stopTimeoutSec = 4.0`) paired with a **`1.5 s` step-freshness gate** (`stepFreshnessSec = 1.5`): once `> 1.5 s` elapses without a new step, `zGait` becomes **neutral (`0.0`)** immediately while awaiting the `4.0 s` stop timeout, and restarting after `>= 4.0 s` pause clears stale steps from the prior bout.

### Justification & Citations
1. **Why stride-time (`t[i] − t[i−2]`) instead of step-time (`t[i] − t[i−1]`) for handheld carry:** In our December 2026 researcher pilot runs (phone held in the hand), alternate-foot step-time CV averaged `5.0–8.0%` during calm flat walking—far above lab norms—and calibration dispersion swung 8× across repeated walks by the same researcher. Handheld carry places the IMU on one arm rather than the midline pelvis, coupling `TYPE_STEP_DETECTOR` events to unilateral arm swing and left/right impact asymmetry. Alternating short/long step detections (e.g., `460 ms / 540 ms`) inflate step-time CV to `~8%`, whereas same-foot stride-time (`t[i] − t[i−2] = 1000 ms`) **cancels systematic L/R asymmetry completely** and halves relative sensitivity to fixed sensor-hub timestamp jitter ($T_{\text{stride}} \approx 2\,T_{\text{step}}$).
2. **Normative stride-time CV & reliability literature:** Clinical and dual-task gait variability literature defines temporal variability predominantly over **stride time** (same-foot cycle), with healthy young-adult single-task stride-time CV typically centering around **1.0–2.5%** (`~1.5% ± 0.5%`; **Hausdorff, 2005**; **Hollman et al., 2010**, *Gait & Posture*, 32(1), 23–28). **Galna, Lord, & Rochester (2013)** (*Gait & Posture*, 37(4), 580–585) established that continuous walking bouts of ≥ 30–50 steps (15–25 strides) yield substantially higher CV reliability than fragmented bouts, and **Riva, Bisi, & Stagni (2014)** (*Gait & Posture*, 39(1), 392–398) demonstrated that IMU-derived linear variability estimates stabilize over extended continuous walks—motivating our continuous 60-second (~95–110 steps) pre-tour calm-walking calibration.
3. **Robust dispersion (`Median + MAD`) & variance floor:** Pre-walk setup anxiety or an occasional stutter step can inflate sample SD; Median + MAD resists isolated outliers, and `sigmaStepCvFloor = 0.40%` prevents hyper-steady walkers (`MAD → 0`) from triggering unbounded z-scores on minor steps.

---

## 2. Manual Seated-HR Lock & Pre-Tour Walking Calibration Gate (`CalibrationScreen.kt`)

### Decision
- Gate access to [TourScreen.kt](app/src/main/kotlin/org/example/TourScreen.kt) (`"Start Tour"`) behind [CalibrationScreen.kt](app/src/main/kotlin/org/example/CalibrationScreen.kt).
- **Seated `restingHr` lock:** While the participant sits quietly wearing the BLE HR armband, the researcher monitors live HR on `CalibrationScreen`. Once HR stabilizes at the seated resting baseline, the participant presses **"Begin Calibration (60 s Walk)"**, which **immediately locks the current physiologically valid HR (`30–220 bpm`) as `restingHr`** (also seeding `hrSmoothed` and `hrPredicted`) with **zero online drift** during walking. When the next participant takes the sensor and presses "Begin Calibration", `restingHr` resets and locks to their seated HR.
- The participant then completes `60` valid calm silent walking seconds (`isActivelyStepping && !isSpeaking`) holding the phone naturally to lock personal stride-time CV baselines (`LOCKED`).
- When the tour starts (`dataManager.startRecording()`), `analyzer.resetLoadController()` clears EWMA/hysteresis state without clearing locked baselines or `restingHr`, preventing pre-tour walking carryover on tick 0.

### Justification (Pilot Audit Finding)
- The previous adaptive resting-HR heuristic (`RESTING_HR_DROP_ALPHA = 0.15`, `RESTING_HR_RISE_ALPHA = 0.001`, seeded at `70 bpm`) had no literature justification and failed in both directions during the December 2026 pilot runs:
  1. Over a ~900 s (15 min) walk, $(1 - 0.001)^{900} = 0.406$, causing `restingHr` to drift upward by **+20 to +35 bpm** toward walking HR (collapsing Segment 3 `%HRR` even when raw HR climbed).
  2. Unguarded `RESTING_HR_DROP_ALPHA = 0.15` allowed a transient low PPG reading during setup to pull `restingHr` down to **~31 bpm**, artificially inflating `%HRR` throughout the subsequent run.
- Locking seated HR directly at calibration start eliminates both failure modes and requires no separate estimation heuristic.

---

## 3. Headphone-Only Continuous Silero VAD & ITU-T P.59 Duty-Cycle Scoring

### Decision
- Keep continuous headphone-only Silero VAD (`VoiceSensorManager.kt`, 32 ms chunks, no loudspeaker suppression or ducking).
- Score sustained **10-second rolling raw Silero VAD duty cycle (`speechDutyCycle10s`)** via:
  `zVoice = clamp((vocalDuty − 0.05) / 0.09, 0, 2.5)` (saturating at `27.5%` raw voiced frames).

### Justification & Citations
1. **Why the original `0.10 / 0.25` parameters were replaced:** The original values (`voiceDutyDeadzone = 0.10`, `voiceDutyScale = 0.25`) were ungrounded placeholders requiring **`72.5%` raw 32 ms voiced frames** to reach `zVoice = 2.5`. In the December 2026 distractor pilot (`alara-withmentaltasks`), active Segment 2 conversational replies (`55%` debounced speaking) and Segment 3 paced Serial 3s (`83%` debounced speaking) averaged only `15–28%` raw 32 ms frames, crushing `zVoice` to `0.29–0.46`.
2. **Standardized conversational speech activity factor (ITU-T P.59 & Brady, 1968):** **ITU-T Recommendation P.59** (*Artificial conversational speech*)—derived from **P. T. Brady (1968)**, *"A Statistical Analysis of On-Off Patterns in 16 Conversations," Bell System Technical Journal*, 47(1), 73–91—establishes that natural two-way human conversational speech measured **without hangover time** (matching raw frame counting in `speechDutyCycle10s`) has a long-term speech activity factor of **`27.6%`** (mean talkspurt `~227 ms`, mean pause `~596 ms`). Setting `deadzone = 0.05` (rejecting brief `< 0.5 s` coughs/transients per 10 s window) and `scale = 0.09` saturates `zVoice = 2.5` at **`27.5%`**, aligning directly with ITU-T P.59.
3. **Real-world campus validity:** Silero VAD yielded `0.0%` false triggers across four silent handheld runs (including light rain), while naturally responding to real campus conversation whenever it occurs.

---

## 4. ACSM Moderate-to-Vigorous `%HRR` Capacity-Reserve Hinge (`40% → 60% HRR`) & Physical Strain as Genuine Cognitive Load

### Decision
- Ground cardiovascular workload via Karvonen **Heart Rate Reserve (`%HRR`)** using **Tanaka, Monahan, & Seals (2001)** (*JACC*, 37(1), 153–156) age-predicted maximum HR (`HRmax = 208 − 0.7 × age`, default age 25).
- Apply a **piecewise deadzone hinge**:
  - **`%HRR ≤ 0.40`:** `strainReserveBonus = 0.0`.
  - **`0.40 < %HRR < 0.60`:** ramps linearly from `0.0` to `maxStrainReserveBonus = 1.50`.
  - **`%HRR ≥ 0.60`:** capped at `1.50`.
- Combine with equal unit-weighted cognitive departure channels (`zGait = 1.0×`, `zVoice = 1.0×`).

### Justification & Citations
1. **ACSM Exercise-Intensity Zones & Exercise-Cognition Competition:** ACSM guidelines classify `40–59% HRR` as Moderate and `60–89% HRR` as Vigorous. **Lambourne & Tomporowski (2010)** (*Brain Research*, 1341, 12–24) demonstrate that light-to-lower-moderate locomotion does not impair concurrent cognition, whereas vigorous aerobic exertion encroaching on metabolic/ventilatory thresholds competes directly for central attentional resources.
2. **Physical and locomotor strain on stairs legitimately elevates cognitive load:** Navigating steep stairs, inclines, and uneven surfaces demands executive postural control and attentional allocation even without an explicit secondary task (**Woollacott & Shumway-Cook, 2002**, *Gait & Posture*, 16(1), 1–14; **Al-Yahya et al., 2011**, *Neuroscience & Biobehavioral Reviews*, 35(3), 715–728). Accordingly, the system is **intended** to escalate when vigorous aerobic strain (`+1.50σ`) coincides with stride disruption on steep stairs or sloping terrain (`zGait` + `strainReserveBonus` reaching `Medium` or `High`), and to escalate further (into sustained `High` and `Overload`) when explicit vocal/working-memory dual tasks overlap. Purely steady aerobic exertion with completely calm stride and silence (`zCog = 0`) still stays below `Medium` (`1.50 < 2.0`).
3. **Equal Unit Weighting (No Outcome-Tuned Weights):** In the absence of an `N ≥ 20` labeled pre-study training cohort, assigning equal unit weights (`1.0`) avoids overfitting to small researcher pilot cohorts.

---

## 5. Exploratory `mental_hr_bpm` (Logged Only) & Stop-Only Recovery Fix

### Decision
- Keep cadence-residual `mental_hr_bpm` (Michael Myrtek's **Additional Heart Rate / AHR** estimate) as **logged diagnostic telemetry only** (`ExperimentDataManager`), excluded from driving live EWMA decisions.
- Retain asymmetric cardiac kinetics (`τ_onset = 20.0 s`, `τ_recovery = 40.0 s`) and stop-only `20 s` recovery muting (`10 s` ramp-in on resume).

### Justification & Citations
1. **Scientific basis & wearable caveats:** Additional Heart Rate (Myrtek, Freiburg Monitoring System; **Makowiec-Dąbrowska et al., 1992**; wearable motion-PPG limits in **Mach et al., 2022**; **Nunan et al., 2010**) separates non-metabolic psychological cardiac reactivity from metabolic exercise HR (`~3–8 bpm`).
2. **Incline/cadence limitation:** Flat-calibrated cadence regressions under-predict metabolic HR on inclines/stairs without barometer/grade sensing, so `mental_hr_bpm` remains diagnostic-only (analyzable post-hoc on flat Segment 2).

---

## 6. Stationary EWMA, Single-Channel Ceilings, Hysteresis & Telemetry Parity

### Decision
- Bound single cognitive channels strictly below `High (4.0)`: `zGait <= 3.0`, `zVoice <= 2.5`, with `zCog = zGait + zVoice`.
- Feed `zCog` into a stationary first-order **EWMA control filter** (`ewmaTauSec = 6.0 s`, `alpha = 1 − e^(−dt/6)`), adding `strainReserveBonus` (`<= 1.50`) afterwards (`effectiveEvidence = E_t + strainReserveBonus`).
- Map thresholds `2.0 / 4.0 / 5.5` (`×25 → 50 / 100 / 137.5` `combined_load_index`) with **`minDownDwellTicks = 5 s`** downward hysteresis.
- Log `baseline_sigma_step_cv_pct`, `resting_hr_bpm`, `stride_time_ms`, and `active_script_poi` alongside GPS `poi`, and exclude continuous `combinedLoadIndex` from `ExperimentDataManager`'s `stateHash`.

### Justification
- **Stationary EWMA (Lucas & Saccucci, 1990):** Rejects 1-second sensor glitches (`τ = 6.0 s`) while converging to steady-state load intensity (`E_∞ = zCog`) so prolonged conversation remains at `Medium` rather than winding up monotonically into `Overload`.
- **Telemetry & replay parity:** Logging `baseline_sigma_step_cv_pct` and `resting_hr_bpm` gives `tools/analyze_pilot_calibration.py` exact parity with on-device computation; logging `active_script_poi` separates active narration from GPS boundary grazing; removing continuous `combinedLoadIndex` from `stateHash` stops full-file JSON rewrites on every tick (`trigger: "periodic"` works as designed).
