package com.duocam.app

import android.hardware.display.DisplayManager
import android.os.Bundle
import android.view.OrientationEventListener
import android.view.Surface
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import com.duocam.app.core.snapOrientation
import com.duocam.app.ui.DuoCamApp

class MainActivity : ComponentActivity() {
    private val model: CameraViewModel by viewModels()
    private var degrees = 0

    private val orientation by lazy {
        object : OrientationEventListener(this) {
            override fun onOrientationChanged(raw: Int) {
                if (raw == ORIENTATION_UNKNOWN) return
                degrees = snapOrientation(raw, degrees)
                model.setDeviceDegrees(degrees)
            }
        }
    }

    // A 180° turn changes rotation without a configuration change, so listen to the display.
    private val displays = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(id: Int) = Unit
        override fun onDisplayRemoved(id: Int) = Unit
        override fun onDisplayChanged(id: Int) = updateDisplayRotation()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { DuoCamApp(model) }
    }

    override fun onStart() {
        super.onStart()
        orientation.enable()
        getSystemService(DisplayManager::class.java).registerDisplayListener(displays, null)
        updateDisplayRotation()
    }

    override fun onStop() {
        model.stop()
        orientation.disable()
        getSystemService(DisplayManager::class.java).unregisterDisplayListener(displays)
        super.onStop()
    }

    private fun updateDisplayRotation() {
        // Activity.getDisplay() is API 30.
        @Suppress("DEPRECATION")
        val rotation = (if (android.os.Build.VERSION.SDK_INT >= 30) display else windowManager.defaultDisplay)?.rotation ?: Surface.ROTATION_0
        model.setDisplayDegrees((360 - rotation * 90) % 360)
    }
}
