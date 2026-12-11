package com.miraitowa.uaudiorecorder

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.database.Cursor
import android.provider.OpenableColumns
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.view.ViewGroup
import java.net.HttpURLConnection
import java.net.URL
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.util.Locale

class MainActivity : Activity() {
    companion object {
        const val PREFS = "u_audio_session"
        const val TOKEN = "access_token"
        const val SUPABASE_URL = "https://mqmwcmtlzmzueubkhrzr.supabase.co"
        const val SUPABASE_KEY = "sb_publishable_hLlwHOexTHUAngmZhwiA3g_xSEvADS_"
    }
    private data class AppChoice(val label: String, val packageName: String, val uid: Int)

    private lateinit var status: TextView
    private lateinit var startButton: Button
    private lateinit var stopButton: Button
    private val apps = mutableListOf<AppChoice>()
    private var selectedApp: AppChoice? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        ensureAnonymousSession()
    }

    private fun ensureAnonymousSession() {
        Thread {
            try {
                val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
                var token = prefs.getString(TOKEN, null)
                if (token.isNullOrBlank()) {
                    val connection = (URL("$SUPABASE_URL/auth/v1/signup").openConnection() as HttpURLConnection).apply {
                        requestMethod = "POST"
                        doOutput = true
                        setRequestProperty("apikey", SUPABASE_KEY)
                        setRequestProperty("Content-Type", "application/json")
                        connectTimeout = 15000
                        readTimeout = 15000
                    }
                    connection.outputStream.use { it.write("{}".toByteArray(Charsets.UTF_8)) }
                    val response = if (connection.responseCode in 200..299) connection.inputStream else connection.errorStream
                    val body = response.bufferedReader().use { it.readText() }
                    if (connection.responseCode !in 200..299) throw IllegalStateException("匿名登录失败：HTTP ${connection.responseCode} ${body.take(160)}")
                    token = Regex("\"access_token\"\\s*:\\s*\"([^\"]+)\"").find(body)?.groupValues?.get(1)
                        ?: throw IllegalStateException("登录成功但未取得访问令牌")
                    prefs.edit().putString(TOKEN, token).apply()
                    connection.disconnect()
                }
                runOnUiThread { status.text = "云端身份已准备，可以录音并自动上传。" }
            } catch (e: Exception) {
                runOnUiThread { status.text = "云端登录未完成：${e.message ?: "请检查 Supabase 匿名登录设置"}" }
            }
        }.start()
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
            text = "录制指定应用允许捕获的内部播放音频。选择应用后，授权并切换到该应用播放听力。"
            textSize = 14f
            setPadding(0, 12, 0, 24)
        })
        status = TextView(this).apply {
            text = "尚未选择应用"
            textSize = 15f
            setPadding(0, 18, 0, 24)
        }
        root.addView(status)
        startButton = Button(this).apply {
            text = "选择应用并开始录音"
            setOnClickListener { showAppChooser() }
        }
        root.addView(startButton)
        stopButton = Button(this).apply {
            text = "停止录音"
            setOnClickListener {
                val stopIntent = Intent(this@MainActivity, AudioCaptureService::class.java)
                    .setAction(AudioCaptureService.ACTION_STOP)
                startService(stopIntent)
                status.text = "已发送停止请求，请查看通知栏。"
            }
        }
        root.addView(stopButton)
        root.addView(Button(this).apply {
            text = "选择已有 MP3 并上传云端"
            setOnClickListener {
                val picker = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "audio/*"
                }
                startActivityForResult(picker, 202)
            }
        })
        root.addView(TextView(this).apply {
            text = "录音仍保存为 WAV 到 Music/UAudioRecorder；也可以选择手机里已有的 MP3 文件，单独上传到云端。仅上传你选择的音频文件。"
            textSize = 12f
            setPadding(0, 28, 0, 0)
        })
        setContentView(root)
    }

    @Suppress("DEPRECATION")
    private fun loadApps(): Boolean {
        return try {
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
            apps.isNotEmpty()
        } catch (e: Exception) {
            status.text = "读取应用列表失败：${e.message ?: "未知错误"}"
            false
        }
    }

    private fun showAppChooser() {
        if (!loadApps()) {
            if (apps.isEmpty()) status.text = "没有读取到可启动的应用。请检查系统应用列表权限，或重启应用后重试。"
            return
        }
        val labels = apps.map { it.label }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("选择要录制的应用")
            .setSingleChoiceItems(labels, -1) { dialog, which ->
                selectedApp = apps[which]
                dialog.dismiss()
                status.text = "已选择：${selectedApp!!.label}。正在准备录音授权…"
                continueAfterAppSelected()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun continueAfterAppSelected() {
        if (selectedApp == null) {
            status.text = "请先选择目标应用。"
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 200)
            status.text = "请在系统弹窗中允许权限。授权后会继续下一步。"
            return
        }
        requestProjectionConsent()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != 200) return
        if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            status.text = "权限已允许，正在请求系统音频捕获授权…"
            requestProjectionConsent()
        } else {
            status.text = "未获得录音权限。请在应用设置中允许后，再重新选择应用。"
        }
    }


    private fun uploadSelectedAudio(uri: Uri) {
        status.text = "已选择音频，正在准备上传…"
        Thread {
            try {
                val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
                val token = prefs.getString(TOKEN, null)
                    ?: throw IllegalStateException("云端登录尚未完成，请联网重新打开应用")
                val fileName = queryDisplayName(uri) ?: "audio.mp3"
                if (!fileName.lowercase(Locale.ROOT).endsWith(".mp3")) {
                    throw IllegalArgumentException("请选择扩展名为 .mp3 的文件")
                }
                val boundary = "----UAudioImportBoundary${System.currentTimeMillis()}"
                val connection = (URL("$SUPABASE_URL/functions/v1/upload-audio").openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    connectTimeout = 20000
                    readTimeout = 120000
                    setRequestProperty("apikey", SUPABASE_KEY)
                    setRequestProperty("Authorization", "Bearer $token")
                    setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
                }
                connection.outputStream.use { output ->
                    output.write("--$boundary\\r\\n".toByteArray())
                    output.write("Content-Disposition: form-data; name=\\"file\\"; filename=\\"$fileName\\"\\r\\n".toByteArray())
                    output.write("Content-Type: audio/mpeg\\r\\n\\r\\n".toByteArray())
                    contentResolver.openInputStream(uri)?.use { input -> input.copyTo(output) }
                        ?: throw IllegalStateException("无法读取所选文件")
                    output.write("\\r\\n--$boundary--\\r\\n".toByteArray())
                }
                val code = connection.responseCode
                val stream = if (code in 200..299) connection.inputStream else connection.errorStream
                val response = stream?.bufferedReader()?.use { it.readText() } ?: ""
                connection.disconnect()
                if (code !in 200..299) throw IllegalStateException("上传失败 HTTP $code：${response.take(180)}")
                runOnUiThread { status.text = "MP3 已成功上传到云端：$fileName" }
            } catch (e: Exception) {
                runOnUiThread { status.text = "MP3 上传失败：${e.message ?: "请检查网络后重试"}" }
            }
        }.start()
    }

    private fun queryDisplayName(uri: Uri): String? {
        var cursor: Cursor? = null
        return try {
            cursor = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            if (cursor != null && cursor.moveToFirst()) {
                cursor.getString(cursor.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME))
            } else null
        } finally {
            cursor?.close()
        }
    }

    private fun requestProjectionConsent() {
        try {
            val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            startActivityForResult(manager.createScreenCaptureIntent(), 201)
        } catch (e: Exception) {
            status.text = "无法打开系统授权窗口：${e.message ?: "未知错误"}"
        }
    }

    @Deprecated("Uses platform activity result API for compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 202) {
            if (resultCode != RESULT_OK || data?.data == null) {
                status.text = "未选择 MP3 文件。"
                return
            }
            uploadSelectedAudio(data.data!!)
            return
        }
        if (requestCode != 201) return
        if (resultCode != RESULT_OK || data == null) {
            status.text = "你取消了系统授权。点击按钮重新选择应用并授权。"
            return
        }
        val selected = selectedApp
        if (selected == null) {
            status.text = "没有选中应用，请重新操作。"
            return
        }
        val serviceIntent = Intent(this, AudioCaptureService::class.java).apply {
            putExtra(AudioCaptureService.EXTRA_RESULT_CODE, resultCode)
            putExtra(AudioCaptureService.EXTRA_RESULT_DATA, data)
            putExtra(AudioCaptureService.EXTRA_UID, selected.uid)
            putExtra(AudioCaptureService.EXTRA_APP_LABEL, selected.label)
        }
        try {
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(serviceIntent) else startService(serviceIntent)
            status.text = "录音服务已启动：${selected.label}。现在切换到该应用播放音频。"
        } catch (e: Exception) {
            status.text = "启动录音服务失败：${e.message ?: "未知错误"}"
        }
    }
}
