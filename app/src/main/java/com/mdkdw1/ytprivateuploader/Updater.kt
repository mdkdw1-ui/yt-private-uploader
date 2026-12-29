package com.mdkdw1.ytprivateuploader

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

object Updater {
    private const val LATEST =
        "https://api.github.com/repos/mdkdw1-ui/yt-private-uploader/releases/latest"

    fun check(activity: Activity, manual: Boolean, onStatus: (String) -> Unit) {
        Thread {
            try {
                val conn = URL(LATEST).openConnection() as HttpURLConnection
                conn.setRequestProperty("Accept", "application/vnd.github+json")
                conn.connectTimeout = 10000
                conn.readTimeout = 10000
                if (conn.responseCode != 200) throw Exception("HTTP ${conn.responseCode}")
                val json = JSONObject(conn.inputStream.bufferedReader().readText())
                val tag = json.getString("tag_name").removePrefix("v")
                var apkUrl: String? = null
                val assets = json.optJSONArray("assets")
                if (assets != null) {
                    for (i in 0 until assets.length()) {
                        val a = assets.getJSONObject(i)
                        if (a.getString("name").endsWith(".apk")) {
                            apkUrl = a.getString("browser_download_url")
                            break
                        }
                    }
                }
                val current = activity.packageManager
                    .getPackageInfo(activity.packageName, 0).versionName ?: "0"
                activity.runOnUiThread {
                    if (apkUrl != null && isNewer(tag, current)) {
                        AlertDialog.Builder(activity)
                            .setTitle("새 버전 $tag")
                            .setMessage("현재 $current → 새 버전 $tag 가 있습니다. 앱 안에서 다운로드해 설치하시겠습니까?")
                            .setPositiveButton("다운로드·설치") { _, _ ->
                                downloadAndInstall(activity, apkUrl, onStatus)
                            }
                            .setNegativeButton("나중에", null)
                            .show()
                    } else if (manual) {
                        Toast.makeText(activity, "최신 버전입니다 ($current)", Toast.LENGTH_LONG).show()
                        onStatus("업데이트 확인: 최신 버전 $current")
                    }
                }
            } catch (e: Exception) {
                if (manual) activity.runOnUiThread {
                    Toast.makeText(activity, "업데이트 확인 실패: ${e.message}", Toast.LENGTH_LONG).show()
                    onStatus("업데이트 확인 실패: ${e.message}")
                }
            }
        }.start()
    }

    private fun isNewer(latest: String, current: String): Boolean {
        val a = latest.split(".").map { it.toIntOrNull() ?: 0 }
        val b = current.split(".").map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    private fun downloadAndInstall(activity: Activity, url: String, onStatus: (String) -> Unit) {
        if (Build.VERSION.SDK_INT >= 26 && !activity.packageManager.canRequestPackageInstalls()) {
            Toast.makeText(activity, "먼저 이 앱의 '알 수 없는 앱 설치' 허용을 켜 주세요", Toast.LENGTH_LONG).show()
            activity.startActivity(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${activity.packageName}"))
            )
            onStatus("설치 허용을 켠 뒤 업데이트 확인을 다시 눌러 주세요")
            return
        }
        onStatus("새 버전 다운로드 중…")
        Thread {
            try {
                val out = File(activity.cacheDir, "update.apk")
                var conn = URL(url).openConnection() as HttpURLConnection
                conn.instanceFollowRedirects = true
                conn.connectTimeout = 15000
                conn.readTimeout = 60000
                var redirects = 0
                while (conn.responseCode in 301..308 && redirects < 5) {
                    val loc = conn.getHeaderField("Location") ?: break
                    conn.disconnect()
                    conn = URL(loc).openConnection() as HttpURLConnection
                    conn.instanceFollowRedirects = true
                    redirects++
                }
                if (conn.responseCode != 200) throw Exception("HTTP ${conn.responseCode}")
                conn.inputStream.use { input ->
                    out.outputStream().use { input.copyTo(it) }
                }
                if (out.length() < 100_000) throw Exception("다운로드 파일이 너무 작습니다")
                activity.runOnUiThread {
                    onStatus("다운로드 완료, 설치 화면을 엽니다")
                    val uri = FileProvider.getUriForFile(
                        activity, "${activity.packageName}.fileprovider", out
                    )
                    activity.startActivity(Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(uri, "application/vnd.android.package-archive")
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    })
                }
            } catch (e: Exception) {
                activity.runOnUiThread {
                    Toast.makeText(activity, "다운로드 실패: ${e.message}", Toast.LENGTH_LONG).show()
                    onStatus("다운로드 실패: ${e.message}")
                }
            }
        }.start()
    }
}
