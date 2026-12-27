package com.duocam.app

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import android.os.PowerManager
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.viewModelScope
import com.duocam.app.camera.Bound
import com.duocam.app.camera.CameraSource
import com.duocam.app.camera.Lens
import com.duocam.app.core.Outputs
import com.duocam.app.core.Quality
import com.duocam.app.core.planOutputs
import com.duocam.app.core.zoomPresets
import com.duocam.app.record.ExportQueue
import com.duocam.app.record.Gallery
import com.duocam.app.record.Mode
import com.duocam.app.record.Recorder
import com.duocam.app.record.Renderer
import java.util.concurrent.Executors
import kotlin.math.exp
import kotlin.math.ln
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class Flash { OFF, AUTO, ON }
enum class RecState { IDLE, STARTING, RECORDING, STOPPING }

data class UiState(
    val lens: Lens = Lens.MAIN,
    val wantedQuality: Quality = Quality.FHD,
    val wantedFps: Int = 30,
    val bound: Bound? = null,
    val flash: Flash = Flash.OFF,
    val zoom: Float = 1f,
    val zoomMin: Float = 1f,
    val zoomMax: Float = 1f,
    val recording: RecState = RecState.IDLE,
    val mode: Mode? = null,
    val seconds: Long = 0,
    val deviceDegrees: Int = 0,
    val displayDegrees: Int = 0,
    val message: String? = null,
) {
    val presets: List<Float>
        get() {
            val base = zoomPresets(zoomMin, zoomMax)
            val wide = bound?.separateWide
            return if (wide != null && zoomMin > wide + .01f) listOf(wide) + base else base
        }
    val outputs: Outputs?
        get() = bound?.let { planOutputs(it.source.rotated(it.sensorDegrees).rotated(deviceDegrees), it.quality) }
}

class CameraViewModel(app: Application) : AndroidViewModel(app) {
    var ui by mutableStateOf(UiState())
        private set

    val renderer = Renderer()
    private val gallery = Gallery(app)
    private val exports = ExportQueue(app, gallery, viewModelScope)
    private val recorder = Recorder(app, renderer, gallery, exports)
    private val camera = CameraSource(app, renderer)
    private val io = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private var ticker: Job? = null
    private var zoomAnimation: Job? = null
    private var pendingZoom: Float? = null
    private var stopRequested = false

    private val power = app.getSystemService(PowerManager::class.java)
    private val thermal = PowerManager.OnThermalStatusChangedListener(::onThermal)

    init {
        power.addThermalStatusListener(ContextCompat.getMainExecutor(app), thermal)
        exports.resume { show(it) }
    }

    suspend fun bind(owner: LifecycleOwner) {
        if (ui.recording != RecState.IDLE) return
        try {
            val bound = camera.bind(owner, ui.lens, ui.wantedQuality, ui.wantedFps)
            val state = bound.camera.cameraInfo.zoomState.value
            val min = (state?.minZoomRatio ?: 1f) * bound.lensFactor
            val max = ((state?.maxZoomRatio ?: 1f) * bound.lensFactor).coerceAtMost(30f)
            ui = ui.copy(bound = bound, zoomMin = min, zoomMax = max)
            setZoom(pendingZoom ?: 1f)
            pendingZoom = null
            bound.camera.cameraControl.enableTorch(ui.flash == Flash.ON && bound.camera.cameraInfo.hasFlashUnit())
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            show("Camera unavailable: ${e.message}")
        }
    }

    fun setZoom(ratio: Float) {
        val bound = ui.bound ?: return
        val clamped = ratio.coerceIn(ui.zoomMin, ui.zoomMax)
        bound.camera.cameraControl.setZoomRatio(clamped / bound.lensFactor)
        ui = ui.copy(zoom = clamped)
    }

    fun pinch(factor: Float) {
        zoomAnimation?.cancel()
        setZoom(ui.zoom * factor)
    }

    /** Quick-tap presets glide in log space, so 1→2 feels as fast as 2→4. */
    fun selectPreset(target: Float) {
        val bound = ui.bound ?: return
        val wide = bound.separateWide
        if (wide != null) {
            val needed = if (target < .95f) Lens.ULTRA_WIDE else Lens.MAIN
            val current = if (ui.lens == Lens.ULTRA_WIDE) Lens.ULTRA_WIDE else Lens.MAIN
            if (needed != current) {
                if (ui.recording == RecState.IDLE) {
                    pendingZoom = target
                    ui = ui.copy(lens = needed)
                } else if (target < ui.zoomMin) {
                    show("0.5× on this phone needs a lens switch. Stop recording first.")
                }
                if (ui.recording == RecState.IDLE) return
            }
        }
        zoomAnimation?.cancel()
        zoomAnimation = viewModelScope.launch {
            val from = ln(ui.zoom)
            val to = ln(target.coerceIn(ui.zoomMin, ui.zoomMax))
            for (i in 1..15) {
                val t = i / 15f
                setZoom(exp(from + (to - from) * t * t * (3 - 2 * t)))
                delay(16)
            }
        }
    }

