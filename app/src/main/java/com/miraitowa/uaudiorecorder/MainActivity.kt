package com.miraitowa.uaudiorecorder

import android.Manifest
import android.app.Activity
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

class MainActivity : Activity() {
    private data class AppChoice(val label: String, val packageName: String, val uid: Int) {
        override fun toString(): String = label
    }

    private lateinit var spinner: Spinner
    private lateinit var status: TextView
    private lateinit var startButton: Button
    private lateinit var stopButton: Button
    private val apps = mutableListOf<AppChoice>()
    private var projection: MediaProjection? = null
    private var recorder: AudioRecord? = null
    private var captureThread: Thread? = null
    @Volatile private var recording = false
    private var rawFile: File? = null
    private var dataBytes = 0L

    private val sampleRate = 44100
    private val channelCount = 1
    private val bytesPerSample = 2

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        loadApps()
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(36, 42, 36, 36)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val title = TextView(this).apply {
            text = "U Audio Recorder"
            textSize = 26f
        }
        root.addView(title)

        val description = TextView(this).apply {
            text = "选择一个允许内部音频捕获的应用。录音期间请保持本页面打开。"
            textSize = 14f
            setPadding(0, 12, 0, 20)
        }
        root.addView(description)

        spinner = Spinner(this)
        root.addView(spinner)

        status = TextView(this).apply {
            text = "正在加载应用列表…"
            textSize = 15f
            setPadding(0, 24, 0, 24)
        }
        root.addView(status)

        startButton = Button(this).apply {
            text = "开始单应用录音"
            setOnClickListener { requestCapture() }
        }
        root.addView(startButton)

        stopButton = Button(this).apply {
            text = "停止并保存 WAV"
            isEnabled = false
            setOnClickListener { stopCapture() }
        }
        root.addView(stopButton)

