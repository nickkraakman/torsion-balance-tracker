package dev.qi.torsionbalance.camera

import android.content.Context
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.util.Size
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.MeteringPoint
import androidx.camera.core.Preview
import androidx.camera.core.SurfaceOrientedMeteringPointFactory
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.google.common.util.concurrent.ListenableFuture
import dev.qi.torsionbalance.CaptureFrameMetadata
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ExecutorService
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine

data class LockedCameraSettings(
    val exposureTimeNs: Long,
    val sensitivity: Int,
    val frameDurationNs: Long,
    val focusDistance: Float,
)

@OptIn(ExperimentalCamera2Interop::class)
class CameraController(
    private val context: Context,
) {
    private var cameraProvider: ProcessCameraProvider? = null
    @Volatile
    private var camera: Camera? = null
    private var boundLifecycleOwner: LifecycleOwner? = null
    private var frameCallback: ((ImageProxy) -> Unit)? = null
    private var boundPreviewView: PreviewView? = null

    private val analysisLifecycle = CameraAnalysisLifecycle()
    private val analysisExecutor: ExecutorService
        get() = analysisLifecycle.executor
    private val mainExecutor = ContextCompat.getMainExecutor(context)

    private val lockCoordinator = CameraLockCoordinator()

    var isLocked: Boolean = false
        private set

    val isBound: Boolean
        get() = camera != null

    var focusSampled: Boolean = false
        private set

    private var lockedFocusDistance: Float = 0f
    private var lastSampledFocusDistance: Float = 0f
    private var lockedExposureTimeNs: Long = 0L
    private var lockedSensitivity: Int = 0
    private var lockedFrameDurationNs: Long = 0L
    /** True only after a session has had time to converge AWB (or after sampleAndLock). */
    private var awbLockAllowed: Boolean = false
    /** True when the current bound UseCases have Camera2Interop lock options baked in at bind time. */
    private var boundWithLockOptions: Boolean = false

    @Volatile
    private var latestExposureTimeNs: Long = 0L

    @Volatile
    private var latestSensitivity: Int = 0

    @Volatile
    private var latestFrameDurationNs: Long = 0L

    private val captureResultSeq = AtomicLong(0L)

    @Volatile
    private var latestCaptureResultForVerify: CaptureFrameMetadata? = null

    private val sessionMutex = Mutex()

    @Volatile
    private var samplingFocus: Boolean = false

    private val focusSamples = mutableListOf<Float>()

    private val captureMetadata = CaptureMetadataBuffer()

    /**
     * Exposure, ISO and AE/AWB lock state the frame with sensor timestamp [timestampNs]
     * (`ImageProxy.imageInfo.timestamp`) was captured with; null if no result matched.
     */
    fun captureMetadataFor(timestampNs: Long): CaptureFrameMetadata? = captureMetadata.lookup(timestampNs)

    /** Most recent capture result (AE mode and AE / AWB lock state for the CSV preamble). */
    fun latestCaptureMetadata(): CaptureFrameMetadata? = captureMetadata.latest()

    private val focusCaptureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult,
        ) {
            val seq = captureResultSeq.incrementAndGet()
            result.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { if (it > 0L) latestExposureTimeNs = it }
            result.get(CaptureResult.SENSOR_SENSITIVITY)?.let { if (it > 0) latestSensitivity = it }
            result.get(CaptureResult.SENSOR_FRAME_DURATION)?.let { if (it > 0L) latestFrameDurationNs = it }
            val sensorTs = result.get(CaptureResult.SENSOR_TIMESTAMP)
            val meta = CaptureFrameMetadata(
                sensorTimestampNs = sensorTs ?: seq,
                exposureTimeNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME),
                iso = result.get(CaptureResult.SENSOR_SENSITIVITY),
                aeMode = result.get(CaptureResult.CONTROL_AE_MODE),
                aeLock = result.get(CaptureResult.CONTROL_AE_LOCK),
                awbLock = result.get(CaptureResult.CONTROL_AWB_LOCK),
                afMode = result.get(CaptureResult.CONTROL_AF_MODE),
            )
            latestCaptureResultForVerify = meta
            if (sensorTs != null) {
                captureMetadata.put(meta)
            }
            if (!samplingFocus) return
            val dist = result.get(CaptureResult.LENS_FOCUS_DISTANCE)
            if (dist != null && dist.isFinite() && dist > 0f) {
                synchronized(focusSamples) {
                    focusSamples.add(dist)
                    lastSampledFocusDistance = dist
                }
            }
        }
    }

    private val resolutionSelector = ResolutionSelector.Builder()
        .setResolutionStrategy(
            ResolutionStrategy(
                Size(1280, 720),
                ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER,
            ),
        )
        .build()

    fun currentLockedSettings(): LockedCameraSettings? {
        if (!isLocked || !hasManualExposure()) return null
        return LockedCameraSettings(
            exposureTimeNs = lockedExposureTimeNs,
            sensitivity = lockedSensitivity,
            frameDurationNs = lockedFrameDurationNs,
            focusDistance = if (focusSampled) lockedFocusDistance else 0f,
        )
    }

    suspend fun bind(
        lifecycleOwner: LifecycleOwner,
        previewView: PreviewView,
        onFrame: (ImageProxy) -> Unit,
    ) {
        sessionMutex.withLock {
            if (!analysisLifecycle.onBind(lifecycleOwner)) return@withLock
            previewView.scaleType = PreviewView.ScaleType.FILL_CENTER
            boundLifecycleOwner = lifecycleOwner
            boundPreviewView = previewView
            frameCallback = onFrame
            val provider = obtainProvider()
            cameraProvider = provider
            // Fresh session: apply AE/AF without AWB lock so boot gains can converge.
            awbLockAllowed = false
            bindUseCases(
                provider = provider,
                lifecycleOwner = lifecycleOwner,
                previewView = previewView,
                onFrame = onFrame,
                applyBindLock = isLocked,
            )
            if (!isLocked) return@withLock
            // AE lock in the first request of a new session freezes the sensor's
            // default (near-black) exposure. Reapply the exposure captured when
            // the user locked, or meter once and then lock.
            if (!hasManualExposure()) {
                delay(AE_WARMUP_MS)
                camera?.let { rememberConvergedExposure(it) }
                if (hasManualExposure()) {
                    bindUseCases(
                        provider = provider,
                        lifecycleOwner = lifecycleOwner,
                        previewView = previewView,
                        onFrame = onFrame,
                        applyBindLock = true,
                    )
                }
            } else {
                // Manual AE restored; let AWB settle before freezing it.
                delay(AE_WARMUP_MS)
            }
            awbLockAllowed = true
            val cam = camera ?: return@withLock
            val applied = applyLockOptionsInternal(
                camera2Control = Camera2CameraControl.from(cam.cameraControl),
                settings = if (hasManualExposure()) {
                    LockedCameraSettings(
                        exposureTimeNs = lockedExposureTimeNs,
                        sensitivity = lockedSensitivity,
                        frameDurationNs = lockedFrameDurationNs,
                        focusDistance = if (focusSampled) lockedFocusDistance else 0f,
                    )
                } else {
                    null
                },
                focusDistance = if (focusSampled) lockedFocusDistance else 0f,
                includeAwbLock = true,
                includeAeLockFallback = true,
            )
            if (!applied) {
                rollbackUnlockedInternal()
            }
        }
    }

    /**
     * Unlock any prior lock, meter on the arm-marker region with auto-cancel disabled until
     * sampling completes, lock AE (manual or AE-lock fallback), AF (if sampled), and AWB,
     * and verify from subsequent capture results that the lock actually took effect.
     */
    suspend fun sampleAndLock(
        target: MeteringTarget = MeteringTarget.CENTER,
    ): CameraLockResult = sessionMutex.withLock {
        lockCoordinator.sampleAndLock(lockSession, target)
    }

    /** Convenience overload accepting normalized 0..1 coordinates. */
    suspend fun sampleAndLock(
        meterNormX: Float,
        meterNormY: Float,
    ): CameraLockResult = sampleAndLock(MeteringTarget.fromNormalized(meterNormX, meterNormY))

    /**
     * Restore a previously persisted manual AE + focus lock without re-metering,
     * and verify from subsequent capture results that the lock actually took effect.
     */
    suspend fun restorePersistedLock(settings: LockedCameraSettings): CameraLockResult =
        sessionMutex.withLock {
            lockCoordinator.restorePersistedLock(lockSession, settings)
        }

    suspend fun unlock() {
        sessionMutex.withLock {
            rollbackUnlockedInternal()
        }
    }

    private val lockSession = object : CameraLockSession {
        override val hasCamera: Boolean
            get() = camera != null

        override val isCurrentlyLocked: Boolean
            get() = isLocked || boundWithLockOptions

        override val hasManualExposureState: Boolean
            get() = hasManualExposure()

        override val supportsManualSensor: Boolean
            get() = camera?.let { supportsManualSensor(it) } == true

        override fun captureSequence(): Long = captureResultSeq.get()

        override fun latestCaptureMetadata(): CaptureFrameMetadata? = latestCaptureResultForVerify

        override fun latestConvergedExposure(): Triple<Long, Int, Long>? {
            val expNs = latestExposureTimeNs
            val iso = latestSensitivity
            if (expNs <= 0L || iso <= 0) return null
            val frameNs = latestFrameDurationNs.let { if (it >= expNs) it else expNs }
            return Triple(expNs, iso, frameNs)
        }

        override fun clearSampledExposure() {
            latestExposureTimeNs = 0L
            latestSensitivity = 0
            latestFrameDurationNs = 0L
        }

        override fun startFocusSampling() {
            synchronized(focusSamples) {
                focusSamples.clear()
                lastSampledFocusDistance = 0f
            }
            samplingFocus = true
        }

        override fun focusSampleCount(): Int = synchronized(focusSamples) { focusSamples.size }

        override fun stopFocusSampling(): Float? {
            samplingFocus = false
            return synchronized(focusSamples) {
                if (focusSamples.isNotEmpty()) lastSampledFocusDistance else null
            }
        }

        override suspend fun unlockForRemetering() {
            rollbackUnlockedInternal()
        }

        override suspend fun startMeteringWithoutAutoCancel(target: MeteringTarget): Boolean {
            val cam = camera ?: return false
            return triggerMeteringAt(cam, target)
        }

        override suspend fun applyLockOptions(
            settings: LockedCameraSettings?,
            focusDistance: Float,
            includeAwbLock: Boolean,
            includeAeLockFallback: Boolean,
        ): Boolean {
            val cam = camera ?: return false
            return applyLockOptionsInternal(
                camera2Control = Camera2CameraControl.from(cam.cameraControl),
                settings = settings,
                focusDistance = focusDistance,
                includeAwbLock = includeAwbLock,
                includeAeLockFallback = includeAeLockFallback,
            )
        }

        override suspend fun rebindWithPendingLock(
            settings: LockedCameraSettings,
            includeAwbLock: Boolean,
        ): Boolean {
            val owner = boundLifecycleOwner ?: return false
            val view = boundPreviewView ?: return false
            val cb = frameCallback ?: return false
            val provider = cameraProvider ?: return false
            lockedExposureTimeNs = settings.exposureTimeNs
            lockedSensitivity = settings.sensitivity
            lockedFrameDurationNs = settings.frameDurationNs.coerceAtLeast(settings.exposureTimeNs)
            if (settings.focusDistance > 0f && settings.focusDistance.isFinite()) {
                lockedFocusDistance = settings.focusDistance
                focusSampled = true
            } else {
                lockedFocusDistance = 0f
                focusSampled = false
            }
            awbLockAllowed = includeAwbLock
            // Keep isLocked = false until capture-result verification succeeds;
            // applyBindLock = true bakes the pending manual AE/AF into the fresh session.
            bindUseCases(
                provider = provider,
                lifecycleOwner = owner,
                previewView = view,
                onFrame = cb,
                applyBindLock = true,
            )
            return camera != null
        }

        override suspend fun rollbackUnlocked() {
            rollbackUnlockedInternal()
        }

        override fun markLockVerified(
            settings: LockedCameraSettings?,
            focusDistance: Float,
            awbLockAllowed: Boolean,
        ) {
            if (settings != null && settings.exposureTimeNs > 0L && settings.sensitivity > 0) {
                lockedExposureTimeNs = settings.exposureTimeNs
                lockedSensitivity = settings.sensitivity
                lockedFrameDurationNs = settings.frameDurationNs.coerceAtLeast(settings.exposureTimeNs)
            } else {
                lockedExposureTimeNs = 0L
                lockedSensitivity = 0
                lockedFrameDurationNs = 0L
            }
            if (focusDistance.isFinite() && focusDistance > 0f) {
                lockedFocusDistance = focusDistance
                focusSampled = true
            } else {
                lockedFocusDistance = 0f
                focusSampled = false
            }
            this@CameraController.awbLockAllowed = awbLockAllowed
            isLocked = true
        }
    }

    private suspend fun rollbackUnlockedInternal() {
        val needsRebind = boundWithLockOptions
        isLocked = false
        focusSampled = false
        awbLockAllowed = false
        lockedFocusDistance = 0f
        lastSampledFocusDistance = 0f
        lockedExposureTimeNs = 0L
        lockedSensitivity = 0
        lockedFrameDurationNs = 0L
        latestExposureTimeNs = 0L
        latestSensitivity = 0
        latestFrameDurationNs = 0L
        samplingFocus = false
        synchronized(focusSamples) { focusSamples.clear() }

        camera?.let { cam ->
            awaitFuture(
                Camera2CameraControl.from(cam.cameraControl).clearCaptureRequestOptions(),
                CAMERA2_CONTROL_TIMEOUT_MS,
            )
            awaitFuture(
                cam.cameraControl.cancelFocusAndMetering(),
                CAMERA2_CONTROL_TIMEOUT_MS,
            )
        }

        val owner = boundLifecycleOwner
        val view = boundPreviewView
        val cb = frameCallback
        val provider = cameraProvider
        if (needsRebind && owner != null && view != null && cb != null && provider != null) {
            bindUseCases(
                provider = provider,
                lifecycleOwner = owner,
                previewView = view,
                onFrame = cb,
                applyBindLock = false,
            )
        }
    }

    private suspend fun triggerMeteringAt(cam: Camera, target: MeteringTarget): Boolean {
        val point = createMeteringPoint(target)
        val action = FocusMeteringAction.Builder(
            point,
            FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE,
        )
            .disableAutoCancel()
            .build()
        val future = cam.cameraControl.startFocusAndMetering(action)
        val result = awaitFuture(future, METERING_CONVERGE_TIMEOUT_MS)
        return result?.isSuccess == true
    }

    private fun createMeteringPoint(target: MeteringTarget): MeteringPoint {
        val view = boundPreviewView
        if (view != null && view.width > 0 && view.height > 0) {
            val viewCoords = CameraLockCoordinator.mapMeteringToView(
                target = target,
                viewWidth = view.width.toFloat(),
                viewHeight = view.height.toFloat(),
            )
            if (viewCoords != null) {
                return view.meteringPointFactory.createPoint(viewCoords.first, viewCoords.second)
            }
        }
        val normX = if (target.imageWidth > 0) {
            (target.imageX / target.imageWidth).coerceIn(0.05f, 0.95f)
        } else {
            0.5f
        }
        val normY = if (target.imageHeight > 0) {
            (target.imageY / target.imageHeight).coerceIn(0.05f, 0.95f)
        } else {
            0.5f
        }
        return SurfaceOrientedMeteringPointFactory(1f, 1f).createPoint(normX, normY)
    }

    private suspend fun applyLockOptionsInternal(
        camera2Control: Camera2CameraControl,
        settings: LockedCameraSettings?,
        focusDistance: Float,
        includeAwbLock: Boolean,
        includeAeLockFallback: Boolean,
    ): Boolean {
        val builder = CaptureRequestOptions.Builder()
        writeLockOptions(
            setOption = object : RequestOptionSetter {
                override fun <T : Any> set(key: CaptureRequest.Key<T>, value: T) {
                    builder.setCaptureRequestOption(key, value)
                }
            },
            settings = settings,
            focusDistance = focusDistance,
            includeAeLockFallback = includeAeLockFallback,
            includeAwbLock = includeAwbLock,
        )
        val result = awaitFuture(
            camera2Control.setCaptureRequestOptions(builder.build()),
            CAMERA2_CONTROL_TIMEOUT_MS,
        )
        return result?.isSuccess == true
    }

    private fun bindUseCases(
        provider: ProcessCameraProvider,
        lifecycleOwner: LifecycleOwner,
        previewView: PreviewView,
        onFrame: (ImageProxy) -> Unit,
        applyBindLock: Boolean,
    ) {
        provider.unbindAll()
        boundWithLockOptions = applyBindLock

        val pendingSettings = if (applyBindLock && hasManualExposure()) {
            LockedCameraSettings(
                exposureTimeNs = lockedExposureTimeNs,
                sensitivity = lockedSensitivity,
                frameDurationNs = lockedFrameDurationNs,
                focusDistance = if (focusSampled) lockedFocusDistance else 0f,
            )
        } else {
            null
        }
        val pendingFocus = if (applyBindLock && focusSampled) lockedFocusDistance else 0f

        val preview = Preview.Builder()
            .setResolutionSelector(resolutionSelector)
            .also {
                if (applyBindLock) {
                    applyCamera2LockAtBind(it, pendingSettings, pendingFocus)
                }
            }
            .build()
            .also { it.setSurfaceProvider(previewView.surfaceProvider) }

        val analysisBuilder = ImageAnalysis.Builder()
            .setResolutionSelector(resolutionSelector)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
            .setOutputImageRotationEnabled(true)
        Camera2Interop.Extender(analysisBuilder)
            .setSessionCaptureCallback(focusCaptureCallback)
        val analysis = analysisBuilder
            .also {
                if (applyBindLock) {
                    applyCamera2LockAtBind(it, pendingSettings, pendingFocus)
                }
            }
            .build()
            .also { ia ->
                ia.setAnalyzer(analysisExecutor) { image ->
                    onFrame(image)
                }
            }

        camera = provider.bindToLifecycle(
            lifecycleOwner,
            CameraSelector.DEFAULT_BACK_CAMERA,
            preview,
            analysis,
        )
    }

    private fun applyCamera2LockAtBind(
        builder: Preview.Builder,
        settings: LockedCameraSettings?,
        focusDistance: Float,
    ) {
        val ext = Camera2Interop.Extender(builder)
        writeLockOptions(
            setOption = object : RequestOptionSetter {
                override fun <T : Any> set(key: CaptureRequest.Key<T>, value: T) {
                    ext.setCaptureRequestOption(key, value)
                }
            },
            settings = settings,
            focusDistance = focusDistance,
            includeAeLockFallback = false,
            includeAwbLock = awbLockAllowed,
        )
    }

    private fun applyCamera2LockAtBind(
        builder: ImageAnalysis.Builder,
        settings: LockedCameraSettings?,
        focusDistance: Float,
    ) {
        val ext = Camera2Interop.Extender(builder)
        writeLockOptions(
            setOption = object : RequestOptionSetter {
                override fun <T : Any> set(key: CaptureRequest.Key<T>, value: T) {
                    ext.setCaptureRequestOption(key, value)
                }
            },
            settings = settings,
            focusDistance = focusDistance,
            includeAeLockFallback = false,
            includeAwbLock = awbLockAllowed,
        )
    }

    /**
     * Exposure, focus, and AWB to hold while locked.
     *
     * [includeAeLockFallback] is only safe on a session that has already metered.
     * A new session must not set [CaptureRequest.CONTROL_AE_LOCK] until then: the
     * lock freezes the sensor's unset exposure, which is nearly black.
     *
     * [includeAwbLock] must also wait for a metered/warmed session — locking AWB on
     * the first request of a fresh session freezes boot white-balance gains.
     */
    private fun writeLockOptions(
        setOption: RequestOptionSetter,
        settings: LockedCameraSettings?,
        focusDistance: Float,
        includeAeLockFallback: Boolean,
        includeAwbLock: Boolean,
    ) {
        setOption.set(
            CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
            CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF,
        )
        setOption.set(
            CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
            CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF,
        )
        if (includeAwbLock) {
            setOption.set(CaptureRequest.CONTROL_AWB_LOCK, true)
        }
        if (settings != null && settings.exposureTimeNs > 0L && settings.sensitivity > 0) {
            setOption.set(CaptureRequest.CONTROL_AE_LOCK, false)
            setOption.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            setOption.set(CaptureRequest.SENSOR_EXPOSURE_TIME, settings.exposureTimeNs)
            setOption.set(CaptureRequest.SENSOR_SENSITIVITY, settings.sensitivity)
            setOption.set(
                CaptureRequest.SENSOR_FRAME_DURATION,
                settings.frameDurationNs.coerceAtLeast(settings.exposureTimeNs),
            )
        } else if (includeAeLockFallback) {
            setOption.set(CaptureRequest.CONTROL_AE_LOCK, true)
        }
        if (focusDistance.isFinite() && focusDistance > 0f) {
            setOption.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            setOption.set(CaptureRequest.LENS_FOCUS_DISTANCE, focusDistance)
        }
    }

    private fun hasManualExposure(): Boolean = lockedExposureTimeNs > 0L && lockedSensitivity > 0

    private fun rememberConvergedExposure(cam: Camera) {
        if (hasManualExposure() || !supportsManualSensor(cam)) return
        val exposureNs = latestExposureTimeNs
        val sensitivity = latestSensitivity
        if (exposureNs <= 0L || sensitivity <= 0) return
        lockedExposureTimeNs = exposureNs
        lockedSensitivity = sensitivity
        val frameNs = latestFrameDurationNs
        lockedFrameDurationNs = if (frameNs >= exposureNs) frameNs else exposureNs
    }

    private fun supportsManualSensor(cam: Camera): Boolean {
        val caps = Camera2CameraInfo.from(cam.cameraInfo)
            .getCameraCharacteristic(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
            ?: return false
        return caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)
    }

    private interface RequestOptionSetter {
        fun <T : Any> set(key: CaptureRequest.Key<T>, value: T)
    }

    /**
     * Detaches the Activity's camera bindings without shutting down [analysisExecutor].
     * Call from `Activity.onDestroy()` so configuration changes can rebind on the surviving
     * ViewModel without throwing `RejectedExecutionException`.
     */
    fun unbind(lifecycleOwner: LifecycleOwner? = null) {
        analysisLifecycle.onActivityDestroy(lifecycleOwner) {
            boundLifecycleOwner = null
            boundPreviewView = null
            camera = null
            boundWithLockOptions = false
            cameraProvider?.unbindAll()
        }
    }

    /**
     * Permanently unbinds the camera, shuts down [analysisExecutor], and waits for any
     * in-flight analysis frame to complete. Call only from `ViewModel.onCleared()`.
     */
    fun shutdown() {
        analysisLifecycle.onViewModelCleared(
            unbindCamera = {
                boundLifecycleOwner = null
                boundPreviewView = null
                camera = null
                boundWithLockOptions = false
                cameraProvider?.unbindAll()
            },
        )
    }

    private suspend fun <T> awaitFuture(
        future: ListenableFuture<T>,
        timeoutMs: Long,
    ): Result<T>? = withTimeoutOrNull(timeoutMs) {
        suspendCancellableCoroutine { cont ->
            future.addListener(
                {
                    if (!cont.isActive) return@addListener
                    try {
                        cont.resume(Result.success(future.get()))
                    } catch (e: Exception) {
                        cont.resume(Result.failure(e))
                    }
                },
                mainExecutor,
            )
        }
    }

    private suspend fun obtainProvider(): ProcessCameraProvider = suspendCoroutine { cont ->
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener(
            {
                try {
                    cont.resume(future.get())
                } catch (e: Exception) {
                    cont.resumeWithException(e)
                }
            },
            mainExecutor,
        )
    }

    private companion object {
        const val AE_WARMUP_MS = CameraLockCoordinator.DEFAULT_AE_WARMUP_MS
        const val METERING_CONVERGE_TIMEOUT_MS = 1200L
        const val CAMERA2_CONTROL_TIMEOUT_MS = 1000L
    }
}
