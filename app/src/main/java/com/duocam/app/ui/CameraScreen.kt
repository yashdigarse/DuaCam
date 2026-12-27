package com.duocam.app.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.duocam.app.CameraViewModel
import com.duocam.app.Flash
import com.duocam.app.R
import com.duocam.app.RecState
import com.duocam.app.UiState
import com.duocam.app.camera.Lens
import com.duocam.app.core.*
import com.duocam.app.record.Mode
import kotlin.math.exp
import kotlin.math.ln

@Composable
fun DuoCamTheme(content: @Composable () -> Unit) {
    val context = LocalContext.current
    // Always dark: bright chrome around a viewfinder ruins exposure judgement.
    val colors = if (Build.VERSION.SDK_INT >= 31) dynamicDarkColorScheme(context) else darkColorScheme()
    MaterialTheme(colorScheme = colors, content = content)
}

@Composable
fun DuoCamApp(model: CameraViewModel) = DuoCamTheme {
    val context = LocalContext.current
    fun granted() = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
        PackageManager.PERMISSION_GRANTED
    var hasCamera by remember { mutableStateOf(granted()) }
    val request = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        hasCamera = granted()
    }
    val permissions = arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
    LaunchedEffect(Unit) { if (!hasCamera) request.launch(permissions) }

    Surface(Modifier.fillMaxSize(), color = Color.Black) {
        if (hasCamera) {
            CameraScreen(model)
        } else {
            Column(
                Modifier.fillMaxSize().safeDrawingPadding().padding(32.dp),
                Arrangement.Center, Alignment.CenterHorizontally,
            ) {
                Text("DuoCam needs your camera and microphone to record.", textAlign = TextAlign.Center)
                Spacer(Modifier.height(16.dp))
                Button(onClick = { request.launch(permissions) }) { Text("Allow access") }
                TextButton(onClick = {
                    context.startActivity(android.content.Intent(
                        android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        android.net.Uri.fromParts("package", context.packageName, null),
                    ))
                }) { Text("Open app settings") }
            }
        }
    }
}

@Composable
private fun CameraScreen(model: CameraViewModel) {
    val ui = model.ui
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(ui.lens, ui.wantedQuality, ui.wantedFps) { model.bind(owner) }

    val view = LocalView.current
    val recording = ui.recording != RecState.IDLE
    DisposableEffect(recording) {
        view.keepScreenOn = recording
        onDispose { view.keepScreenOn = false }
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val landscape = maxWidth > maxHeight
        Viewfinder(model, Modifier.align(Alignment.Center))

        Box(Modifier.fillMaxSize().safeDrawingPadding().padding(12.dp)) {
            // Status: timer, save formats, warnings.
            Column(
                Modifier.align(Alignment.TopCenter).padding(top = if (landscape) 0.dp else 60.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (ui.recording == RecState.RECORDING) {
                    Pill("● %02d:%02d".format(ui.seconds / 60, ui.seconds % 60), MaterialTheme.colorScheme.errorContainer)
                    if (ui.mode == Mode.MASTER_THEN_EXPORT) Pill("Both videos are made after you stop")
                } else {
                    ui.outputs?.let { Pill("16:9 ${it.landscape}  ·  9:16 ${it.portrait}") }
                }
                ui.message?.let { Pill(it, MaterialTheme.colorScheme.secondaryContainer) }
            }

            // Secondary controls: top bar in portrait, side rail in landscape.
            if (landscape) {
                Column(Modifier.align(Alignment.CenterStart), Arrangement.spacedBy(16.dp), Alignment.CenterHorizontally) {
                    FlashButton(model); QualityButton(model); FlipButton(model)
                }
            } else {
                Row(
                    Modifier.align(Alignment.TopCenter).fillMaxWidth(),
                    Arrangement.SpaceBetween, Alignment.CenterVertically,
                ) {
                    FlashButton(model); QualityButton(model); FlipButton(model)
                }
            }

            Column(
                Modifier.align(Alignment.BottomCenter).widthIn(max = 420.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(if (landscape) 4.dp else 12.dp),
            ) {
                ZoomControls(ui, model::selectPreset, model::pinch)
                // The bottom row holds the record button and nothing else.
                RecordButton(ui, model::toggleRecording)
            }
        }
    }
}

@Composable
private fun Viewfinder(model: CameraViewModel, modifier: Modifier) {
    val ui = model.ui
    val bound = ui.bound
    val shown = bound?.source?.rotated(bound.sensorDegrees)?.rotated(ui.displayDegrees) ?: Dim(3, 4)
    Box(
        modifier
            .aspectRatio(shown.width.toFloat() / shown.height)
            .pointerInput(Unit) { detectTransformGestures { _, _, zoom, _ -> if (zoom != 1f) model.pinch(zoom) } },
    ) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { context ->
                SurfaceView(context).apply {
                    holder.addCallback(object : SurfaceHolder.Callback {
                        override fun surfaceCreated(h: SurfaceHolder) = Unit
                        override fun surfaceChanged(h: SurfaceHolder, format: Int, width: Int, height: Int) =
                            model.renderer.setPreview(h.surface, Dim(width, height))
                        override fun surfaceDestroyed(h: SurfaceHolder) = model.renderer.setPreview(null, Dim(1, 1))
                    })
                }
            },
        )
        if (bound != null) FramingGuides(ui)
    }
}

