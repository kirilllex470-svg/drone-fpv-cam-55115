package com.drone.fpvcam

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Size
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

class StreamService : Service(), LifecycleOwner {

    private val lifecycleRegistry = LifecycleRegistry(this)
    override val lifecycle: Lifecycle get() = lifecycleRegistry

    private val latestJpeg = AtomicReference<ByteArray?>(null)
    private val cameraExecutor = Executors.newSingleThreadExecutor()
    private var serverSocket: ServerSocket? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var camera: Camera? = null

    @Volatile private var running = true
    @Volatile private var lastEncodeMs = 0L

    override fun onCreate() {
        super.onCreate()
        lifecycleRegistry.currentState = Lifecycle.State.CREATED
        startInForeground()
        acquireLocks()
        startHttpServer(8080)
        startCamera()
        lifecycleRegistry.currentState = Lifecycle.State.STARTED
        lifecycleRegistry.currentState = Lifecycle.State.RESUMED
    }

    private fun startInForeground() {
        val channelId = "fpv_stream_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val ch = NotificationChannel(channelId, "Drone FPV Stream", NotificationManager.IMPORTANCE_LOW)
            nm.createNotificationChannel(ch)
        }
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, channelId)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        val notif = builder
            .setContentTitle("Drone FPV Cam работает")
            .setContentText("Поток :8080/video активен")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(1, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA)
        } else {
            startForeground(1, notif)
        }
    }

    @Suppress("DEPRECATION")
    private fun acquireLocks() {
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
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DroneFpvCam:CpuLock").apply {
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
                    val now = System.currentTimeMillis()
                    if (now - lastEncodeMs < 80L) return@use
                    lastEncodeMs = now

                    val bitmap = proxy.toBitmap()
                    val out = ByteArrayOutputStream()
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 75, out)
                    bitmap.recycle()
                    latestJpeg.set(out.toByteArray())
                }
            }

            provider.unbindAll()
            camera = provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, analysis)
        }, ContextCompat.getMainExecutor(this))
    }

    private fun startHttpServer(port: Int) {
        Thread {
            try {
                serverSocket = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(port))
                }
                while (running) {
                    val client = try {
                        serverSocket?.accept() ?: break
                    } catch (_: Exception) {
                        break
                    }
                    Thread {
                        client.use { sock ->
                            sock.tcpNoDelay = true
                            sock.sendBufferSize = 16 * 1024
                            val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
                            val requestLine = reader.readLine() ?: return@use
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (line.isEmpty()) break
                            }

                            val output = sock.getOutputStream()
                            if (requestLine.startsWith("GET /zoom")) {
                                val raw = Regex("v=([0-9.]+)").find(requestLine)?.groupValues?.get(1)?.toFloatOrNull() ?: 1.0f
                                ContextCompat.getMainExecutor(this).execute {
                                    val zoomState = camera?.cameraInfo?.zoomState?.value
                                    val minZ = zoomState?.minZoomRatio ?: 1.0f
                                    val maxZ = zoomState?.maxZoomRatio ?: 4.0f
                                    camera?.cameraControl?.setZoomRatio(raw.coerceIn(minZ, maxZ))
                                }
                                val ok = "HTTP/1.1 200 OK\r\nAccess-Control-Allow-Origin: *\r\nContent-Length: 2\r\nConnection: close\r\n\r\nOK"
                                output.write(ok.toByteArray())
                                output.flush()
                                return@use
                            }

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
            } catch (_: Exception) {
            }
        }.start()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        running = false
        lifecycleRegistry.currentState = Lifecycle.State.DESTROYED
        serverSocket?.close()
        cameraExecutor.shutdown()
        if (wifiLock?.isHeld == true) wifiLock?.release()
        if (wakeLock?.isHeld == true) wakeLock?.release()
        super.onDestroy()
    }
}
