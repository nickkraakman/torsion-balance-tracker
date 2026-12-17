package dev.qi.torsionbalance

import android.app.Application
import android.graphics.Bitmap
import android.os.SystemClock
import androidx.camera.core.ImageProxy
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.qi.torsionbalance.camera.CameraController
import dev.qi.torsionbalance.camera.CameraLockRestoreCoordinator
import dev.qi.torsionbalance.camera.CameraStreamReadiness
import dev.qi.torsionbalance.camera.LockedCameraSettings
import dev.qi.torsionbalance.camera.MeteringTarget
import dev.qi.torsionbalance.camera.PreviewCoordinateMapper
import dev.qi.torsionbalance.data.CalibrationStore
import dev.qi.torsionbalance.data.CalibrationTransaction
import dev.qi.torsionbalance.data.CalibrationValidation
import dev.qi.torsionbalance.data.ExperimentCsvFormat
import dev.qi.torsionbalance.data.ExperimentFileInfo
import dev.qi.torsionbalance.data.ExperimentRecorder
import dev.qi.torsionbalance.data.RecordedFrameResult
import dev.qi.torsionbalance.data.RecordingLifecycleController
import dev.qi.torsionbalance.data.RecordingSessionConfig
import dev.qi.torsionbalance.data.SampleRateThinner
import dev.qi.torsionbalance.data.TriggerRunAccumulator
import dev.qi.torsionbalance.vision.FlashDetector
import dev.qi.torsionbalance.vision.LedObservation
import dev.qi.torsionbalance.vision.MarkerTrackLogic
import dev.qi.torsionbalance.vision.MarkerTracker
import dev.qi.torsionbalance.vision.PostLockReseedCoordinator
import dev.qi.torsionbalance.vision.RoiMath
import dev.qi.torsionbalance.vision.SignNudgeDetector
import dev.qi.torsionbalance.vision.YPlaneMat
import dev.qi.torsionbalance.vision.ZeroCaptureAverager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.opencv.android.OpenCVLoader
import org.opencv.android.Utils
import org.opencv.core.Mat
import org.opencv.core.Rect
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val calibrationStore = CalibrationStore(application)
    private val recorder = ExperimentRecorder(application)
    val cameraController = CameraController(application)

    private val tracker = MarkerTracker()
    private val flashDetector = FlashDetector()
    private val zeroAverager = ZeroCaptureAverager()

    private val _calibration = MutableStateFlow(CalibrationState())
    val calibration: StateFlow<CalibrationState> = _calibration.asStateFlow()

    private val _tracking = MutableStateFlow<TrackingResult?>(null)
    val tracking: StateFlow<TrackingResult?> = _tracking.asStateFlow()

    private val _appMode = MutableStateFlow(AppMode.LIVE)
    val appMode: StateFlow<AppMode> = _appMode.asStateFlow()

    private val _calibrationStep = MutableStateFlow(CalibrationStep.TAP_ARM)
    val calibrationStep: StateFlow<CalibrationStep> = _calibrationStep.asStateFlow()

    private val _experiments = MutableStateFlow<List<ExperimentFileInfo>>(emptyList())
    val experiments: StateFlow<List<ExperimentFileInfo>> = _experiments.asStateFlow()

    private val _statusMessage = MutableStateFlow("")
    val statusMessage: StateFlow<String> = _statusMessage.asStateFlow()

    private val _recordingElapsedMs = MutableStateFlow(0L)
    val recordingElapsedMs: StateFlow<Long> = _recordingElapsedMs.asStateFlow()

    private val _recordingSampleCount = MutableStateFlow(0)
    val recordingSampleCount: StateFlow<Int> = _recordingSampleCount.asStateFlow()

    private val _openCvError = MutableStateFlow(false)
    val openCvError: StateFlow<Boolean> = _openCvError.asStateFlow()

    private val _maxDeflectionMm = MutableStateFlow<Double?>(null)
    val maxDeflectionMm: StateFlow<Double?> = _maxDeflectionMm.asStateFlow()

    private val _scaleOverlay = MutableStateFlow<ScaleCalibrationOverlay?>(null)
    val scaleOverlay: StateFlow<ScaleCalibrationOverlay?> = _scaleOverlay.asStateFlow()

    private val _loupe = MutableStateFlow<LoupeView?>(null)
    val loupe: StateFlow<LoupeView?> = _loupe.asStateFlow()

    private val _settingFlashRoi = MutableStateFlow(false)
    val settingFlashRoi: StateFlow<Boolean> = _settingFlashRoi.asStateFlow()

    private val _ledMonitor = MutableStateFlow(LedMonitorState())
    val ledMonitor: StateFlow<LedMonitorState> = _ledMonitor.asStateFlow()

    /**
     * Session provenance for the arm-direction sign. Reloads as [SignSource.SAVED] when
     * DataStore already has a configured sign; manual/nudge updates set the matching source.
     */
    private val _signSource = MutableStateFlow(SignSource.NONE)
    val signSource: StateFlow<SignSource> = _signSource.asStateFlow()

    var scaleKnownMm: Double? = 10.0
        private set
    @Volatile
    private var signNudgeDetector: SignNudgeDetector? = null

    private val sampleRateThinner = SampleRateThinner()
    private var openCvReady = false
    @Volatile
    private var lastFrameWidth: Int = 0
    @Volatile
    private var lastFrameHeight: Int = 0
    private var signSourceHydrated = false

    private val grayLock = Any()
    private var lastGray: Mat? = null

    @Volatile
    private var cleared = false

    @Volatile
    private var lockingCamera = false

    @Volatile
    private var trackerRestoredFromStore = false

    private val calibrationTransaction = CalibrationTransaction()
    private val cameraLockRestore = CameraLockRestoreCoordinator()
    private val postLockReseed = PostLockReseedCoordinator()
    private val streamReadiness = CameraStreamReadiness()
    private val analyzedFrameSeq = AtomicLong(0L)

    private data class ActiveRecordingSession(
        val sessionId: Long,
        val config: RecordingSessionConfig,
    )

    @Volatile
    private var activeRecordingSession: ActiveRecordingSession? = null

    private val recordingLifecycle = RecordingLifecycleController(
        isRecorderActive = { recorder.isRecording || activeRecordingSession != null },
        stopRecorder = { recorder.stop() },
        onPrepareStop = {
            activeRecordingSession = null
            applyLiveCalibrationToDetectors(_calibration.value)
        },
    )

    /** ElapsedRealtime when the live LED last transitioned to ON (null when off). */
    private var ledOnSinceElapsedMs: Long? = null

    init {
        viewModelScope.launch {
            calibrationStore.calibrationFlow.collect { state ->
                val effective = calibrationTransaction.onPersistedChanged(state)
                _calibration.value = effective
                hydrateSignSource(effective)
                if (activeRecordingSession == null) {
                    applyLiveCalibrationToDetectors(effective)
                }
            }
        }
        refreshExperiments()
    }

    private fun applyLiveCalibrationToDetectors(state: CalibrationState) {
        tracker.setKalmanParams(state.kalmanProcessNoise, state.kalmanMeasurementNoise)
        tracker.updateConfig(
            MarkerTrackLogic.Config(
                lostFrameThreshold = state.lostFrameThreshold,
                armJumpMaxPx = state.armJumpMaxPx,
                refJumpMaxPx = state.refJumpMaxPx,
            ),
        )
        flashDetector.threshold = state.flashThreshold.toDouble()
    }

    private fun applySessionConfigToDetectors(session: RecordingSessionConfig) {
        tracker.setKalmanParams(session.kalmanProcessNoise, session.kalmanMeasurementNoise)
        tracker.updateConfig(session.toTrackerConfig())
        flashDetector.threshold = session.flashThreshold.toDouble()
    }

    private fun isRecordingActive(): Boolean =
        _appMode.value == AppMode.RECORDING ||
            recorder.isRecording ||
            activeRecordingSession != null ||
            recordingLifecycle.isStopping

    private fun rejectIfRecording(): Boolean {
        if (!isRecordingActive()) return false
        _statusMessage.value = "Stop recording before changing measurement settings"
        return true
    }

    private fun hydrateSignSource(state: CalibrationState) {
        if (!signSourceHydrated) {
            signSourceHydrated = true
            _signSource.value = if (state.signConfigured) SignSource.SAVED else SignSource.NONE
            return
        }
        if (!state.signConfigured) {
            _signSource.value = SignSource.NONE
        }
    }

    fun ensureOpenCv(): Boolean {
        if (openCvReady) {
            streamReadiness.setOpenCvReady(true)
            return true
        }
        openCvReady = OpenCVLoader.initDebug()
        streamReadiness.setOpenCvReady(openCvReady)
        if (!openCvReady) {
            _openCvError.value = true
            _statusMessage.value = "OpenCV failed to load — tracking unavailable"
        }
        return openCvReady
    }

    fun setCameraPermissionGranted(granted: Boolean) {
        streamReadiness.setCameraPermissionGranted(granted)
    }

    fun onCameraSessionBinding() {
        streamReadiness.resetFrames()
    }

    private fun shouldTrack(cal: CalibrationState, mode: AppMode): Boolean = when (mode) {
        AppMode.CALIBRATE -> true
        AppMode.RECORDING -> true
        AppMode.LIVE -> cal.calibrationComplete && CalibrationValidation.isValidScaleMmPerPixel(cal.mmPerPixel)
    }

    private fun resetMaxDeflection() {
        _maxDeflectionMm.value = null
    }

    private fun clearScaleOverlay() {
        _scaleOverlay.value = null
    }

    fun onFrame(image: ImageProxy) {
        val captureNs = image.imageInfo.timestamp
        if (cleared || !ensureOpenCv()) {
            image.close()
            return
        }
        val gray = try {
            YPlaneMat.fromImageProxy(image)
        } finally {
            image.close()
        }
        lastFrameWidth = gray.cols()
        lastFrameHeight = gray.rows()
        streamReadiness.onFrameReceived()

        synchronized(grayLock) {
            if (cleared) {
                gray.release()
                return
            }
            lastGray?.release()
            lastGray = gray.clone()
        }

        val cal = _calibration.value
        val activeSession = activeRecordingSession
        val session = activeSession?.config
        val mode = if (activeSession != null) AppMode.RECORDING else _appMode.value
        val flashRoiX = session?.flashRoiX ?: cal.flashRoiX
        val flashRoiY = session?.flashRoiY ?: cal.flashRoiY
        val ledRoi = if (flashRoiX >= 0) {
            RoiMath.clampRoi(
                gray,
                flashRoiX.toFloat(),
                flashRoiY.toFloat(),
                FlashDetector.ROI_HALF,
                FlashDetector.ROI_HALF,
            ).takeIf { it.width > 0 && it.height > 0 }
        } else {
            null
        }
        val ledObs = processLedRoi(gray, ledRoi)

        if (!shouldTrack(cal, mode)) {
            gray.release()
            zeroAverager.reset()
            _tracking.value = null
            return
        }

        maybeRestoreTrackerFromStore(cal, mode, gray)

        val result = tracker.processFrame(
            gray = gray,
            mmPerPixel = session?.mmPerPixel ?: cal.mmPerPixel,
            zeroXRelPx = session?.zeroXRelPx ?: cal.zeroXRelPx,
            signMultiplier = session?.signMultiplier ?: cal.signMultiplier,
            armLengthMm = session?.armLengthMm ?: cal.armLengthMm,
            blobAreaMin = session?.blobAreaMin ?: cal.blobAreaMin,
            blobAreaMax = session?.blobAreaMax ?: cal.blobAreaMax,
            timestampMs = 0L,
            refBlobAreaMin = session?.refBlobAreaMin ?: cal.refBlobAreaMin,
            refBlobAreaMax = session?.refBlobAreaMax ?: cal.refBlobAreaMax,
            excludeFromLightingMean = ledRoi,
        )

        gray.release()

        val recorded = if (activeSession != null && session != null) {
            val ledLogging = session.ledLoggingEnabled
            // Checked on every processed frame so sample-rate thinning cannot hide a lock drop.
            val camera = cameraController.captureMetadataFor(captureNs)
            recorder.recordFrame(
                expectedSessionId = activeSession.sessionId,
                captureNs = captureNs,
                result = result,
                ledLogging = ledLogging,
                ledObs = ledObs,
                camera = camera,
                shouldEmitSample = { tsMs -> sampleRateThinner.shouldEmit(tsMs, session.sampleRate) },
            )
        } else {
            RecordedFrameResult.SKIPPED
        }

        val publishedResult = if (recorded.recorded) {
            result.copy(timestampMs = recorded.timestampMs)
        } else {
            result
        }
        zeroAverager.record(publishedResult)
        _tracking.value = publishedResult
        analyzedFrameSeq.incrementAndGet()

        publishedResult.displacementMmFilt?.let { d ->
            val cur = _maxDeflectionMm.value
            if (cur == null || abs(d) > abs(cur)) {
                _maxDeflectionMm.value = d
            }
        }

        val writeError = recorded.writeError
        if (writeError != null) {
            activeRecordingSession = null
            _appMode.value = AppMode.LIVE
            applyLiveCalibrationToDetectors(_calibration.value)
            val detail = writeError.message?.takeIf { it.isNotBlank() }
                ?: writeError::class.java.simpleName
            _statusMessage.value = "Recording stopped — storage error: $detail (partial file preserved)"
            refreshExperiments()
        } else if (recorded.recorded && activeRecordingSession?.sessionId == activeSession?.sessionId) {
            _recordingSampleCount.value = recorded.sampleCount
            _recordingElapsedMs.value = recorded.timestampMs
        }

        handleCalibrationFrame(publishedResult)
    }

    private fun processLedRoi(gray: Mat, roi: Rect?): LedObservation? {
        if (roi == null) {
            ledOnSinceElapsedMs = null
            _ledMonitor.value = LedMonitorState()
            return null
        }
        val obs = flashDetector.processFrame(gray, roi)
        val nowElapsed = SystemClock.elapsedRealtime()
        if (obs.ledOn) {
            if (ledOnSinceElapsedMs == null) ledOnSinceElapsedMs = nowElapsed
        } else {
            ledOnSinceElapsedMs = null
        }
        val holdMs = ledOnSinceElapsedMs?.let { nowElapsed - it } ?: 0L
        val longHold = holdMs >= TriggerRunAccumulator.DEFAULT_SUSPICIOUS_HOLD_MS
        _ledMonitor.value = LedMonitorState(
            mean = obs.mean,
            baseline = obs.baseline,
            delta = obs.delta,
            ledOn = obs.ledOn,
            roiSet = true,
            holdMs = holdMs,
            longHoldWarning = longHold,
        )
        if (longHold && !_statusMessage.value.contains("LED on >")) {
            _statusMessage.value =
                "LED on >${TriggerRunAccumulator.DEFAULT_SUSPICIOUS_HOLD_MS / 1000}s — " +
                    "check threshold / AE lock (stuck ON risk)"
        }
        return obs
    }

    private fun handleCalibrationFrame(result: TrackingResult) {
        when (_calibrationStep.value) {
            CalibrationStep.SET_SIGN_NUDGE -> {
                val detector = signNudgeDetector ?: return
                val sign = detector.process(result.xRelPx) ?: return
                signNudgeDetector = null
                viewModelScope.launch {
                    _signSource.value = SignSource.NUDGED
                    commitActiveCalibration(
                        finalTransform = {
                            it.copy(
                                signMultiplier = sign,
                                signConfigured = true,
                            )
                        },
                        successMessage = { saved ->
                            val label = ExperimentCsvFormat.formatSignLabel(saved.signMultiplier)
                            "Direction set ($label) — ready to measure without nudging"
                        },
                    )
                }
            }
            else -> Unit
        }
    }

    fun startCalibration() {
        val wasRecording = _appMode.value == AppMode.RECORDING || recorder.isRecording || activeRecordingSession != null
        activeRecordingSession = null
        _appMode.value = AppMode.CALIBRATE
        if (wasRecording) {
            viewModelScope.launch {
                val outcome = recordingLifecycle.stopForModeAsync(AppMode.RECORDING, AppMode.CALIBRATE)
                if (outcome.result?.error != null) {
                    _statusMessage.value = outcome.statusMessage()
                }
                refreshExperiments()
            }
        }
        if (cameraController.isLocked) {
            viewModelScope.launch { cameraController.unlock() }
        }
        tracker.reset()
        zeroAverager.reset()
        trackerRestoredFromStore = false
        signNudgeDetector = null
        _calibration.value = calibrationTransaction.begin()
        _calibrationStep.value = CalibrationStep.TAP_ARM
        _tracking.value = null
        clearScaleOverlay()
        resetMaxDeflection()
        _statusMessage.value = "Tap the arm marker on the preview"
    }

    private suspend fun transitionToNonRecordingModeAsync(
        targetMode: AppMode,
        refreshList: Boolean = true,
    ): Boolean {
        val current = _appMode.value
        _appMode.value = targetMode
        val outcome = recordingLifecycle.stopForModeAsync(current, targetMode)
        if (outcome.result?.error != null) {
            _statusMessage.value = outcome.statusMessage()
        }
        if (outcome.stopped && refreshList) {
            refreshExperiments()
        }
        return outcome.stopped
    }

    private suspend fun updateCalibrationField(transform: (CalibrationState) -> CalibrationState) {
        if (calibrationTransaction.isActive) {
            calibrationTransaction.updateDraft(transform)?.let { _calibration.value = it }
        } else {
            calibrationStore.update(transform)
        }
    }

    private suspend fun commitActiveCalibration(
        finalTransform: (CalibrationState) -> CalibrationState = { it },
        successMessage: (CalibrationState) -> String,
    ) {
        if (!calibrationTransaction.isActive) {
            var updated = _calibration.value
            calibrationStore.update { current ->
                finalTransform(current).also { updated = it }
            }
            _calibrationStep.value = CalibrationStep.DONE
            transitionToNonRecordingModeAsync(AppMode.LIVE)
            _statusMessage.value = successMessage(updated)
            return
        }
        when (val prepared = calibrationTransaction.prepareCommit(finalTransform)) {
            is CalibrationTransaction.CommitResult.Invalid -> {
                _statusMessage.value = prepared.reason
            }
            is CalibrationTransaction.CommitResult.Ready -> {
                var saved = prepared.state
                calibrationStore.update { latestPersisted ->
                    CalibrationTransaction.applyCalibrationTo(latestPersisted, prepared.state)
                        .also { saved = it }
                }
                _calibration.value = calibrationTransaction.markCommitted(saved)
                _calibrationStep.value = CalibrationStep.DONE
                transitionToNonRecordingModeAsync(AppMode.LIVE)
                _statusMessage.value = successMessage(saved)
            }
        }
    }

    fun onPreviewTap(
        normalizedX: Float,
        normalizedY: Float,
        viewWidth: Float,
        viewHeight: Float,
    ) {
        val tr = _tracking.value
        val imageWidth = tr?.imageWidth?.takeIf { it > 0 } ?: lastFrameWidth
        val imageHeight = tr?.imageHeight?.takeIf { it > 0 } ?: lastFrameHeight
        if (imageWidth <= 0 || imageHeight <= 0) {
            _statusMessage.value = "Waiting for camera frames — hold steady…"
            return
        }
        val mapper = PreviewCoordinateMapper(
            imageWidth = imageWidth,
            imageHeight = imageHeight,
            viewWidth = viewWidth,
            viewHeight = viewHeight,
        )
        val (tapX, tapY) = mapper.normalizedViewToImage(normalizedX, normalizedY) ?: run {
            _statusMessage.value = "Tap inside the visible preview area"
            return
        }
        _statusMessage.value = "Tap registered — detecting marker…"

        viewModelScope.launch {
            when {
                _settingFlashRoi.value -> handleFlashRoiTap(tapX, tapY)
                _calibrationStep.value == CalibrationStep.TAP_ARM -> handleTapArm(tapX, tapY)
                _calibrationStep.value == CalibrationStep.TAP_REFERENCE -> handleTapReference(tapX, tapY)
                else -> Unit
            }
        }
    }

    fun commitScaleFirstPoint(tapX: Float, tapY: Float) {
        val knownMm = scaleKnownMm
        if (knownMm == null || !CalibrationValidation.isValidKnownDistanceMm(knownMm)) {
            _statusMessage.value = "Enter a positive known distance (mm) before setting scale"
            return
        }
        viewModelScope.launch {
            _scaleOverlay.value = ScaleCalibrationOverlay(
                point1 = Point2D(tapX, tapY),
                knownDistanceMm = knownMm,
            )
            _calibrationStep.value = CalibrationStep.SET_SCALE_SECOND_POINT
            _statusMessage.value =
                "Press and drag to second point ($knownMm mm apart), release to set"
        }
    }

    fun commitScaleSecondPoint(tapX: Float, tapY: Float) {
        viewModelScope.launch {
            handleScaleSecond(tapX, tapY)
        }
    }

    fun previewMapper(viewWidth: Float, viewHeight: Float): PreviewCoordinateMapper? {
        val imageWidth = _tracking.value?.imageWidth?.takeIf { it > 0 } ?: lastFrameWidth
        val imageHeight = _tracking.value?.imageHeight?.takeIf { it > 0 } ?: lastFrameHeight
        if (imageWidth <= 0 || imageHeight <= 0 || viewWidth <= 0f || viewHeight <= 0f) return null
        return PreviewCoordinateMapper(imageWidth, imageHeight, viewWidth, viewHeight)
    }

    private suspend fun handleTapArm(tapX: Float, tapY: Float) {
        val gray = borrowGrayClone() ?: run {
            tracker.seedArm(tapX, tapY)
            updateCalibrationField { it.copy(armSeedX = tapX, armSeedY = tapY) }
            _calibrationStep.value = CalibrationStep.TAP_REFERENCE
            _statusMessage.value = "Tap the reference fiducial on the chamber frame"
            return
        }
        val seeded = withContext(Dispatchers.Default) {
            try {
                tracker.detectAndSeedArm(gray, tapX, tapY)
            } finally {
                gray.release()
            }
        }
        updateCalibrationField {
            it.copy(
                armSeedX = seeded.x,
                armSeedY = seeded.y,
                blobAreaMin = seeded.tunedBounds?.first ?: it.blobAreaMin,
                blobAreaMax = seeded.tunedBounds?.second ?: it.blobAreaMax,
            )
        }
        _calibrationStep.value = CalibrationStep.TAP_REFERENCE
        _statusMessage.value = "Tap the reference fiducial on the chamber frame"
    }

    private suspend fun handleTapReference(tapX: Float, tapY: Float) {
        val gray = borrowGrayClone()
        val seeded = if (gray != null) {
            withContext(Dispatchers.Default) {
                try {
                    tracker.detectAndSeedReference(gray, tapX, tapY)
                } finally {
                    gray.release()
                }
            }
        } else {
            tracker.seedReference(tapX, tapY)
            MarkerTracker.TapSeedResult(tapX, tapY, null)
        }
        updateCalibrationField {
            it.copy(
                refSeedX = seeded.x,
                refSeedY = seeded.y,
                refBlobAreaMin = seeded.tunedBounds?.first ?: it.refBlobAreaMin,
                refBlobAreaMax = seeded.tunedBounds?.second ?: it.refBlobAreaMax,
            )
        }
        _calibrationStep.value = CalibrationStep.SET_SCALE_FIRST_POINT
        _statusMessage.value =
            "Enter known distance (mm), then press and drag to first scale point, release to set"
    }

    private suspend fun handleScaleSecond(tapX: Float, tapY: Float) {
        val overlay = _scaleOverlay.value ?: return
        val point2 = Point2D(tapX, tapY)
        when (val result = CalibrationValidation.computeScaleMmPerPixel(overlay.point1, point2, overlay.knownDistanceMm)) {
            is CalibrationValidation.ScaleResult.Invalid -> {
                _statusMessage.value = result.reason
                return
            }
            is CalibrationValidation.ScaleResult.Valid -> {
                _scaleOverlay.value = overlay.copy(point2 = point2)
                updateCalibrationField { it.copy(mmPerPixel = result.mmPerPixel) }
                _calibrationStep.value = CalibrationStep.SET_ZERO
                _statusMessage.value = "Place balance at rest, then tap Zero"
            }
        }
    }

    fun setZero() {
        if (rejectIfRecording()) return
        val captured = when (val zeroResult = zeroAverager.captureZero()) {
            is ZeroCaptureAverager.Result.Rejected -> {
                _statusMessage.value = zeroResult.reason
                return
            }
            is ZeroCaptureAverager.Result.Accepted -> zeroResult
        }
        viewModelScope.launch {
            updateCalibrationField { it.copy(zeroXRelPx = captured.zeroXRelPx) }
            tracker.resetKalman(0.0)
            resetMaxDeflection()
            if (_appMode.value == AppMode.CALIBRATE &&
                _calibrationStep.value == CalibrationStep.SET_ZERO
            ) {
                clearScaleOverlay()
                _calibrationStep.value = CalibrationStep.LOCK_CAMERA
                _statusMessage.value = "Zero set (avg of ${captured.sampleCount} frames) — tap Lock Camera to fix exposure and focus"
            } else {
                _statusMessage.value = "Zero position updated (avg of ${captured.sampleCount} frames)"
            }
        }
    }

    fun lockCamera() {
        if (lockingCamera) return
        lockingCamera = true
        viewModelScope.launch {
            try {
                _statusMessage.value = "Sampling exposure and focus on arm marker…"
                val cal = _calibration.value
                val target = armMeteringTarget(cal)
                val lockResult = cameraController.sampleAndLock(target)
                if (!lockResult.verified) {
                    updateCalibrationField {
                        it.copy(
                            cameraLocked = false,
                            exposureTimeNs = 0L,
                            isoSensitivity = 0,
                            frameDurationNs = 0L,
                            focusDistance = 0f,
                        )
                    }
                    _statusMessage.value =
                        "Camera lock failed — ${lockResult.reason ?: "exposure did not lock"}. Tap Lock Camera to retry"
                    return@launch
                }
                val locked = lockResult.settings
                updateCalibrationField {
                    it.copy(
                        cameraLocked = true,
                        exposureTimeNs = locked?.exposureTimeNs ?: 0L,
                        isoSensitivity = locked?.sensitivity ?: 0,
                        frameDurationNs = locked?.frameDurationNs ?: 0L,
                        focusDistance = locked?.focusDistance ?: 0f,
                    )
                }
                retuneBlobAreasAfterLock()
                _calibrationStep.value = CalibrationStep.SET_ARM_LENGTH
                _statusMessage.value = if (lockResult.focusLocked) {
                    "Camera locked. Optional: set arm length in Settings, then continue"
                } else {
                    "Camera locked (AE only — focus not fixed). Optional: set arm length, then continue"
                }
            } finally {
                lockingCamera = false
            }
        }
    }

    /** Analysis-frame AE/AF metering target on the arm marker (falls back to frame centre). */
    private fun armMeteringTarget(cal: CalibrationState): MeteringTarget {
        val tr = _tracking.value
        val w = tr?.imageWidth?.takeIf { it > 0 } ?: lastFrameWidth
        val h = tr?.imageHeight?.takeIf { it > 0 } ?: lastFrameHeight
        val armX = if (tr != null && tr.arm.found) tr.arm.x else cal.armSeedX
        val armY = if (tr != null && tr.arm.found) tr.arm.y else cal.armSeedY
        if (w <= 0 || h <= 0 || armX <= 0f || armY <= 0f) {
            return MeteringTarget.CENTER
        }
        return MeteringTarget(
            imageX = armX,
            imageY = armY,
            imageWidth = w,
            imageHeight = h,
        )
    }

    private suspend fun retuneBlobAreasAfterLock() {
        val seqAtLock = analyzedFrameSeq.get()
        val settled = postLockReseed.awaitSettledTargets(
            frameSeqAtLock = seqAtLock,
            currentFrameSeq = { analyzedFrameSeq.get() },
            latestTracking = { _tracking.value },
            fallbackCalibration = { _calibration.value },
        )
        val targets = settled.targets
        val gray = borrowGrayClone() ?: return
        val (tunedArm, tunedRef) = withContext(Dispatchers.Default) {
            try {
                val arm = tracker.autoTuneAreaFromTap(gray, targets.arm.x, targets.arm.y)
                val ref = tracker.autoTuneAreaFromTap(gray, targets.reference.x, targets.reference.y)
                tracker.seedFromFrame(
                    gray = gray,
                    armX = targets.arm.x,
                    armY = targets.arm.y,
                    refX = targets.reference.x,
                    refY = targets.reference.y,
                )
                arm to ref
            } finally {
                gray.release()
            }
        }
        zeroAverager.reset()
        updateCalibrationField {
            it.copy(
                armSeedX = if (targets.usedLiveArm) targets.arm.x else it.armSeedX,
                armSeedY = if (targets.usedLiveArm) targets.arm.y else it.armSeedY,
                refSeedX = if (targets.usedLiveReference) targets.reference.x else it.refSeedX,
                refSeedY = if (targets.usedLiveReference) targets.reference.y else it.refSeedY,
                blobAreaMin = tunedArm?.first ?: it.blobAreaMin,
                blobAreaMax = tunedArm?.second ?: it.blobAreaMax,
                refBlobAreaMin = tunedRef?.first ?: it.refBlobAreaMin,
                refBlobAreaMax = tunedRef?.second ?: it.refBlobAreaMax,
            )
        }
    }

    private fun seedTrackerFromCalibration(cal: CalibrationState, gray: Mat) {
        tracker.seedFromFrame(gray, cal.armSeedX, cal.armSeedY, cal.refSeedX, cal.refSeedY)
    }

    private fun maybeRestoreTrackerFromStore(cal: CalibrationState, mode: AppMode, gray: Mat) {
        if (!CalibrationTransaction.shouldRestoreTrackerFromStore(
                cal = cal,
                mode = mode,
                step = _calibrationStep.value,
                trackerAlreadyRestored = trackerRestoredFromStore,
                trackerFullySeeded = tracker.isFullySeeded,
                calibrationInProgress = calibrationTransaction.isActive,
            )
        ) {
            if (tracker.isFullySeeded && !calibrationTransaction.isActive && cal.calibrationComplete) {
                trackerRestoredFromStore = true
            }
            return
        }
        trackerRestoredFromStore = true
        seedTrackerFromCalibration(cal, gray)
    }

    fun skipArmLengthAndContinue() {
        val cal = _calibration.value
        if (cal.signConfigured) {
            viewModelScope.launch {
                commitActiveCalibration { saved ->
                    val label = ExperimentCsvFormat.formatSignLabel(saved.signMultiplier)
                    val source = _signSource.value.csvValue()
                    "Calibration complete — using $source direction ($label)"
                }
            }
            return
        }
        beginSignNudge(prompt = "Nudge the arm to the right (this sets the + direction)")
    }

    /**
     * Clears the persisted direction and runs the nudge flow again.
     * Use before a mount change, or when the saved sign looks wrong.
     */
    fun recalibrateDirection() {
        viewModelScope.launch {
            transitionToNonRecordingModeAsync(AppMode.CALIBRATE)
            calibrationStore.update { it.copy(signConfigured = false) }
            _signSource.value = SignSource.NONE
            beginSignNudge(prompt = "Nudge the arm to the right (this sets the + direction)")
        }
    }

    private fun beginSignNudge(prompt: String) {
        val wasRecording = _appMode.value == AppMode.RECORDING || recorder.isRecording || activeRecordingSession != null
        activeRecordingSession = null
        _appMode.value = AppMode.CALIBRATE
        if (wasRecording) {
            viewModelScope.launch {
                val outcome = recordingLifecycle.stopForModeAsync(AppMode.RECORDING, AppMode.CALIBRATE)
                if (outcome.result?.error != null) {
                    _statusMessage.value = outcome.statusMessage()
                }
                refreshExperiments()
            }
        }
        signNudgeDetector = SignNudgeDetector()
        _calibrationStep.value = CalibrationStep.SET_SIGN_NUDGE
        _statusMessage.value = prompt
    }

    /**
     * Manually choose whether increasing image xRel is +θ (+1) or -θ (-1).
     * Persists immediately so overnight baselines can skip the physical nudge.
     */
    fun setSignMultiplier(sign: Double) {
        if (rejectIfRecording()) return
        val normalized = when {
            sign > 0.0 -> 1.0
            sign < 0.0 -> -1.0
            else -> return
        }
        viewModelScope.launch {
            _signSource.value = SignSource.MANUAL
            if (calibrationTransaction.isActive) {
                calibrationTransaction.updateDraft {
                    it.copy(signMultiplier = normalized, signConfigured = true)
                }?.let { _calibration.value = it }
                val label = ExperimentCsvFormat.formatSignLabel(normalized)
                if (_calibrationStep.value == CalibrationStep.SET_SIGN_NUDGE) {
                    commitActiveCalibration { "Direction saved ($label) — calibration complete" }
                } else {
                    _statusMessage.value = "Direction set ($label)"
                }
            } else {
                calibrationStore.update {
                    it.copy(signMultiplier = normalized, signConfigured = true)
                }
                val label = ExperimentCsvFormat.formatSignLabel(normalized)
                _statusMessage.value = "Direction saved ($label)"
            }
        }
    }

    fun setArmLength(mm: Double): Boolean {
        if (rejectIfRecording()) return false
        if (!CalibrationValidation.isValidExplicitArmLengthMm(mm)) {
            _statusMessage.value = "Arm length must be a positive number (mm)"
            return false
        }
        viewModelScope.launch {
            if (calibrationTransaction.isActive) {
                calibrationTransaction.updateDraft { it.copy(armLengthMm = mm) }?.let {
                    _calibration.value = it
                }
                if (_calibrationStep.value == CalibrationStep.SET_ARM_LENGTH) {
                    skipArmLengthAndContinue()
                } else {
                    _statusMessage.value = "Arm length set"
                }
            } else {
                calibrationStore.update { it.copy(armLengthMm = mm) }
                if (_calibrationStep.value == CalibrationStep.SET_ARM_LENGTH) {
                    skipArmLengthAndContinue()
                } else {
                    _statusMessage.value = "Arm length saved"
                }
            }
        }
        return true
    }

    fun updateScaleKnownMmInput(input: String) {
        val parsed = CalibrationValidation.parsePositiveFiniteMm(input)
        scaleKnownMm = parsed
        if (parsed != null) {
            _scaleOverlay.value?.let { overlay ->
                _scaleOverlay.value = overlay.copy(knownDistanceMm = parsed)
            }
        }
    }

    fun updateScaleKnownMm(mm: Double) {
        if (!CalibrationValidation.isValidKnownDistanceMm(mm)) {
            scaleKnownMm = null
            return
        }
        scaleKnownMm = mm
        _scaleOverlay.value?.let { overlay ->
            _scaleOverlay.value = overlay.copy(knownDistanceMm = mm)
        }
    }

    fun setStatusMessage(message: String) {
        _statusMessage.value = message
    }

    fun setZeroFromLive() = setZero()

    fun startRecording(name: String) {
        if (recordingLifecycle.isStopping) {
            _statusMessage.value = "Finalizing previous recording — please wait"
            return
        }
        when (val streamCheck = streamReadiness.checkForRecording(isCameraBound = cameraController.isBound)) {
            is CameraStreamReadiness.Check.NotReady -> {
                _statusMessage.value = streamCheck.reason
                return
            }
            CameraStreamReadiness.Check.Ready -> Unit
        }
        val cal = _calibration.value
        when (val check = CalibrationValidation.validateForRecording(cal)) {
            is CalibrationValidation.RecordingCheck.Invalid -> {
                _statusMessage.value = check.reason
                return
            }
            CalibrationValidation.RecordingCheck.Valid -> Unit
        }
        if (!cal.signConfigured) {
            beginSignNudge(
                prompt = "Set direction before recording — nudge the arm to the right",
            )
            return
        }
        sampleRateThinner.reset()
        resetMaxDeflection()
        val session = RecordingSessionConfig.fromCalibration(cal)
        applySessionConfigToDetectors(session)
        val source = _signSource.value.let {
            if (it == SignSource.NONE) SignSource.SAVED else it
        }
        val started = try {
            recorder.startSession(
                name,
                signMultiplier = session.signMultiplier,
                signSource = source,
                camera = cameraController.latestCaptureMetadata(),
            )
        } catch (e: Exception) {
            activeRecordingSession = null
            applyLiveCalibrationToDetectors(_calibration.value)
            val detail = e.message?.takeIf { it.isNotBlank() } ?: e::class.java.simpleName
            _statusMessage.value = "Could not start recording — storage error: $detail"
            return
        }
        _recordingSampleCount.value = 0
        _recordingElapsedMs.value = 0L
        activeRecordingSession = ActiveRecordingSession(started.sessionId, session)
        _appMode.value = AppMode.RECORDING
        _statusMessage.value = "Recording: $name"
        refreshExperiments()
    }

    fun stopRecording() {
        if (recordingLifecycle.isStopping) return
        val wasRecording = _appMode.value == AppMode.RECORDING ||
            recorder.isRecording ||
            activeRecordingSession != null
        activeRecordingSession = null
        _appMode.value = AppMode.LIVE
        if (!wasRecording) return
        _statusMessage.value = "Stopping recording…"
        viewModelScope.launch {
            val outcome = recordingLifecycle.stopForModeAsync(AppMode.RECORDING, AppMode.LIVE)
            if (outcome.stopped) {
                refreshExperiments()
                _statusMessage.value = outcome.statusMessage()
            }
        }
    }

    fun markEvent(note: String = "") {
        val written = recorder.writeMark(note = note)
        if (written) {
            _statusMessage.value = "MARK event written"
            return
        }
        val err = recorder.lastError
        if (err != null && activeRecordingSession != null) {
            activeRecordingSession = null
            _appMode.value = AppMode.LIVE
            applyLiveCalibrationToDetectors(_calibration.value)
            val detail = err.message?.takeIf { it.isNotBlank() } ?: err::class.java.simpleName
            _statusMessage.value = "Recording stopped — storage error during MARK: $detail (partial file preserved)"
            refreshExperiments()
        } else {
            _statusMessage.value = "Start recording before MARK"
        }
    }

    fun armFlashRoiTap() {
        if (rejectIfRecording()) return
        _settingFlashRoi.value = true
        _statusMessage.value = "Tap the LED position in the preview"
    }

    private suspend fun handleFlashRoiTap(tapX: Float, tapY: Float) {
        _settingFlashRoi.value = false
        if (rejectIfRecording()) return
        calibrationStore.update { it.copy(flashRoiX = tapX.toInt(), flashRoiY = tapY.toInt()) }
        flashDetector.reset()
        _statusMessage.value = "Trigger LED region set — leave the LED off for a moment to learn the baseline"
    }

    fun updateFlashSettings(enabled: Boolean, threshold: Int) {
        if (rejectIfRecording()) return
        viewModelScope.launch {
            calibrationStore.update { it.copy(flashAutoMark = enabled, flashThreshold = threshold) }
            flashDetector.threshold = threshold.toDouble()
        }
    }

    fun refreshExperiments() {
        viewModelScope.launch {
            val list = withContext(Dispatchers.IO) { recorder.listExperiments() }
            _experiments.value = list
        }
    }

    fun isActiveExperimentPath(path: String): Boolean =
        recorder.isActiveFile(java.io.File(path))

    fun deleteExperiment(path: String) {
        viewModelScope.launch {
            val file = java.io.File(path)
            val deleted = withContext(Dispatchers.IO) {
                recorder.deleteExperiment(file)
            }
            if (!deleted && recorder.isActiveFile(file)) {
                _statusMessage.value = "Cannot delete an active recording — stop recording first"
            }
            refreshExperiments()
        }
    }

    fun exportZip(onReady: (java.io.File) -> Unit) {
        viewModelScope.launch {
            try {
                val zip = withContext(Dispatchers.IO) { recorder.exportAllZip() }
                onReady(zip)
            } catch (e: Exception) {
                val detail = e.message?.takeIf { it.isNotBlank() } ?: e::class.java.simpleName
                _statusMessage.value = "Export failed — storage error: $detail"
            }
        }
    }

    fun updateSampleRate(rate: SampleRate) {
        if (rejectIfRecording()) return
        viewModelScope.launch {
            calibrationStore.update { it.copy(sampleRate = rate) }
        }
    }

    fun updateBlobAreas(min: Double, max: Double) {
        if (rejectIfRecording()) return
        if (!min.isFinite() || !max.isFinite() || min <= 0.0 || max <= 0.0) return
        val lo = minOf(min, max)
        val hi = maxOf(min, max)
        viewModelScope.launch {
            updateCalibrationField {
                it.copy(
                    blobAreaMin = lo,
                    blobAreaMax = hi,
                    refBlobAreaMin = lo,
                    refBlobAreaMax = hi,
                )
            }
        }
    }

    fun updateTrackingRobustness(
        lostFrameThreshold: Int,
        armJumpMaxPx: Float,
        refJumpMaxPx: Float,
    ) {
        if (rejectIfRecording()) return
        viewModelScope.launch {
            calibrationStore.update {
                it.copy(
                    lostFrameThreshold = lostFrameThreshold.coerceIn(
                        MarkerTrackLogic.LOST_FRAME_MIN,
                        MarkerTrackLogic.LOST_FRAME_MAX,
                    ),
                    armJumpMaxPx = armJumpMaxPx.coerceIn(
                        MarkerTrackLogic.ARM_JUMP_MIN_PX,
                        MarkerTrackLogic.ARM_JUMP_MAX_PX,
                    ),
                    refJumpMaxPx = refJumpMaxPx.coerceIn(
                        MarkerTrackLogic.REF_JUMP_MIN_PX,
                        MarkerTrackLogic.REF_JUMP_MAX_PX,
                    ),
                )
            }
        }
    }

    fun updateKalmanParams(processNoise: Double, measurementNoise: Double) {
        if (rejectIfRecording()) return
        viewModelScope.launch {
            calibrationStore.update {
                it.copy(
                    kalmanProcessNoise = processNoise,
                    kalmanMeasurementNoise = measurementNoise,
                )
            }
            tracker.setKalmanParams(processNoise, measurementNoise)
        }
    }

    fun resetCalibration() {
        viewModelScope.launch {
            transitionToNonRecordingModeAsync(AppMode.LIVE)
            calibrationTransaction.cancel()
            calibrationStore.reset()
            cameraController.unlock()
            tracker.reset()
            zeroAverager.reset()
            trackerRestoredFromStore = false
            signNudgeDetector = null
            _signSource.value = SignSource.NONE
            _calibrationStep.value = CalibrationStep.TAP_ARM
            _tracking.value = null
            clearScaleOverlay()
            resetMaxDeflection()
            _statusMessage.value = "Calibration reset — camera unlocked"
        }
    }

    fun reportCameraPermissionDenied() {
        streamReadiness.setCameraPermissionGranted(false)
        _statusMessage.value = "Camera permission required — tap Grant Access"
    }

    fun restoreCameraLockIfNeeded() {
        viewModelScope.launch {
            val outcome = cameraLockRestore.restoreIfNeeded(
                awaitPersistedCalibration = { calibrationStore.calibrationFlow.first() },
                isCalibrationInProgress = {
                    calibrationTransaction.isActive || _appMode.value == AppMode.CALIBRATE
                },
                isCameraLocked = { cameraController.isLocked },
                currentFrameSize = { lastFrameWidth to lastFrameHeight },
                restorePersisted = { settings -> cameraController.restorePersistedLock(settings) },
                sampleAndLockLegacy = { target -> cameraController.sampleAndLock(target) },
            )
            when (outcome) {
                CameraLockRestoreCoordinator.Outcome.Skipped -> Unit
                is CameraLockRestoreCoordinator.Outcome.Restored -> {
                    if (outcome.persistSettings) {
                        outcome.result.settings?.let { locked ->
                            calibrationStore.update {
                                it.copy(
                                    exposureTimeNs = locked.exposureTimeNs,
                                    isoSensitivity = locked.sensitivity,
                                    frameDurationNs = locked.frameDurationNs,
                                    focusDistance = locked.focusDistance,
                                )
                            }
                        }
                    }
                    _statusMessage.value = "Camera lock restored from calibration"
                }
                is CameraLockRestoreCoordinator.Outcome.Failed -> {
                    _statusMessage.value =
                        "Camera lock could not be restored (${outcome.reason ?: "unconfirmed"}) — re-lock in Calibrate"
                }
            }
        }
    }

    private fun borrowGrayClone(): Mat? = synchronized(grayLock) {
        if (cleared) return null
        lastGray?.clone()
    }

    /**
     * Refresh the magnifier loupe for a scale-calibration point at image-space ([imageX], [imageY]).
     * Crops a small square from the latest Y-plane frame (the same pixels the tracker measures) and
     * publishes it as an upscaled grayscale [LoupeView] with the exact landing pixel marked. Called
     * from the drag handlers while placing scale points; cheap enough to run inline per drag event.
     */
    fun updateLoupe(imageX: Float, imageY: Float) {
        val w = lastFrameWidth
        val h = lastFrameHeight
        if (w <= 0 || h <= 0) return
        val side = minOf(LOUPE_ROI_PX, w, h)
        if (side <= 0) return
        // Clamp the crop inside the frame; the sample point may sit off-centre near an edge.
        val left = (imageX.toInt() - side / 2).coerceIn(0, w - side)
        val top = (imageY.toInt() - side / 2).coerceIn(0, h - side)

        val roi = synchronized(grayLock) {
            val g = lastGray ?: return
            Mat(g, Rect(left, top, side, side)).clone()
        }

        val bmp = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
        Utils.matToBitmap(roi, bmp)
        roi.release()

        _loupe.value = LoupeView(
            bitmap = bmp,
            reticleFractionX = ((imageX - left) / side).coerceIn(0f, 1f),
            reticleFractionY = ((imageY - top) / side).coerceIn(0f, 1f),
        )
    }

    fun clearLoupe() {
        _loupe.value = null
    }

    override fun onCleared() {
        cleared = true
        // Shut down camera & analysis executor first so in-flight frames finish before teardown.
        cameraController.shutdown()
        recordingLifecycle.onCleared()
        tracker.release()
        synchronized(grayLock) {
            lastGray?.release()
            lastGray = null
        }
        _loupe.value = null
        super.onCleared()
    }

    private companion object {
        const val LOUPE_ROI_PX = 64
    }
}
