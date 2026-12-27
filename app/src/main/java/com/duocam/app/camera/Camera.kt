package com.duocam.app.camera

import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.util.Range
import android.util.Size
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.lifecycle.awaitInstance
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.duocam.app.core.Dim
import com.duocam.app.core.Quality
import com.duocam.app.core.pickSource
import com.duocam.app.core.planOutputs
import com.duocam.app.record.Renderer
import kotlin.math.abs

enum class Lens { MAIN, ULTRA_WIDE, FRONT }

class Bound(
    val camera: Camera,
    val source: Dim,
    val sensorDegrees: Int,
    val qualities: List<Quality>,
    val quality: Quality,
    val frameRates: List<Int>,
    val fps: Int,
    /** Multiplier from this camera's zoom ratio to the number shown on screen. */
    val lensFactor: Float,
    /** Set when 0.5× exists only as a separate camera rather than in the main zoom range. */
    val separateWide: Float?,
    val hasFront: Boolean,
)

@OptIn(ExperimentalCamera2Interop::class)
class CameraSource(private val context: Context, private val renderer: Renderer) {
    private var provider: ProcessCameraProvider? = null

    /** Used by the "auto" torch decision. */
    @Volatile var lowLight = false
        private set

    suspend fun bind(owner: LifecycleOwner, lens: Lens, wantedQuality: Quality, wantedFps: Int): Bound {
        val provider = provider ?: ProcessCameraProvider.awaitInstance(context).also { this.provider = it }
        val front = lens == Lens.FRONT
        val mainSelector = if (front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
        val infos = provider.availableCameraInfos
        val main = mainSelector.filter(infos).first()
        val wide: CameraInfo? = if (front) null else infos
            .filter { it.lensFacing == CameraSelector.LENS_FACING_BACK && it !== main }
            .filter { it.intrinsicZoomRatio in 0.1f..0.9f }
            .minByOrNull { it.intrinsicZoomRatio }
            ?.takeIf { (main.zoomState.value?.minZoomRatio ?: 1f) >= 0.95f }
        val useWide = lens == Lens.ULTRA_WIDE && wide != null
        val info = if (useWide) wide!! else main
        val selector = if (useWide) {
            CameraSelector.Builder().addCameraFilter { list -> list.filter { it === info } }.build()
        } else mainSelector

        val c2 = Camera2CameraInfo.from(info)
        val map = c2.getCameraCharacteristic(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
        val sensor = c2.getCameraCharacteristic(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val ranges = c2.getCameraCharacteristic(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES).orEmpty()
        val sizes = map.getOutputSizes(SurfaceTexture::class.java).orEmpty()
            .map { Dim(it.width, it.height) }
            .filter { d ->
                val r = d.width.toFloat() / d.height
                abs(r - 4f / 3f) < .02f || abs(r - 16f / 9f) < .02f
            }

        fun candidates(fps: Int) = sizes.filter {
            val ns = map.getOutputMinFrameDuration(SurfaceTexture::class.java, Size(it.width, it.height))
            ns <= 0 || ns <= 1_000_000_000L / fps + 500_000
        }
        fun supports(q: Quality, fps: Int): Boolean {
            val source = pickSource(candidates(fps), q) ?: return false
            val o = planOutputs(source.rotated(sensor), q)
            return q == Quality.HD || maxOf(o.landscape.shortSide, o.portrait.shortSide) >= q.shortSide
        }

        val rates = listOf(24, 30, 60).filter { f -> ranges.any { it.upper == f } }.ifEmpty { listOf(30) }
        val fps = if (wantedFps in rates) wantedFps else rates.minBy { abs(it - 30) }
        val qualities = Quality.entries.filter { supports(it, fps) }.ifEmpty { listOf(Quality.HD) }
        val quality = if (wantedQuality in qualities) wantedQuality else qualities.last()
        val source = pickSource(candidates(fps), quality) ?: pickSource(sizes, quality) ?: Dim(1280, 960)
        // Prefer a fixed range (stable frame pacing); otherwise the one with the highest floor.
        val range: Range<Int>? = ranges.filter { it.upper == fps }.maxByOrNull { it.lower }

        val builder = Preview.Builder().setResolutionSelector(
            ResolutionSelector.Builder()
                .setAllowedResolutionMode(ResolutionSelector.PREFER_HIGHER_RESOLUTION_OVER_CAPTURE_RATE)
                .setResolutionFilter { supported, _ ->
                    supported.sortedBy { abs(it.width.toLong() * it.height - source.area) +
                        if (it.width == source.width && it.height == source.height) -1L else 0L }
                }
                .build()
        )
        val extender = Camera2Interop.Extender(builder)
        if (range != null) extender.setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, range)
        extender.setSessionCaptureCallback(object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(s: CameraCaptureSession, q: CaptureRequest, r: TotalCaptureResult) {
                val iso = r.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0
                val needs = r.get(CaptureResult.CONTROL_AE_STATE) == CameraMetadata.CONTROL_AE_STATE_FLASH_REQUIRED
                lowLight = needs || iso >= 800
            }
        })

        val preview = builder.build()
        var actual = source
        val ready = kotlinx.coroutines.CompletableDeferred<Unit>()
        preview.setSurfaceProvider(ContextCompat.getMainExecutor(context)) { request ->
            actual = Dim(request.resolution.width, request.resolution.height)
            renderer.front = front
            renderer.sensorDegrees = sensor
            renderer.createInput(actual) { surface ->
                request.provideSurface(surface, ContextCompat.getMainExecutor(context)) {
                    renderer.releaseInput(surface)
                }
            }
            ready.complete(Unit)
        }

        provider.unbindAll()
        val camera = provider.bindToLifecycle(owner, selector, preview)
        // The surface request arrives once the activity is started.
        ready.await()

        return Bound(
            camera = camera, source = actual, sensorDegrees = sensor,
            qualities = qualities, quality = quality, frameRates = rates, fps = fps,
            lensFactor = if (useWide) wide!!.intrinsicZoomRatio else 1f,
            separateWide = wide?.intrinsicZoomRatio,
            hasFront = CameraSelector.DEFAULT_FRONT_CAMERA.filter(infos).isNotEmpty(),
        )
    }

    fun unbind() { provider?.unbindAll() }
}
