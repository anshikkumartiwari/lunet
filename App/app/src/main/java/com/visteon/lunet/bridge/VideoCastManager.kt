package com.visteon.lunet.bridge

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.math.sin

enum class VideoCastState {
    IDLE,
    PREPARING,
    CONNECTING,
    STREAMING,
    PAUSED,
    ERROR
}

/**
 * Lunet Video Cast Manager:
 * Casts local video files (or built-in HUD animation) from Android to the Waveshare
 * ESP32-S3 Touch LCD 4.3" over Wi-Fi TCP Socket on port 8888 at 320x180 RGB565.
 */
class VideoCastManager(
    private val context: Context,
    private val sendBleCommand: (String) -> Unit
) {
    private val tag = "VideoCastManager"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // Canvas Specifications matching ESP32 firmware
    companion object {
        const val FRAME_WIDTH = 320
        const val FRAME_HEIGHT = 180
        const val BYTES_PER_PIXEL = 2 // RGB565
        const val FRAME_PAYLOAD_SIZE = FRAME_WIDTH * FRAME_HEIGHT * BYTES_PER_PIXEL // 115,200 bytes
        const val DEFAULT_PORT = 8888
        const val TARGET_FPS = 12
        const val FRAME_INTERVAL_MS = 1000L / TARGET_FPS // ~83ms
    }

    private val _castState = MutableStateFlow(VideoCastState.IDLE)
    val castState: StateFlow<VideoCastState> = _castState.asStateFlow()

    private val _currentFps = MutableStateFlow(0f)
    val currentFps: StateFlow<Float> = _currentFps.asStateFlow()

    private val _progressPercent = MutableStateFlow(0f)
    val progressPercent: StateFlow<Float> = _progressPercent.asStateFlow()

    private val _videoTitle = MutableStateFlow("No Video Selected")
    val videoTitle: StateFlow<String> = _videoTitle.asStateFlow()

    private val _clusterIp = MutableStateFlow("192.168.1.100")
    val clusterIp: StateFlow<String> = _clusterIp.asStateFlow()

    private val _statusMessage = MutableStateFlow("Ready to cast")
    val statusMessage: StateFlow<String> = _statusMessage.asStateFlow()

    private var streamingJob: Job? = null
    private var activeSocket: Socket? = null
    private var isPaused = false

    // Pre-allocated frame buffers to prevent GC stutter
    private val pixelIntArray = IntArray(FRAME_WIDTH * FRAME_HEIGHT)
    private val framePayload = ByteArray(FRAME_PAYLOAD_SIZE)
    private val frameHeader = ByteArray(12).apply {
        this[0] = 'V'.code.toByte()
        this[1] = 'I'.code.toByte()
        this[2] = 'D'.code.toByte()
        this[3] = '0'.code.toByte()
        // Width: 320
        this[4] = (FRAME_WIDTH and 0xFF).toByte()
        this[5] = ((FRAME_WIDTH shr 8) and 0xFF).toByte()
        // Height: 180
        this[6] = (FRAME_HEIGHT and 0xFF).toByte()
        this[7] = ((FRAME_HEIGHT shr 8) and 0xFF).toByte()
        // Length: 115200
        this[8] = (FRAME_PAYLOAD_SIZE and 0xFF).toByte()
        this[9] = ((FRAME_PAYLOAD_SIZE shr 8) and 0xFF).toByte()
        this[10] = ((FRAME_PAYLOAD_SIZE shr 16) and 0xFF).toByte()
        this[11] = ((FRAME_PAYLOAD_SIZE shr 24) and 0xFF).toByte()
    }

    fun setClusterIp(ip: String) {
        val clean = ip.trim()
        if (clean.isNotEmpty() && clean != "DISCONNECTED") {
            _clusterIp.value = clean
            Log.i(tag, "Cluster IP updated to: $clean")
        }
    }

    fun startCasting(videoUri: Uri?, displayName: String? = null) {
        stopCasting()

        streamingJob = scope.launch {
            try {
                _castState.value = VideoCastState.PREPARING
                val ip = _clusterIp.value.trim()
                _statusMessage.value = "Connecting to $ip:$DEFAULT_PORT..."

                // 1. Notify cluster via BLE to pop up the video cast canvas
                sendBleCommand("CMD:CAST:START")
                delay(300)

                // 2. Open direct TCP socket to ESP32 Wi-Fi Server
                _castState.value = VideoCastState.CONNECTING
                val socket = Socket()
                socket.tcpNoDelay = true
                socket.sendBufferSize = 65536
                socket.connect(InetSocketAddress(ip, DEFAULT_PORT), 5000)
                activeSocket = socket
                val outputStream = socket.getOutputStream()

                _castState.value = VideoCastState.STREAMING
                _statusMessage.value = "Streaming to Cluster LCD"
                Log.i(tag, "TCP connection established to $ip:$DEFAULT_PORT")

                if (videoUri != null) {
                    streamLocalVideo(videoUri, displayName ?: "Custom Video", outputStream)
                } else {
                    streamDemoAnimation(outputStream)
                }

                _statusMessage.value = "Cast completed"
                _castState.value = VideoCastState.IDLE
            } catch (e: Exception) {
                Log.e(tag, "Video cast failed: ${e.message}", e)
                _statusMessage.value = "Cast Error: ${e.message}"
                _castState.value = VideoCastState.ERROR
            } finally {
                cleanupSocket()
            }
        }
    }

    fun startDemoCasting() {
        startCasting(null, "Lunet HUD Demo Animation")
    }

    fun togglePause() {
        isPaused = !isPaused
        _castState.value = if (isPaused) VideoCastState.PAUSED else VideoCastState.STREAMING
        _statusMessage.value = if (isPaused) "Paused" else "Streaming to Cluster LCD"
    }

    fun stopCasting() {
        streamingJob?.cancel()
        streamingJob = null
        cleanupSocket()
        sendBleCommand("CMD:CAST:STOP")
        _castState.value = VideoCastState.IDLE
        _progressPercent.value = 0f
        _currentFps.value = 0f
        _statusMessage.value = "Ready to cast"
    }

    private fun cleanupSocket() {
        try {
            activeSocket?.close()
        } catch (_: Exception) {}
        activeSocket = null
    }

    /**
     * Extracts frames from user-selected local video file (MP4, MKV, etc.)
     * and streams at TARGET_FPS in RGB565 format to ESP32.
     */
    private suspend fun streamLocalVideo(uri: Uri, name: String, out: OutputStream) {
        _videoTitle.value = name
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, uri)
            val durationStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
            val durationMs = durationStr?.toLongOrNull() ?: 30000L
            Log.i(tag, "Streaming '$name' (duration: ${durationMs / 1000}s)")

            var currentMs = 0L
            val stepMs = FRAME_INTERVAL_MS
            var frameCount = 0
            var fpsTimer = System.currentTimeMillis()

            while (scope.isActive && currentMs < durationMs) {
                if (isPaused) {
                    delay(200)
                    continue
                }

                val frameStart = System.currentTimeMillis()
                val timeUs = currentMs * 1000L

                val rawBitmap = try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                        retriever.getScaledFrameAtTime(
                            timeUs,
                            MediaMetadataRetriever.OPTION_CLOSEST,
                            FRAME_WIDTH,
                            FRAME_HEIGHT
                        )
                    } else {
                        val orig = retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST)
                        if (orig != null) Bitmap.createScaledBitmap(orig, FRAME_WIDTH, FRAME_HEIGHT, true) else null
                    }
                } catch (e: Exception) {
                    Log.w(tag, "Frame extraction error at ${currentMs}ms: ${e.message}")
                    null
                }

                if (rawBitmap != null) {
                    convertBitmapToRgb565(rawBitmap, framePayload)
                    if (rawBitmap.width != FRAME_WIDTH || rawBitmap.height != FRAME_HEIGHT) {
                        rawBitmap.recycle()
                    }

                    // Write 12-byte header + 115,200 bytes payload
                    out.write(frameHeader)
                    out.write(framePayload)
                    out.flush()

                    frameCount++
                }

                currentMs += stepMs
                _progressPercent.value = (currentMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)

                // Update FPS counter
                val now = System.currentTimeMillis()
                if (now - fpsTimer >= 1000) {
                    _currentFps.value = frameCount * 1000f / (now - fpsTimer).toFloat()
                    frameCount = 0
                    fpsTimer = now
                }

                val elapsed = System.currentTimeMillis() - frameStart
                val sleepTime = stepMs - elapsed
                if (sleepTime > 0) {
                    delay(sleepTime)
                }
            }
        } finally {
            try {
                retriever.release()
            } catch (_: Exception) {}
        }
    }

    /**
     * Generates a 12-second (150-frame) dynamic HUD animation showing
     * animated tachometer, wave forms, and cluster telemetry.
     */
    private suspend fun streamDemoAnimation(out: OutputStream) {
        _videoTitle.value = "Lunet HUD Demo Loop"
        val totalFrames = 150
        val demoBitmap = Bitmap.createBitmap(FRAME_WIDTH, FRAME_HEIGHT, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(demoBitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        var frameIdx = 0
        var fpsTimer = System.currentTimeMillis()
        var fpsCounter = 0

        while (scope.isActive && frameIdx < totalFrames) {
            if (isPaused) {
                delay(200)
                continue
            }

            val frameStart = System.currentTimeMillis()

            // Draw animated HUD background
            canvas.drawColor(Color.rgb(4, 7, 12)) // Dark automotive surface

            // Draw neon border
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 3f
            paint.color = Color.rgb(0, 229, 255) // Cyan
            canvas.drawRect(4f, 4f, FRAME_WIDTH - 4f, FRAME_HEIGHT - 4f, paint)

            // Header text
            paint.style = Paint.Style.FILL
            paint.textSize = 14f
            paint.color = Color.rgb(0, 229, 255)
            canvas.drawText("VISTEON LUNET WIRELESS CAST", 16f, 24f, paint)

            // Dynamic Speed & RPM
            val speed = (40 + 60 * sin(frameIdx * 0.08)).toInt()
            paint.textSize = 34f
            paint.color = Color.WHITE
            canvas.drawText("$speed", 16f, 74f, paint)
            paint.textSize = 14f
            paint.color = Color.rgb(130, 150, 175)
            canvas.drawText("KM/H  |  GEAR: D  |  DRIVE MODE: SPORT", 84f, 66f, paint)

            // Moving Sine Wave Visualization
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 2f
            paint.color = Color.rgb(255, 140, 0) // Orange accent
            var lastX = 16f
            var lastY = 120f
            for (x in 16 until (FRAME_WIDTH - 16) step 6) {
                val waveY = 125f + (22f * sin((x + frameIdx * 12) * 0.05f))
                canvas.drawLine(lastX, lastY, x.toFloat(), waveY, paint)
                lastX = x.toFloat()
                lastY = waveY
            }

            // Footer progress bar
            val barW = ((FRAME_WIDTH - 32) * (frameIdx.toFloat() / totalFrames.toFloat()))
            paint.style = Paint.Style.FILL
            paint.color = Color.rgb(0, 230, 118) // Emerald
            canvas.drawRect(16f, 158f, 16f + barW, 166f, paint)

            convertBitmapToRgb565(demoBitmap, framePayload)

            // Write 12-byte header + 115,200 bytes payload
            out.write(frameHeader)
            out.write(framePayload)
            out.flush()

            frameIdx++
            fpsCounter++
            _progressPercent.value = frameIdx.toFloat() / totalFrames.toFloat()

            // Update FPS counter
            val now = System.currentTimeMillis()
            if (now - fpsTimer >= 1000) {
                _currentFps.value = fpsCounter * 1000f / (now - fpsTimer).toFloat()
                fpsCounter = 0
                fpsTimer = now
            }

            val elapsed = System.currentTimeMillis() - frameStart
            val sleepTime = FRAME_INTERVAL_MS - elapsed
            if (sleepTime > 0) {
                delay(sleepTime)
            }
        }

        demoBitmap.recycle()
    }

    private fun convertBitmapToRgb565(bitmap: Bitmap, output: ByteArray) {
        val width = bitmap.width
        val height = bitmap.height
        bitmap.getPixels(pixelIntArray, 0, width, 0, 0, width, height)

        var outIdx = 0
        val count = width * height
        for (i in 0 until count) {
            val pixel = pixelIntArray[i]
            val r = (pixel shr 16) and 0xFF
            val g = (pixel shr 8) and 0xFF
            val b = pixel and 0xFF

            // RGB565: 5 bits Red, 6 bits Green, 5 bits Blue
            val rgb565 = ((r and 0xF8) shl 8) or ((g and 0xFC) shl 3) or (b shr 3)

            // Little-endian byte order for ESP32
            output[outIdx++] = (rgb565 and 0xFF).toByte()
            output[outIdx++] = ((rgb565 shr 8) and 0xFF).toByte()
        }
    }
}