/** Outlines of what each file will contain. */
@Composable
private fun FramingGuides(ui: UiState) {
    val bound = ui.bound ?: return
    val recorded = bound.source.rotated(bound.sensorDegrees).rotated(ui.deviceDegrees)
    // If the UI is not rotated with the phone, the guides must be turned to match the files.
    val turned = (ui.deviceDegrees - ui.displayDegrees) % 180 != 0
    val wide = MaterialTheme.colorScheme.primary
    val tall = MaterialTheme.colorScheme.tertiary
    Canvas(Modifier.fillMaxSize()) {
        for ((aspect, color) in listOf(16f / 9f to wide, 9f / 16f to tall)) {
            val f = cropFraction(recorded, aspect)
            val w = size.width * if (turned) f.y else f.x
            val h = size.height * if (turned) f.x else f.y
            val inset = 1.dp.toPx()
            drawRect(
                color,
                Offset((size.width - w) / 2 + inset, (size.height - h) / 2 + inset),
                Size(w - 2 * inset, h - 2 * inset),
                style = Stroke(2.dp.toPx()),
            )
        }
    }
}

@Composable
private fun Pill(text: String, color: Color = Color.Black.copy(alpha = .6f)) {
    Surface(color = color, shape = CircleShape, contentColor = Color.White) {
        Text(text, Modifier.padding(horizontal = 14.dp, vertical = 6.dp), style = MaterialTheme.typography.labelLarge,
            textAlign = TextAlign.Center)
    }
}

@Composable
private fun OverlayButton(icon: Int, label: String, enabled: Boolean, onClick: () -> Unit) {
    FilledTonalIconButton(onClick = onClick, enabled = enabled, modifier = Modifier.size(48.dp)) {
        Icon(painterResource(icon), contentDescription = label)
    }
}

@Composable
private fun FlashButton(model: CameraViewModel) {
    val ui = model.ui
    if (ui.bound?.camera?.cameraInfo?.hasFlashUnit() != true) {
        Spacer(Modifier.size(48.dp))
        return
    }
    val (icon, label) = when (ui.flash) {
        Flash.OFF -> R.drawable.ic_flash_off to "Flash off"
        Flash.AUTO -> R.drawable.ic_flash_auto to "Flash auto"
        Flash.ON -> R.drawable.ic_flash_on to "Flash on"
    }
    OverlayButton(icon, label, ui.recording != RecState.STARTING, model::cycleFlash)
}

