package com.miraitowa.uaudiorecorder

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.MediaStore
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

class AudioCaptureService : Service() {
    companion object {
        const val ACTION_STOP = "com.miraitowa.uaudiorecorder.STOP"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_UID = "target_uid"
        const val EXTRA_APP_LABEL = "target_app_label"
        private const val CHANNEL_ID = "uaudio_capture"
        private const val NOTIFICATION_ID = 41
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var projection: MediaProjection? = null
    private var recorder: AudioRecord? = null
    private var captureThread: Thread? = null
    @Volatile private var recording = false
    private var rawFile: File? = null
    @Volatile private var dataBytes = 0L
    private val sampleRate = 44100
    private val channelCount = 1
    private val bytesPerSample = 2

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            finishCapture()
            return START_NOT_STICKY
        }
        if (recording) return START_NOT_STICKY

        createNotificationChannel()
        val notification = buildNotification("正在准备单应用录音…")
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
        @Suppress("DEPRECATION")
        val resultData = intent?.getParcelableExtra<Intent>(EXTRA_RESULT_DATA)
        val uid = intent?.getIntExtra(EXTRA_UID, -1) ?: -1
        val label = intent?.getStringExtra(EXTRA_APP_LABEL) ?: "目标应用"
        if (resultData == null || uid < 0) {
            stopSelf()
            return START_NOT_STICKY
        }