    fun flipCamera() {
        if (ui.recording == RecState.IDLE) ui = ui.copy(lens = if (ui.lens == Lens.FRONT) Lens.MAIN else Lens.FRONT)
    }

    fun setQuality(q: Quality) { ui = ui.copy(wantedQuality = q) }
    fun setFps(f: Int) { ui = ui.copy(wantedFps = f) }

    fun cycleFlash() {
        val next = Flash.entries[(ui.flash.ordinal + 1) % Flash.entries.size]
        ui = ui.copy(flash = next)
        ui.bound?.camera?.cameraControl?.enableTorch(next == Flash.ON)
    }

    fun setDeviceDegrees(d: Int) {
        // Outputs are locked for the duration of a clip.
        if (ui.recording == RecState.IDLE && d != ui.deviceDegrees) ui = ui.copy(deviceDegrees = d)
    }

    fun setDisplayDegrees(d: Int) {
        renderer.displayDegrees = d
        ui = ui.copy(displayDegrees = d)
    }

    fun toggleRecording() {
        when (ui.recording) {
            RecState.IDLE -> start()
            RecState.RECORDING -> stop()
            else -> Unit
        }
    }

    private fun start() {
        val bound = ui.bound ?: return
        val status = power.currentThermalStatus
        if (status >= PowerManager.THERMAL_STATUS_SEVERE && (bound.quality == Quality.UHD || bound.fps > 30)) {
            show("Phone is too hot for this quality. Pick 1080p30 or let it cool.")
            return
        }
        val hasMic = ContextCompat.checkSelfPermission(getApplication(), Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        stopRequested = false
        exports.pause() // free the codecs for the camera
        ui = ui.copy(recording = RecState.STARTING, seconds = 0, message = null)
        if (ui.flash == Flash.AUTO && camera.lowLight) bound.camera.cameraControl.enableTorch(true)
        val degrees = ui.deviceDegrees
        viewModelScope.launch {
            try {
                val mode = withContext(io) {
                    recorder.start(bound.source, bound.quality, bound.fps, degrees, hasMic) {
                        viewModelScope.launch {
                            recorder.markUnreliable()
                            stop("Recording stopped: the video encoder failed. A safer mode will be used next time.")
                        }
                    }
                }
                ui = ui.copy(
                    recording = RecState.RECORDING,
                    mode = mode,
                    message = if (hasMic) null else "Recording without sound (microphone not allowed)",
                )
                tick()
                if (stopRequested) stop()
            } catch (e: Exception) {
                ui = ui.copy(recording = RecState.IDLE)
                restoreTorch()
                exports.resume { show(it) }
                show(e.message ?: "Couldn't start recording")
            }
        }
    }

    private fun tick() {
        val began = SystemClock.elapsedRealtime()
        ticker = viewModelScope.launch {
            var lastCheck = 0L
            while (isActive) {
                val now = SystemClock.elapsedRealtime()
                ui = ui.copy(seconds = (now - began) / 1000)
                if (now - lastCheck >= 2000) {
                    lastCheck = now
                    withContext(io) { recorder.limitReached() }?.let { stop(it) }
                }
                delay(200)
            }
        }
    }

    fun stop(reason: String? = null) {
        if (ui.recording == RecState.STARTING) stopRequested = true
        if (ui.recording != RecState.RECORDING) return
        ui = ui.copy(recording = RecState.STOPPING, message = reason ?: ui.message)
        ticker?.cancel()
        viewModelScope.launch {
            // A file must be finalised even if the screen goes away meanwhile.
            val result = withContext(NonCancellable + io) { runCatching { recorder.stop() } }
            ui = ui.copy(recording = RecState.IDLE, mode = null, message = reason)
            restoreTorch()
            if (result.isFailure) show("Couldn't save the last recording")
            exports.resume { show(it) }
        }
    }

    private fun restoreTorch() {
        ui.bound?.camera?.cameraControl?.enableTorch(ui.flash == Flash.ON)
    }

    private fun onThermal(status: Int) {
        when {
            status >= PowerManager.THERMAL_STATUS_CRITICAL -> stop("Recording stopped to let the phone cool down")
            status >= PowerManager.THERMAL_STATUS_SEVERE -> {
                if ((ui.bound?.fps ?: 30) > 30) renderer.frameStride = 2
                show("Phone is hot. Quality may be reduced.")
            }
        }
    }

    fun show(text: String) {
        ui = ui.copy(message = text)
        viewModelScope.launch {
            delay(5000)
            if (ui.message == text) ui = ui.copy(message = null)
        }
    }

    override fun onCleared() {
        power.removeThermalStatusListener(thermal)
        camera.unbind()
        if (ui.recording == RecState.RECORDING) io.executor.execute { recorder.stop() }
        io.close()
    }
}