@Composable
private fun FlipButton(model: CameraViewModel) {
    val ui = model.ui
    if (ui.bound?.hasFront == false) Spacer(Modifier.size(48.dp))
    else OverlayButton(R.drawable.ic_flip, "Switch camera", ui.recording == RecState.IDLE, model::flipCamera)
}

@Composable
private fun QualityButton(model: CameraViewModel) {
    val ui = model.ui
    val bound = ui.bound
    var open by remember { mutableStateOf(false) }
    Box {
        FilledTonalButton(onClick = { open = true }, enabled = ui.recording == RecState.IDLE && bound != null) {
            Text(bound?.let { "${it.quality.label} · ${it.fps}" } ?: "…")
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            Quality.entries.forEach { q ->
                val ok = bound?.qualities?.contains(q) == true
                DropdownMenuItem(
                    text = { Text(if (ok) q.label else "${q.label} (not supported)") },
                    enabled = ok,
                    trailingIcon = { if (bound?.quality == q) Text("✓") },
                    onClick = { model.setQuality(q); open = false },
                )
            }
            HorizontalDivider()
            bound?.frameRates?.forEach { f ->
                DropdownMenuItem(
                    text = { Text("$f fps") },
                    trailingIcon = { if (bound.fps == f) Text("✓") },
                    onClick = { model.setFps(f); open = false },
                )
            }
        }
    }
}

@Composable
private fun ZoomControls(ui: UiState, onPreset: (Float) -> Unit, onScale: (Float) -> Unit) {
    var fine by remember { mutableStateOf(false) }
    val surface = Color.Black.copy(alpha = .6f)
    AnimatedVisibility(fine && ui.zoomMax > ui.zoomMin) {
        // Log scale: every doubling gets the same travel.
        Surface(color = surface, shape = CircleShape) {
            Slider(
                value = ln(ui.zoom),
                onValueChange = { onScale(exp(it) / ui.zoom) },
                valueRange = ln(ui.zoomMin)..ln(ui.zoomMax.coerceAtLeast(ui.zoomMin + .01f)),
                modifier = Modifier.padding(horizontal = 16.dp).semantics { contentDescription = "Zoom" },
            )
        }
    }
    Surface(color = surface, shape = CircleShape) {
        Row(Modifier.padding(4.dp), Arrangement.spacedBy(4.dp), Alignment.CenterVertically) {
            val active = ui.presets.lastOrNull { ui.zoom >= it - .02f } ?: ui.presets.firstOrNull()
            ui.presets.forEach { preset ->
                val selected = preset == active
                Box(
                    Modifier
                        .size(48.dp).clip(CircleShape)
                        .background(if (selected) MaterialTheme.colorScheme.primary else Color.Transparent)
                        .clickable(role = Role.Button) { onPreset(preset) },
                    Alignment.Center,
                ) {
                    Text(
                        zoomLabel(if (selected) ui.zoom else preset),
                        color = if (selected) MaterialTheme.colorScheme.onPrimary else Color.White,
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }
            IconButton(onClick = { fine = !fine }) {
                Icon(painterResource(R.drawable.ic_tune), "Fine zoom", tint = Color.White)
            }
        }
    }
}

@Composable
private fun RecordButton(ui: UiState, onClick: () -> Unit) {
    val recording = ui.recording == RecState.RECORDING
    val busy = ui.recording == RecState.STARTING || ui.recording == RecState.STOPPING
    val inner by animateDpAsState(if (recording) 32.dp else 62.dp, label = "size")
    val corner by animateDpAsState(if (recording) 8.dp else 31.dp, label = "corner")
    Box(
        Modifier
            .size(80.dp).clip(CircleShape)
            .border(4.dp, Color.White, CircleShape)
            .clickable(enabled = !busy && ui.bound != null, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = if (recording) "Stop recording" else "Start recording" },
        Alignment.Center,
    ) {
        if (busy) CircularProgressIndicator()
        else Box(Modifier.size(inner).background(Color(0xFFE53935), RoundedCornerShape(corner)))
    }
}
