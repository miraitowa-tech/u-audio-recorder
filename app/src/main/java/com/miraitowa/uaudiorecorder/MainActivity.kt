package com.miraitowa.uaudiorecorder

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import java.util.Locale

class MainActivity : Activity() {
    private data class AppChoice(val label: String, val packageName: String, val uid: Int) {
        override fun toString(): String = label
    }

    private lateinit var spinner: Spinner
    private lateinit var status: TextView
    private lateinit var startButton: Button
    private lateinit var stopButton: Button
    private val apps = mutableListOf<AppChoice>()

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
        root.addView(TextView(this).apply {
            text = "U Audio Recorder"
            textSize = 26f
        })
        root.addView(TextView(this).apply {
            text = "选择允许内部音频捕获的应用。开始录音后可以切换到目标应用播放听力。"
            textSize = 14f
            setPadding(0, 12, 0, 20)
        })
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
            text = "停止录音"
            setOnClickListener {
                startService(Intent(this@MainActivity, AudioCaptureService::class.java).setAction(AudioCaptureService.ACTION_STOP))
                status.text = "已发送停止请求，请查看通知栏录音状态。"
            }
        }
        root.addView(stopButton)
        root.addView(TextView(this).apply {
            text = "录音会在后台持续运行，并保存为 WAV 到 Music/UAudioRecorder。系统或目标应用可能禁止内部音频捕获；本工具不会绕过这些限制。"
            textSize = 12f
            setPadding(0, 28, 0, 0)
        })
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
            apps.add(AppChoice(pm.getApplicationLabel(info).toString(), info.packageName, info.uid))
        }
        apps.sortBy { it.label.lowercase(Locale.getDefault()) }
        spinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, apps)
        status.text = "找到 ${apps.size} 个可启动应用。请选择 U 校园。"
    }

    private fun requestCapture() {
        if (apps.isEmpty() || spinner.selectedItemPosition !in apps.indices) {
            status.text = "请先选择目标应用。"
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 200)
            status.text = "请允许录音权限，然后再次点击开始。"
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
        val selected = apps.getOrNull(spinner.selectedItemPosition) ?: return
        val serviceIntent = Intent(this, AudioCaptureService::class.java).apply {
            putExtra(AudioCaptureService.EXTRA_RESULT_CODE, resultCode)
            putExtra(AudioCaptureService.EXTRA_RESULT_DATA, data)
            putExtra(AudioCaptureService.EXTRA_UID, selected.uid)
            putExtra(AudioCaptureService.EXTRA_APP_LABEL, selected.label)
        }
        try {
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(serviceIntent) else startService(serviceIntent)
            status.text = "已启动录音服务：${selected.label}。现在可以切换到该应用播放听力。"
        } catch (e: Exception) {
            status.text = "启动服务失败：${e.message}"
        }
    }
}
