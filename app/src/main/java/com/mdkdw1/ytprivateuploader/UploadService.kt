package com.mdkdw1.ytprivateuploader

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.provider.OpenableColumns
import androidx.core.app.NotificationCompat
import com.google.android.gms.auth.GoogleAuthException
import com.google.android.gms.auth.GoogleAuthUtil
import com.google.android.gms.auth.UserRecoverableAuthException
import com.google.android.gms.auth.api.signin.GoogleSignIn
import org.json.JSONObject
import java.io.FileNotFoundException
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

class UploadService : Service() {

    companion object {
        const val EXTRA_URI = "uri"
        const val EXTRA_TITLE = "title"
        const val SCOPE = "https://www.googleapis.com/auth/youtube.upload"
        const val DRIVE_SCOPE = "https://www.googleapis.com/auth/drive.file"
        private const val CHANNEL = "upload"
        private const val NOTIF_ID = 1
        private const val CHUNK = 8 * 1024 * 1024
    }

    @Volatile private var running = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        createChannel()
        startForegroundCompat(notification("업로드 준비 중", "유튜브·드라이브 업로더", 0, true))
        if (running) {
            saveStatus("이미 업로드가 진행 중입니다. 끝나면 다시 시도하세요.")
            return START_NOT_STICKY
        }
        val items = QueueStore.load(this)
        if (items.none { it.status == "대기" }) {
            finish("업로드할 대기 항목이 없습니다.\n" + QueueStore.summary(items))
            return START_NOT_STICKY
        }
        running = true
        thread {
            try {
                for ((index, item) in items.withIndex()) {
                    if (item.status != "대기") continue
                    item.status = "업로드 중"
                    item.error = ""
                    QueueStore.save(this, items)
                    saveStatus(QueueStore.summary(items))
                    try {
                        upload(Uri.parse(item.uri), item.title, item.target) { pct ->
                            val overall = ((index * 100 + pct) / items.size)
                            notify(notification(
                                "전체 $overall% · ${index + 1}/${items.size}개 · 이 영상 $pct%",
                                item.title, overall, false))
                            saveStatus(QueueStore.summary(items) +
                                "\n업로드 중 $pct% · ${item.title}")
                        }
                        item.status = "완료"
                        item.error = ""
                    } catch (e: UploadException) {
                        item.status = "실패"
                        item.error = e.detail()
                        saveStatus("실패: ${item.title}\n${e.detail()}\n" +
                            QueueStore.summary(items))
                    } catch (e: UserRecoverableAuthException) {
                        item.status = "실패"
                        item.error = ErrorDetail.fromThrowable(
                            "권한 거부 (사용자 승인 필요 · 앱에서 다시 로그인해 권한을 허용하세요)", e)
                        saveStatus("실패: ${item.title}\n${item.error}\n" +
                            QueueStore.summary(items))
                    } catch (e: GoogleAuthException) {
                        item.status = "실패"
                        item.error = ErrorDetail.fromThrowable(
                            "토큰 오류 (Google 인증 실패 · 다시 로그인 필요)", e)
                        saveStatus("실패: ${item.title}\n${item.error}\n" +
                            QueueStore.summary(items))
                    } catch (e: Exception) {
                        item.status = "실패"
                        item.error = ErrorDetail.fromThrowable("업로드 실패", e)
                        saveStatus("실패: ${item.title}\n${item.error}\n" +
                            QueueStore.summary(items))
                    }
                    QueueStore.save(this, items)
                }
                finish("큐 업로드 종료\n" + QueueStore.summary(items) +
                    if (items.any { it.status == "실패" }) "\n실패 항목은 앱에서 재시도할 수 있습니다." else "")
            } finally {
                running = false
            }
        }
        return START_NOT_STICKY
    }

    private fun upload(uri: Uri, title: String, target: String, onProgress: (Int) -> Unit) {
        val account = GoogleSignIn.getLastSignedInAccount(this)?.account
            ?: throw UploadException("로그인 실패 (로그인된 계정 없음 · 앱에서 다시 로그인하세요)")
        val token = try {
            GoogleAuthUtil.getToken(this, account, "oauth2:" + if (target == "drive") DRIVE_SCOPE else SCOPE)
        } catch (e: UserRecoverableAuthException) {
            throw e
        } catch (e: GoogleAuthException) {
            throw UploadException(
                "토큰 오류 (액세스 토큰 발급 실패 · 다시 로그인 필요)",
                apiMessage = e.message ?: "", cause = e)
        } catch (e: Exception) {
            throw UploadException(
                "토큰 오류 (액세스 토큰 발급 중 예외)",
                apiMessage = e.message ?: "", cause = e)
        }

        val size = querySize(uri)
        val mime = contentResolver.getType(uri) ?: "video/*"

        // 1) resumable 세션 시작
        val metadata = if (target == "drive") {
            val ext = queryName(uri).substringAfterLast('.', "")
            val name = if (title.contains('.') || ext.isBlank()) title else "$title.$ext"
            JSONObject().apply { put("name", name) }.toString()
        } else {
            JSONObject().apply {
                put("snippet", JSONObject().apply {
                    put("title", title)
                    put("description", "")
                    put("categoryId", "22")
                })
                put("status", JSONObject().apply {
                    put("privacyStatus", "private")
                    put("selfDeclaredMadeForKids", false)
                })
            }.toString()
        }

        val sessionUrl = startSession(token, metadata, size, mime, target)

        // 2) 청크 업로드 (308이면 Range 보고 이어서)
        var offset = 0L
        val input = contentResolver.openInputStream(uri)
            ?: throw FileNotFoundException("파일을 열 수 없습니다")
        input.use { stream ->
            val buffer = ByteArray(CHUNK)
            while (offset < size) {
                val toRead = minOf(CHUNK.toLong(), size - offset).toInt()
                var read = 0
                while (read < toRead) {
                    val n = stream.read(buffer, read, toRead - read)
                    if (n < 0) break
                    read += n
                }
                if (read == 0) throw IllegalStateException("파일 읽기가 중단됐습니다")
                val next = putChunk(sessionUrl, buffer, read, offset, size)
                offset = next
                val pct = if (size > 0) (offset * 100 / size).toInt() else 100
                onProgress(pct)
            }
        }
    }

    private fun startSession(token: String, metadata: String, size: Long, mime: String, target: String): String {
        val url = URL(
            if (target == "drive")
                "https://www.googleapis.com/upload/drive/v3/files?uploadType=resumable"
            else
                "https://www.googleapis.com/upload/youtube/v3/videos" +
                    "?uploadType=resumable&part=snippet,status"
        )
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            setRequestProperty("Authorization", "Bearer $token")
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            setRequestProperty("X-Upload-Content-Length", size.toString())
            setRequestProperty("X-Upload-Content-Type", mime)
            connectTimeout = 30_000
            readTimeout = 60_000
        }
        conn.outputStream.use { it.write(metadata.toByteArray(Charsets.UTF_8)) }
        val code = conn.responseCode
        if (code != 200) {
            val err = conn.errorStream?.bufferedReader()?.readText() ?: ""
            throw ErrorDetail.fromHttp("세션 시작 실패", code, err)
        }
        return conn.getHeaderField("Location")
            ?: throw UploadException("세션 시작 실패 (업로드 세션 주소 Location 헤더 없음)", httpCode = code)
    }

    /** 청크를 보내고 다음 오프셋을 반환한다. 308이면 서버 Range 기준. */
    private fun putChunk(
        sessionUrl: String, buffer: ByteArray, length: Int, offset: Long, size: Long
    ): Long {
        val conn = (URL(sessionUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "PUT"
            doOutput = true
            setFixedLengthStreamingMode(length)
            setRequestProperty(
                "Content-Range",
                "bytes $offset-${offset + length - 1}/$size"
            )
            connectTimeout = 30_000
            readTimeout = 120_000
        }
        conn.outputStream.use { it.write(buffer, 0, length) }
        return when (val code = conn.responseCode) {
            200, 201 -> size
            308 -> {
                val range = conn.getHeaderField("Range") // 예: bytes=0-8388607
                val end = range?.substringAfterLast('-')?.toLongOrNull()
                if (end != null) end + 1 else offset + length
            }
            else -> {
                val err = conn.errorStream?.bufferedReader()?.readText() ?: ""
                throw ErrorDetail.fromHttp("청크 업로드 실패", code, err)
            }
        }
    }

    private fun queryName(uri: Uri): String {
        contentResolver.query(uri, null, null, null, null)?.use { c ->
            val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && c.moveToFirst()) return c.getString(idx) ?: "file"
        }
        return "file"
    }

    private fun querySize(uri: Uri): Long {
        contentResolver.query(uri, null, null, null, null)?.use { c ->
            val idx = c.getColumnIndex(OpenableColumns.SIZE)
            if (idx >= 0 && c.moveToFirst() && !c.isNull(idx)) return c.getLong(idx)
        }
        contentResolver.openAssetFileDescriptor(uri, "r")?.use { return it.length }
        throw IllegalStateException("파일 크기를 알 수 없습니다")
    }

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "업로드", NotificationManager.IMPORTANCE_LOW)
        )
    }

    private fun notification(text: String, title: String, pct: Int, indeterminate: Boolean): Notification =
        NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle(title)
            .setContentText(text)
            .setProgress(100, pct, indeterminate)
            .setOngoing(true)
            .build()

    private fun notify(n: Notification) =
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, n)

    private fun startForegroundCompat(n: Notification) {
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, n)
        }
    }

    private fun saveStatus(s: String) {
        getSharedPreferences("upload", MODE_PRIVATE).edit().putString("status", s).apply()
    }

    private fun finish(message: String) {
        saveStatus(message)
        val n = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setContentTitle("유튜브·드라이브 업로더")
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setAutoCancel(true)
            .build()
        notify(n)
        stopForeground(STOP_FOREGROUND_DETACH)
        stopSelf()
    }
}