        val note = TextView(this).apply {
            text = "注意：Android 和音源应用可以禁止内部音频捕获。此工具不会绕过这些限制。"
            textSize = 12f
            setPadding(0, 28, 0, 0)
        }
        root.addView(note)
        setContentView(root)
    }

    @Suppress("DEPRECATION")
    private fun loadApps() {
        val pm = packageManager
        val installed = if (Build.VERSION.SDK_INT >= 33) {
            pm.getInstalledApplications(PackageManager.ApplicationInfoFlags.of(0L))
        } else {
            pm.getInstalledApplications(0)
        }

        apps.clear()
        for (info in installed) {
            if (info.packageName == packageName) continue
            if (pm.getLaunchIntentForPackage(info.packageName) == null) continue
            val label = pm.getApplicationLabel(info).toString()
            apps.add(AppChoice(label, info.packageName, info.uid))
        }
        apps.sortBy { it.label.lowercase(Locale.getDefault()) }

        spinner.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            apps
        )
        status.text = "找到 ${apps.size} 个可启动应用。请选择 U 校园（或目标应用）。"
    }

    private fun requestCapture() {
        if (recording) return
        if (Build.VERSION.SDK_INT < 29) {
            status.text = "需要 Android 10 或更高版本。"
            return
        }
        if (apps.isEmpty() || spinner.selectedItemPosition !in apps.indices) {
            status.text = "请先选择一个应用。"
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 200)
            return
        }
        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        startActivityForResult(manager.createScreenCaptureIntent(), 201)
    }

    @Deprecated("Uses the platform activity result API for broad device compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != 201) return
        if (resultCode != RESULT_OK || data == null) {
            status.text = "未获得系统音频捕获授权。"
            return
        }
        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        try {
            projection = manager.getMediaProjection(resultCode, data)
            beginCapture()
        } catch (e: Exception) {
            status.text = "无法启动音频捕获：${e.message ?: "未知错误"}"
            projection?.stop()
            projection = null
        }
    }

    private fun beginCapture() {
        val selected = apps.getOrNull(spinner.selectedItemPosition) ?: run {
            status.text = "没有选中有效应用。"
            return
        }
        val activeProjection = projection ?: return

        try {
            val config = AudioPlaybackCaptureConfiguration.Builder(activeProjection)
                .addMatchingUid(selected.uid)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .build()

            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(sampleRate)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                .build()

            val minBuffer = AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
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
            RandomAccessFile(file, "rw").use { raf ->
                raf.setLength(0)
                raf.write(ByteArray(44))
            }

            rawFile = file
            dataBytes = 0
            recorder = audioRecord
            audioRecord.startRecording()
            recording = true
            startButton.isEnabled = false
            stopButton.isEnabled = true
            spinner.isEnabled = false
            status.text = "正在仅捕获：${selected.label}（UID ${selected.uid}）"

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
                                runOnUiThread { status.text = "音频读取异常：$count" }
                                break
                            }
                        }
                        output.flush()
                    }
                } catch (e: Exception) {
                    runOnUiThread { status.text = "录音写入失败：${e.message}" }
                }
            }
        } catch (e: Exception) {
            status.text = "启动失败：${e.message ?: "系统不允许捕获该应用音频"}"
            recorder?.release()
            recorder = null
            projection?.stop()
            projection = null
        }
    }

    private fun stopCapture() {
        if (!recording) return
        recording = false
        try {
            recorder?.stop()
        } catch (_: Exception) {
        }
        captureThread?.join(1500)
        captureThread = null
        recorder?.release()
        recorder = null

        val file = rawFile
        if (file != null && dataBytes > 0) {
            try {
                writeWavHeader(file, dataBytes)
                val uri = publishRecording(file)
                status.text = if (uri != null) {
                    "已保存 WAV：Music/UAudioRecorder\n音频大小：${dataBytes} bytes"
                } else {
                    "录音已完成，但保存到媒体库失败。临时文件：${file.name}"
                }
            } catch (e: Exception) {
                status.text = "保存失败：${e.message}"
            }
        } else {
            status.text = "没有捕获到音频。请确认目标应用允许内部音频捕获，并正在播放。"
        }

        rawFile?.delete()
        rawFile = null
        projection?.stop()
        projection = null
        startButton.isEnabled = true
        stopButton.isEnabled = false
        spinner.isEnabled = true
    }

    private fun writeWavHeader(file: File, audioLength: Long) {
        val byteRate = sampleRate * channelCount * bytesPerSample
        RandomAccessFile(file, "rw").use { raf ->
            raf.seek(0)
            raf.writeBytes("RIFF")
            writeIntLE(raf, (36 + audioLength).toInt())
            raf.writeBytes("WAVE")
            raf.writeBytes("fmt ")
            writeIntLE(raf, 16)
            writeShortLE(raf, 1)
            writeShortLE(raf, channelCount)
            writeIntLE(raf, sampleRate)
            writeIntLE(raf, byteRate)
            writeShortLE(raf, channelCount * bytesPerSample)
            writeShortLE(raf, 16)
            raf.writeBytes("data")
            writeIntLE(raf, audioLength.toInt())
        }
    }

    private fun writeIntLE(raf: RandomAccessFile, value: Int) {
        raf.write(value and 0xff)
        raf.write((value shr 8) and 0xff)
        raf.write((value shr 16) and 0xff)
        raf.write((value shr 24) and 0xff)
    }

    private fun writeShortLE(raf: RandomAccessFile, value: Int) {
        raf.write(value and 0xff)
        raf.write((value shr 8) and 0xff)
    }

    private fun publishRecording(source: File): Uri? {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val values = ContentValues().apply {
            put(MediaStore.Audio.Media.DISPLAY_NAME, "UAudio-$stamp.wav")
            put(MediaStore.Audio.Media.MIME_TYPE, "audio/wav")
            put(
                MediaStore.Audio.Media.RELATIVE_PATH,
                Environment.DIRECTORY_MUSIC + "/UAudioRecorder"
            )
            put(MediaStore.Audio.Media.IS_PENDING, 1)
        }
        val resolver = contentResolver
        val uri = resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        try {
            resolver.openOutputStream(uri)?.use { output ->
                FileInputStream(source).use { input -> input.copyTo(output) }
            } ?: throw IllegalStateException("无法打开导出文件")
            val done = ContentValues().apply { put(MediaStore.Audio.Media.IS_PENDING, 0) }
            resolver.update(uri, done, null, null)
            return uri
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
    }

    override fun onDestroy() {
        if (recording) stopCapture()
        super.onDestroy()
    }
}
