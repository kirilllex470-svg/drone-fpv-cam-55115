package com.drone.fpvcam

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.util.Size
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.net.ServerSocket
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

class MainActivity : AppCompatActivity() {

    private val latestJpeg = AtomicReference<ByteArray?>(null)
    private val cameraExecutor = Executors.newSingleThreadExecutor()
    private var serverSocket: ServerSocket? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private lateinit var statusView: TextView

    @Volatile private var running = true
    @Volatile private var frameCount = 0L

    private val requestCameraPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            startCamera()
        } else {
            statusView.text = "Нет доступа к камере"
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        statusView = TextView(this).apply {
            text = "Запуск MJPEG :8080/video..."
            textSize = 18f
            gravity = Gravity.CENTER
            setTextColor(0xFF66FCF1.toInt())
            setBackgroundColor(0xFF0B0C10.toInt())
        }
        setContentView(statusView)

        acquireWifiLock()
        startMjpegServer(port = 8080)

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            == PackageManager.PERMISSION_GRANTED
        ) {
            startCamera()
        } else {
            requestCameraPermission.launch(Manifest.permission.CAMERA)
        }
    }

    @Suppress("DEPRECATION")
    private fun acquireWifiLock() {
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        } else {
            WifiManager.WIFI_MODE_FULL_HIGH_PERF
        }
        wifiLock = wm.createWifiLock(mode, "DroneFpvCam:WifiLock").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun startCamera() {
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            val provider = providerFuture.get()
            val resolutionSelector = ResolutionSelector.Builder()
                .setResolutionStrategy(
                    ResolutionStrategy(
                        Size(1280, 720),
                        ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER
                    )
                )
                .build()

            val analysis = ImageAnalysis.Builder()
                .setResolutionSelector(resolutionSelector)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()

            analysis.setAnalyzer(cameraExecutor) { image ->
                image.use { proxy ->
                    val bitmap = proxy.toBitmap()
                    val out = ByteArrayOutputStream()
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 55, out)
                    bitmap.recycle()
                    latestJpeg.set(out.toByteArray())
                    frameCount++
                    if (frameCount % 30L == 1L) {
                        val sizeKb = out.size() / 1024
                        runOnUiThread {
                            statusView.text = "MJPEG активен (:8080/video)\nКадр #$frameCount • ${sizeKb} КБ"
                        }
                    }
                }
            }

            provider.unbindAll()
            provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, analysis)
        }, ContextCompat.getMainExecutor(this))
    }

    private fun startMjpegServer(port: Int) {
        Thread {
            try {
                serverSocket = ServerSocket(port)
                while (running) {
                    val client = try {
                        serverSocket?.accept() ?: break
                    } catch (_: Exception) {
                        break
                    }
                    Thread {
                        client.use { sock ->
                            sock.tcpNoDelay = true
                            val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (line.isEmpty()) break
                            }

                            val output = sock.getOutputStream()
                            val header = (
                                "HTTP/1.1 200 OK\r\n" +
                                "Cache-Control: no-store, no-cache\r\n" +
                                "Connection: close\r\n" +
                                "Content-Type: multipart/x-mixed-replace; boundary=frame\r\n\r\n"
                            ).toByteArray()
                            output.write(header)

                            var lastSent: ByteArray? = null
                            while (running && !sock.isClosed) {
                                val frame = latestJpeg.get()
                                if (frame != null && frame !== lastSent) {
                                    lastSent = frame
                                    val partHeader = (
                                        "--frame\r\n" +
                                        "Content-Type: image/jpeg\r\n" +
                                        "Content-Length: ${frame.size}\r\n\r\n"
                                    ).toByteArray()
                                    output.write(partHeader)
                                    output.write(frame)
                                    output.write("\r\n".toByteArray())
                                    output.flush()
                                } else {
                                    Thread.sleep(10)
                                }
                            }
                        }
                    }.start()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    statusView.text = "Ошибка порта $port: ${e.message}"
                }
            }
        }.start()
    }

    override fun onDestroy() {
        running = false
        serverSocket?.close()
        cameraExecutor.shutdown()
        if (wifiLock?.isHeld == true) wifiLock?.release()
        super.onDestroy()
    }
}
