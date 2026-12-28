package com.drone.fpvcam

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import android.util.Size
import android.view.Surface
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

class StreamService : Service(), LifecycleOwner {

    private val lifecycleRegistry = LifecycleRegistry(this)
    override val lifecycle: Lifecycle get() = lifecycleRegistry

    private val cameraExecutor = Executors.newSingleThreadExecutor()
    private val viewerAddr = AtomicReference<InetAddress?>(null)

    private var encoder: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var cmdSocket: DatagramSocket? = null
    private var videoSocket: DatagramSocket? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var camera: Camera? = null

    @Volatile private var running = true
    @Volatile private var codecConfig: ByteArray = ByteArray(0)

    override fun onCreate() {
        super.onCreate()
        lifecycleRegistry.currentState = Lifecycle.State.CREATED
        startInForeground()
        acquireLocks()
        startCommandListener(5601)
        startH264Pipeline()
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
            .setContentText("H.264 LR UDP :5600 активен")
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
    private fun startCommandListener(port: Int) {
        Thread {
            try {
                val sock = DatagramSocket(port)
                cmdSocket = sock
                val buf = ByteArray(128)
                while (running && !sock.isClosed) {
                    val pkt = DatagramPacket(buf, buf.size)
                    sock.receive(pkt)
                    val msg = String(pkt.data, 0, pkt.length).trim()
                    if (msg == "HELLO") {
                        viewerAddr.set(pkt.address)
                    } else if (msg.startsWith("ZOOM:")) {
                        val raw = msg.substringAfter("ZOOM:").toFloatOrNull() ?: 1.0f
                        ContextCompat.getMainExecutor(this).execute {
                            val zs = camera?.cameraInfo?.zoomState?.value
                            val minZ = zs?.minZoomRatio ?: 1.0f
                            val maxZ = zs?.maxZoomRatio ?: 4.0f
                            camera?.cameraControl?.setZoomRatio(raw.coerceIn(minZ, maxZ))
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }.start()
    }

    private fun startH264Pipeline() {
        val fmt = MediaFormat.createVideoFormat("video/avc", 1280, 720).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, 1_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, 30)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                setInteger(MediaFormat.KEY_LATENCY, 0)
            }
        }

        val codec = MediaCodec.createEncoderByType("video/avc")
        codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val surface = codec.createInputSurface()
        codec.start()
        encoder = codec
        inputSurface = surface

        startUdpSender(codec, 5600)

        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            val provider = providerFuture.get()
            val res = ResolutionSelector.Builder()
                .setResolutionStrategy(
                    ResolutionStrategy(
                        Size(1280, 720),
                        ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER
                    )
                )
                .build()

            val preview = Preview.Builder()
                .setResolutionSelector(res)
                .build()
            preview.setSurfaceProvider(cameraExecutor) { request ->
                request.provideSurface(surface, cameraExecutor) {}
            }

            provider.unbindAll()
            camera = provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview)
        }, ContextCompat.getMainExecutor(this))
    }

    private fun startUdpSender(codec: MediaCodec, targetPort: Int) {
        Thread {
            try {
                val sock = DatagramSocket().apply {
                    trafficClass = 0xB8
                }
                videoSocket = sock
                val info = MediaCodec.BufferInfo()
                val maxChunk = 900
                val syncParams = Bundle().apply {
                    putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                }
                var frameId = 0
                var lastSyncMs = System.currentTimeMillis()

                while (running) {
                    val now = System.currentTimeMillis()
                    if (now - lastSyncMs >= 350L) {
                        lastSyncMs = now
                        try { codec.setParameters(syncParams) } catch (_: Exception) {}
                    }

                    val outIdx = codec.dequeueOutputBuffer(info, 10_000L)
                    if (outIdx < 0) continue
                    val outBuf = codec.getOutputBuffer(outIdx)
                    if (outBuf != null && info.size > 0) {
                        outBuf.position(info.offset)
                        outBuf.limit(info.offset + info.size)
                        val chunk = ByteArray(info.size)
                        outBuf.get(chunk)

                        val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                        val isKey = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0

                        if (isConfig) {
                            codecConfig = chunk
                        } else {
                            val payload = if (isKey && codecConfig.isNotEmpty()) {
                                codecConfig + chunk
                            } else {
                                chunk
                            }
                            val dst = viewerAddr.get()
                            if (dst != null) {
                                frameId++
                                val total = (payload.size + maxChunk - 1) / maxChunk
                                val copies = if (isKey) 2 else 1
                                for (c in 0 until copies) {
                                    for (i in 0 until total) {
                                        val start = i * maxChunk
                                        val len = minOf(maxChunk, payload.size - start)
                                        val pktBuf = ByteBuffer.allocate(8 + len)
                                        pktBuf.putInt(frameId)
                                        pktBuf.putShort(i.toShort())
                                        pktBuf.putShort(total.toShort())
                                        pktBuf.put(payload, start, len)
                                        val raw = pktBuf.array()
                                        sock.send(DatagramPacket(raw, raw.size, dst, targetPort))
                                    }
                                    if (c == 0 && copies > 1) {
                                        Thread.sleep(1L)
                                    }
                                }
                            }
                        }
                    }
                    codec.releaseOutputBuffer(outIdx, false)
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
        cmdSocket?.close()
        videoSocket?.close()
        try { encoder?.stop() } catch (_: Exception) {}
        try { encoder?.release() } catch (_: Exception) {}
        inputSurface?.release()
        cameraExecutor.shutdown()
        if (wifiLock?.isHeld == true) wifiLock?.release()
        if (wakeLock?.isHeld == true) wakeLock?.release()
        super.onDestroy()
    }
}