        try {
            val manager = getSystemService(MediaProjectionManager::class.java)
            val activeProjection = manager.getMediaProjection(resultCode, resultData)
            projection = activeProjection
            activeProjection.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    finishCapture()
                }
            }, mainHandler)

            val config = AudioPlaybackCaptureConfiguration.Builder(activeProjection)
                .addMatchingUid(uid)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .build()
            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(sampleRate)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                .build()
            val minBuffer = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            if (minBuffer <= 0) throw IllegalStateException("设备不支持所需音频格式")
            val audioRecord = AudioRecord.Builder()
                .setAudioFormat(format)
                .setBufferSizeInBytes(maxOf(minBuffer * 2, 8192))
                .setAudioPlaybackCaptureConfig(config)
                .build()
            if (audioRecord.state != AudioRecord.STATE_INITIALIZED) {
                audioRecord.release()
                throw IllegalStateException("音频录制器初始化失败")
            }

            val file = File(cacheDir, "capture-${System.currentTimeMillis()}.wav")
            RandomAccessFile(file, "rw").use { it.write(ByteArray(44)) }
            rawFile = file
            dataBytes = 0
            recorder = audioRecord
            audioRecord.startRecording()
            recording = true
            updateNotification("正在仅捕获：$label")
            captureThread = thread(name = "SingleAppAudioCapture") {
                val buffer = ByteArray(8192)
                try {
                    FileOutputStream(file, true).use { output ->
                        while (recording) {
                            val count = audioRecord.read(buffer, 0, buffer.size)
                            if (count > 0) {
                                output.write(buffer, 0, count)
                                dataBytes += count
                            } else if (count < 0) {
                                mainHandler.post { finishCapture() }
                                break
                            }
                        }
                        output.flush()
                    }
                } catch (_: Exception) {
                    mainHandler.post { finishCapture() }
                }
            }
        } catch (e: Exception) {
            updateNotification("启动失败：${e.message ?: "系统不允许捕获"}")
            projection?.stop()
            projection = null
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun finishCapture() {
        if (!recording && recorder == null && projection == null) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        recording = false
        try { recorder?.stop() } catch (_: Exception) {}
        try { captureThread?.join(1200) } catch (_: Exception) {}
        captureThread = null
        recorder?.release()
        recorder = null

        val file = rawFile
        if (file != null && dataBytes > 0) {
            try {
                writeWavHeader(file, dataBytes)
                val saved = publishRecording(file)
                if (saved != null) {
                    updateNotification("本地已保存，正在上传云端…")
                    uploadRecording(file)
                } else {
                    updateNotification("录音完成，但本地保存失败")
                }
            } catch (e: Exception) {
                updateNotification("保存失败：${e.message}")
            }
        } else if (file != null) {
            updateNotification("没有捕获到音频；请确认目标应用允许捕获且正在播放")
        }
        rawFile?.delete()
        rawFile = null
        val oldProjection = projection
        projection = null
        try { oldProjection?.stop() } catch (_: Exception) {}
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun uploadRecording(file: File) {
        thread(name = "UAudioCloudUpload") {
            try {
                val prefs = getSharedPreferences("u_audio_session", MODE_PRIVATE)
                val token = prefs.getString("access_token", null)
                    ?: throw IllegalStateException("没有云端登录令牌，请打开应用联网后重试")
                val boundary = "----UAudioBoundary${System.currentTimeMillis()}"
                val connection = (URL("https://mqmwcmtlzmzueubkhrzr.supabase.co/functions/v1/upload-audio").openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    connectTimeout = 20000
                    readTimeout = 60000
                    setRequestProperty("apikey", "sb_publishable_hLlwHOexTHUAngmZhwiA3g_xSEvADS_")
                    setRequestProperty("Authorization", "Bearer $token")
                    setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
                }
                connection.outputStream.use { output ->
                    output.write("--$boundary\\r\\n".toByteArray())
                    output.write("Content-Disposition: form-data; name=\\"file\\"; filename=\\"recording.wav\\"\\r\\n".toByteArray())
                    output.write("Content-Type: audio/wav\\r\\n\\r\\n".toByteArray())
                    FileInputStream(file).use { it.copyTo(output) }
                    output.write("\\r\\n--$boundary--\\r\\n".toByteArray())
                }
                val statusCode = connection.responseCode
                val stream = if (statusCode in 200..299) connection.inputStream else connection.errorStream
                val response = stream?.bufferedReader()?.use { it.readText() } ?: ""
                if (statusCode in 200..299) {
                    updateNotification("录音已保存并上传云端")
                } else {
                    updateNotification("本地已保存，云端上传失败：HTTP $statusCode")
                    android.util.Log.e("UAudioUpload", response)
                }
                connection.disconnect()
            } catch (e: Exception) {
                updateNotification("本地已保存，云端上传失败：${e.message ?: "网络错误"}")
                android.util.Log.e("UAudioUpload", "Upload failed", e)
            }
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(CHANNEL_ID, "U Audio Recorder", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(message: String): Notification {
        val stopIntent = Intent(this, AudioCaptureService::class.java).setAction(ACTION_STOP)
        val stopPending = PendingIntent.getService(this, 1, stopIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL_ID) else Notification.Builder(this)
        return builder
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("U Audio Recorder")
            .setContentText(message)
            .setOngoing(true)
            .addAction(android.R.drawable.ic_media_pause, "停止录音", stopPending)
            .build()
    }

    private fun updateNotification(message: String) {
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification(message))
    }

    private fun writeWavHeader(file: File, length: Long) {
        val byteRate = sampleRate * channelCount * bytesPerSample
        RandomAccessFile(file, "rw").use { raf ->
            raf.seek(0)
            raf.writeBytes("RIFF"); writeIntLE(raf, (36 + length).toInt())
            raf.writeBytes("WAVE"); raf.writeBytes("fmt "); writeIntLE(raf, 16)
            writeShortLE(raf, 1); writeShortLE(raf, channelCount); writeIntLE(raf, sampleRate)
            writeIntLE(raf, byteRate); writeShortLE(raf, channelCount * bytesPerSample)
            writeShortLE(raf, 16); raf.writeBytes("data"); writeIntLE(raf, length.toInt())
        }
    }

    private fun writeIntLE(raf: RandomAccessFile, value: Int) {
        raf.write(value and 255); raf.write((value shr 8) and 255)
        raf.write((value shr 16) and 255); raf.write((value shr 24) and 255)
    }

    private fun writeShortLE(raf: RandomAccessFile, value: Int) {
        raf.write(value and 255); raf.write((value shr 8) and 255)
    }

    private fun publishRecording(source: File): Uri? {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val values = ContentValues().apply {
            put(MediaStore.Audio.Media.DISPLAY_NAME, "UAudio-$stamp.wav")
            put(MediaStore.Audio.Media.MIME_TYPE, "audio/wav")
            put(MediaStore.Audio.Media.RELATIVE_PATH, Environment.DIRECTORY_MUSIC + "/UAudioRecorder")
            put(MediaStore.Audio.Media.IS_PENDING, 1)
        }
        val uri = contentResolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        try {
            contentResolver.openOutputStream(uri)?.use { output ->
                FileInputStream(source).use { it.copyTo(output) }
            } ?: throw IllegalStateException("无法写入音频文件")
            val done = ContentValues().apply { put(MediaStore.Audio.Media.IS_PENDING, 0) }
            contentResolver.update(uri, done, null, null)
            return uri
        } catch (e: Exception) {
            contentResolver.delete(uri, null, null)
            throw e
        }
    }

    override fun onDestroy() {
        if (recording || recorder != null || projection != null) finishCapture()
        super.onDestroy()
    }
}
