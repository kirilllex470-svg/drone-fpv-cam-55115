package com.drone.fpvcam

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private lateinit var statusView: TextView
    private var stealthDim = false

    private val requestPermissions = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        if (result[Manifest.permission.CAMERA] == true) {
            launchStreamService()
        } else {
            statusView.text = "Нет доступа к камере"
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        statusView = TextView(this).apply {
            text = "Запуск потока..."
            textSize = 18f
            gravity = Gravity.CENTER
            setTextColor(0xFF66FCF1.toInt())
            setBackgroundColor(0xFF000000.toInt())
            setOnClickListener { toggleStealthScreen() }
        }
        setContentView(statusView)

        val needed = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.CAMERA)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }

        if (needed.isEmpty()) {
            launchStreamService()
        } else {
            requestPermissions.launch(needed.toTypedArray())
        }
    }

    private fun launchStreamService() {
        ContextCompat.startForegroundService(this, Intent(this, StreamService::class.java))
        updateScreenText()
    }

    private fun toggleStealthScreen() {
        stealthDim = !stealthDim
        val lp = window.attributes
        lp.screenBrightness = if (stealthDim) 0.01f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        window.attributes = lp
        updateScreenText()
    }

    private fun updateScreenText() {
        statusView.text = if (stealthDim) {
            ""
        } else {
            "MJPEG активен (:8080/video)\nНажмите на экран для темного режима"
        }
    }
}
