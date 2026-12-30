package com.mdkdw1.ytprivateuploader

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.accounts.Account
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.provider.OpenableColumns
import androidx.core.app.NotificationCompat
import com.google.android.gms.auth.GoogleAuthException
import com.google.android.gms.auth.GoogleAuthUtil
import com.google.android.gms.auth.UserRecoverableAuthException
import com.google.android.gms.auth.api.signin.GoogleSignIn
import org.json.JSONArray
import org.json.JSONObject
import java.io.FileNotFoundException
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.concurrent.thread

class UploadService : Service() {

    companion object {
        const val EXTRA_URI = "uri"
        const val EXTRA_TITLE = "title"
        const val SCOPE = "https://www.googleapis.com/auth/youtube.upload"
        // YT-up 폴더는 앱 밖에서 만든 폴더라 drive.file 스코프로는 보이지 않으므로 drive 전체 스코프를 쓴다.
        const val DRIVE_SCOPE = "https://www.googleapis.com/auth/drive"
        // 구글 드라이브 업로드 대상 폴더(MyDrive 루트 > YT-up).
        const val YT_UP_FOLDER_ID = "1wNjPdoiwU-VB2s0puwylnMNttgYJkoAI"
        const val YT_UP_FOLDER_NAME = "YT-up"
        private const val FOLDER_MIME = "application/vnd.google-apps.folder"
        private const val CHANNEL = "upload"
        private const val NOTIF_ID = 1
        private const val CHUNK = 8 * 1024 * 1024
        private const val MAX_FAILURES = 10
        private const val MAX_SESSION_RESTARTS = 3
    }

    @Volatile private var running = false
    @Volatile private var driveFolderId: String? = null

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
                    item.progress = 0
                    QueueStore.save(this, items)
                    saveStatus(QueueStore.summary(items))
                    try {
                        val uploaded = upload(Uri.parse(item.uri), item.title, item.target, { msg ->
                            notify(notification(msg, item.title, 0, true))
                            saveStatus(QueueStore.summary(items) + "\n" + msg + " · " + item.title)
                        }) { pct ->
                            item.progress = pct.coerceIn(0, 100)
                            QueueStore.save(this, items)
                            val overall = ((index * 100 + pct) / items.size)
                            notify(notification(
                                "전체 $overall% · ${index + 1}/${items.size}개 · 이 영상 $pct%",
                                item.title, overall, false))
                            saveStatus(QueueStore.summary(items) +
                                "\n업로드 중 $pct% · ${item.title}")
                        }
                        item.status = if (uploaded) "완료" else "건너뜀"
                        item.error = ""
                        item.progress = 100
                    } catch (e: UploadException) {
                        item.status = "실패"
                        item.error = e.detail()
                        saveStatus("실패: ${item.title}\n${e.detail()}\n" +
                            QueueStore.summary(items))
                    } catch (e: UserRecoverableAuthException) {
                        item.status = "실패"
                        item.error = ErrorDetail.fromThrowable(
                            "권한 거부 (사용자 승인 필요 · 앱에서 로그아웃 후 다시 로그인해 Google Drive 권한을 허용하세요)", e)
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
                finish("큐 업로드 종료\n" + QueueStore.summary(items) + when {
                    items.any { it.status == "실패" } -> "\n실패 항목은 앱에서 재시도할 수 있습니다."
                    items.any { it.status == "건너뜀" } ->
                        "\n건너뛴 항목은 드라이브에 같은 이름·크기 파일이 이미 있는 경우입니다."
                    else -> ""
                })
            } finally {
                running = false
            }
        }
        return START_NOT_STICKY
    }

    private sealed class ChunkResult {
        data class Next(val offset: Long) : ChunkResult()
        object Done : ChunkResult()
        object Expired : ChunkResult()
        object AuthExpired : ChunkResult()
        data class Retryable(val message: String, val httpCode: Int = 0, val cause: Throwable? = null) : ChunkResult()
    }

    private fun fetchToken(account: Account, target: String, clearOld: String? = null): String {
        if (clearOld != null) {
            try { GoogleAuthUtil.clearToken(this, clearOld) } catch (_: Exception) { }
        }
        return try {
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
    }

    private fun isOnline(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    /** 네트워크 복구를 기다린 뒤 지수 백오프(2,4,8...최대 60초)만큼 쉰다. */
    private fun waitBeforeRetry(attempt: Int, message: String, onStatus: (String) -> Unit) {
        val deadline = System.currentTimeMillis() + 5 * 60_000L
        while (!isOnline() && System.currentTimeMillis() < deadline) {
            onStatus("네트워크 연결 대기 중 · $message")
            Thread.sleep(5_000)
        }
        val delaySec = minOf(60L, 1L shl minOf(attempt, 6))
        onStatus("연결 끊김 · ${delaySec}초 후 이어서 재시도 ($attempt/${MAX_FAILURES}) · $message")
        Thread.sleep(delaySec * 1000)
    }

    /**
     * 동영상을 업로드한다. 드라이브 대상은 같은 이름·크기 파일이 이미 있으면 올리지 않고 false를 돌려준다.
     * 업로드했거나 이미 끝까지 보냈으면 true.
     */
    private fun upload(
        uri: Uri, title: String, target: String,
        onStatus: (String) -> Unit, onProgress: (Int) -> Unit
    ): Boolean {
        val account = GoogleSignIn.getLastSignedInAccount(this)?.account
            ?: throw UploadException("로그인 실패 (로그인된 계정 없음 · 앱에서 다시 로그인하세요)")
        var token = fetchToken(account, target)
        val size = querySize(uri)
        val mime = contentResolver.getType(uri) ?: "video/*"
        val driveName: String? = if (target == "drive") {
            val ext = queryName(uri).substringAfterLast('.', "")
            if (title.contains('.') || ext.isBlank()) title else "$title.$ext"
        } else null
        val driveParentId: String? = if (target == "drive") {
            val (folderId, refreshedToken) = resolveDriveFolder(account, token, onStatus)
            token = refreshedToken
            folderId
        } else null
        if (target == "drive" && driveParentId != null && driveName != null) {
            val (duplicate, refreshedToken) =
                driveHasDuplicate(account, token, driveParentId, driveName, size)
            token = refreshedToken
            if (duplicate) {
                onStatus("건너뜀 (드라이브에 같은 이름·크기 파일 있음)")
                onProgress(100)
                return false
            }
        }
        val metadata = if (target == "drive") {
            JSONObject().apply {
                put("name", driveName)
                put("parents", JSONArray().put(driveParentId))
            }.toString()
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

        var sessionRestarts = 0
        var authRefreshed = false
        while (true) {
            val sessionUrl = try {
                startSessionWithRetry(token, metadata, size, mime, target, onStatus)
            } catch (e: UploadException) {
                if (e.httpCode == 401 && !authRefreshed) {
                    authRefreshed = true
                    token = fetchToken(account, target, clearOld = token)
                    continue
                }
                throw e
            }
            var offset = 0L
            var failures = 0
            var restartSession = false
            while (offset < size) {
                val length = minOf(CHUNK.toLong(), size - offset).toInt()
                val buffer = readChunk(uri, offset, length)
                when (val r = putChunk(sessionUrl, buffer, buffer.size, offset, size)) {
                    is ChunkResult.Done -> return true
                    is ChunkResult.Next -> {
                        if (r.offset > offset) failures = 0
                        offset = r.offset
                        onProgress(if (size > 0) (offset * 100 / size).toInt() else 100)
                    }
                    is ChunkResult.Expired -> { restartSession = true; break }
                    is ChunkResult.AuthExpired -> {
                        if (!authRefreshed) {
                            authRefreshed = true
                            token = fetchToken(account, target, clearOld = token)
                        }
                        restartSession = true; break
                    }
                    is ChunkResult.Retryable -> {
                        failures++
                        if (failures > MAX_FAILURES) {
                            throw UploadException(
                                "업로드 실패 (연결 재시도 ${MAX_FAILURES}회 초과)",
                                httpCode = r.httpCode, apiMessage = r.message, cause = r.cause)
                        }
                        waitBeforeRetry(failures, r.message, onStatus)
                        // 세션 상태를 조회해 서버가 받은 지점부터 이어간다.
                        var resolved = false
                        while (!resolved) {
                            when (val q = querySession(sessionUrl, size)) {
                                is ChunkResult.Done -> return true
                                is ChunkResult.Next -> {
                                    offset = q.offset
                                    onProgress(if (size > 0) (offset * 100 / size).toInt() else 100)
                                    resolved = true
                                }
                                is ChunkResult.Expired -> { restartSession = true; resolved = true }
                                is ChunkResult.AuthExpired -> {
                                    if (!authRefreshed) {
                                        authRefreshed = true
                                        token = fetchToken(account, target, clearOld = token)
                                    }
                                    restartSession = true; resolved = true
                                }
                                is ChunkResult.Retryable -> {
                                    failures++
                                    if (failures > MAX_FAILURES) {
                                        throw UploadException(
                                            "업로드 실패 (연결 재시도 ${MAX_FAILURES}회 초과)",
                                            httpCode = q.httpCode, apiMessage = q.message, cause = q.cause)
                                    }
                                    waitBeforeRetry(failures, q.message, onStatus)
                                }
                            }
                        }
                        if (restartSession) break
                    }
                }
            }
            if (offset >= size) return true
            sessionRestarts++
            if (sessionRestarts > MAX_SESSION_RESTARTS) {
                throw UploadException("업로드 실패 (세션 만료 반복 · 새 세션 재시작 ${MAX_SESSION_RESTARTS}회 초과)")
            }
            onStatus("업로드 세션 만료 · 새 세션으로 처음부터 다시 시작 ($sessionRestarts/${MAX_SESSION_RESTARTS})")
        }
    }

    private data class HttpResponse(val code: Int, val body: String)

    private fun httpRequest(
        method: String, url: String, token: String, body: String? = null, contentType: String? = null
    ): HttpResponse {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 30_000
            readTimeout = 60_000
            setRequestProperty("Authorization", "Bearer $token")
            if (contentType != null) setRequestProperty("Content-Type", contentType)
            if (body != null) doOutput = true
        }
        try {
            if (body != null) conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
            return HttpResponse(code, text)
        } finally {
            conn.disconnect()
        }
    }

    /**
     * 드라이브 업로드 대상 폴더(YT-up)를 정한다.
     * 1) YT_UP_FOLDER_ID 폴더가 살아 있으면 그대로 사용
     * 2) 없으면(삭제·휴지통 등) 이름이 YT-up 인 폴더를 검색
     * 3) 그것도 없으면 YT-up 폴더를 새로 만든다.
     * 토큰이 401로 갱신되면 갱신된 토큰을 함께 돌려준다.
     */
    private fun resolveDriveFolder(
        account: Account, token: String, onStatus: (String) -> Unit
    ): Pair<String, String> {
        var t = token
        var authRefreshed = false
        driveFolderId?.let { return it to t }

        fun request(method: String, url: String, body: String? = null, contentType: String? = null): HttpResponse {
            while (true) {
                val r = httpRequest(method, url, t, body, contentType)
                if (r.code == 401 && !authRefreshed) {
                    authRefreshed = true
                    t = fetchToken(account, "drive", clearOld = t)
                    continue
                }
                return r
            }
        }

        // 1) 설정된 폴더 ID 확인
        val check = request(
            "GET",
            "https://www.googleapis.com/drive/v3/files/$YT_UP_FOLDER_ID?fields=id,name,mimeType,trashed"
        )
        if (check.code == 200) {
            val j = JSONObject(check.body)
            if (j.optString("mimeType", "") == FOLDER_MIME && !j.optBoolean("trashed", false)) {
                driveFolderId = YT_UP_FOLDER_ID
                return YT_UP_FOLDER_ID to t
            }
        } else if (check.code == 401 || check.code == 403) {
            throw ErrorDetail.fromHttp(
                "YT-up 폴더 확인 실패 (앱에서 로그아웃 후 다시 로그인해 Google Drive 권한을 허용하세요)",
                check.code, check.body)
        } else if (check.code != 404) {
            throw ErrorDetail.fromHttp("YT-up 폴더 확인 실패", check.code, check.body)
        }

        // 2) 이름으로 검색
        val q = URLEncoder.encode(
            "name = '$YT_UP_FOLDER_NAME' and mimeType = '$FOLDER_MIME' and trashed = false",
            "UTF-8"
        ).replace("+", "%20")
        val search = request(
            "GET",
            "https://www.googleapis.com/drive/v3/files?q=$q&fields=files(id,name)&pageSize=10&spaces=drive"
        )
        if (search.code == 200) {
            val files = JSONObject(search.body).optJSONArray("files")
            var foundId = ""
            if (files != null) {
                for (i in 0 until files.length()) {
                    val f = files.optJSONObject(i) ?: continue
                    val id = f.optString("id", "")
                    if (id.isBlank()) continue
                    if (foundId.isBlank() || f.optString("name", "") == YT_UP_FOLDER_NAME) foundId = id
                    if (f.optString("name", "") == YT_UP_FOLDER_NAME) break
                }
            }
            if (foundId.isNotBlank()) {
                driveFolderId = foundId
                onStatus("드라이브 $YT_UP_FOLDER_NAME 폴더 확인됨")
                return foundId to t
            }
        } else if (search.code == 401 || search.code == 403) {
            throw ErrorDetail.fromHttp(
                "YT-up 폴더 검색 실패 (앱에서 로그아웃 후 다시 로그인해 Google Drive 권한을 허용하세요)",
                search.code, search.body)
        } else {
            throw ErrorDetail.fromHttp("YT-up 폴더 검색 실패", search.code, search.body)
        }

        // 3) 폴더가 없으면 새로 만든다.
        val createBody = JSONObject().apply {
            put("name", YT_UP_FOLDER_NAME)
            put("mimeType", FOLDER_MIME)
        }.toString()
        val create = request(
            "POST",
            "https://www.googleapis.com/drive/v3/files?fields=id",
            createBody,
            "application/json; charset=UTF-8"
        )
        if (create.code !in 200..299) {
            throw ErrorDetail.fromHttp(
                "YT-up 폴더 생성 실패 (앱에서 로그아웃 후 다시 로그인해 Google Drive 권한을 허용하세요)",
                create.code, create.body)
        }
        val newId = JSONObject(create.body).optString("id", "")
        if (newId.isBlank()) {
            throw UploadException("YT-up 폴더 생성 실패 (응답에 폴더 ID 없음)", httpCode = create.code)
        }
        driveFolderId = newId
        onStatus("드라이브에 $YT_UP_FOLDER_NAME 폴더를 새로 만들었습니다")
        return newId to t
    }

    /** Drive 검색 쿼리 문자열용 이스케이프(역슬래시·작은따옴표). */
    private fun escapeDriveQuery(value: String): String =
        value.replace("\\", "\\\\").replace("'", "\\'")

    /**
     * 드라이브 대상 폴더(YT-up)에 같은 이름·크기의 휴지통 아닌 파일이 이미 있는지 확인한다.
     * size > 0 일 때만 크기를 비교하며, 401 이면 토큰을 갱신해 1회 다시 시도한다.
     * 반환값: (중복 여부, 갱신된 토큰).
     */
    private fun driveHasDuplicate(
        account: Account, token: String, folderId: String, name: String, size: Long
    ): Pair<Boolean, String> {
        if (size <= 0) return false to token
        var t = token
        var authRefreshed = false
        val q = URLEncoder.encode(
            "'${escapeDriveQuery(folderId)}' in parents and name = '${escapeDriveQuery(name)}' and trashed = false",
            "UTF-8"
        ).replace("+", "%20")
        val url = "https://www.googleapis.com/drive/v3/files?q=$q" +
            "&fields=files(id,name,size)&pageSize=100" +
            "&supportsAllDrives=true&includeItemsFromAllDrives=true"
        while (true) {
            val r = httpRequest("GET", url, t)
            if (r.code == 401 && !authRefreshed) {
                authRefreshed = true
                t = fetchToken(account, "drive", clearOld = t)
                continue
            }
            if (r.code != 200) {
                throw ErrorDetail.fromHttp("드라이브 중복 확인 실패", r.code, r.body)
            }
            val files = JSONObject(r.body).optJSONArray("files")
            if (files != null) {
                for (i in 0 until files.length()) {
                    val f = files.optJSONObject(i) ?: continue
                    val existingSize = f.optString("size", "").toLongOrNull() ?: continue
                    if (existingSize == size) return true to t
                }
            }
            return false to t
        }
    }

    private fun readChunk(uri: Uri, offset: Long, length: Int): ByteArray {
        val input = contentResolver.openInputStream(uri)
            ?: throw FileNotFoundException("파일을 열 수 없습니다")
        input.use { stream ->
            var skipped = 0L
            while (skipped < offset) {
                val n = stream.skip(offset - skipped)
                if (n <= 0) {
                    if (stream.read() < 0) throw IllegalStateException("파일 읽기가 중단됐습니다")
                    skipped++
                } else skipped += n
            }
            val buffer = ByteArray(length)
            var read = 0
            while (read < length) {
                val n = stream.read(buffer, read, length - read)
                if (n < 0) break
                read += n
            }
            if (read == 0) throw IllegalStateException("파일 읽기가 중단됐습니다")
            return if (read == length) buffer else buffer.copyOf(read)
        }
    }

    private fun startSessionWithRetry(
        token: String, metadata: String, size: Long, mime: String, target: String,
        onStatus: (String) -> Unit
    ): String {
        var failures = 0
        while (true) {
            try {
                return startSession(token, metadata, size, mime, target)
            } catch (e: UploadException) {
                if (e.httpCode != 429 && e.httpCode !in 500..599) throw e
                failures++
                if (failures > MAX_FAILURES) throw e
                waitBeforeRetry(failures, "세션 시작 HTTP ${e.httpCode}", onStatus)
            } catch (e: IOException) {
                failures++
                if (failures > MAX_FAILURES) {
                    throw UploadException(
                        "업로드 실패 (세션 시작 연결 재시도 ${MAX_FAILURES}회 초과)",
                        apiMessage = e.message ?: "", cause = e)
                }
                waitBeforeRetry(failures, "${e.javaClass.simpleName}: ${e.message}", onStatus)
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

    /** 청크를 보낸다. 연결 끊김·5xx·429는 Retryable로 돌려 호출자가 세션 조회 후 이어간다. */
    private fun putChunk(
        sessionUrl: String, buffer: ByteArray, length: Int, offset: Long, size: Long
    ): ChunkResult {
        return try {
            val conn = (URL(sessionUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "PUT"
                doOutput = true
                setFixedLengthStreamingMode(length)
                setRequestProperty("Content-Range", "bytes $offset-${offset + length - 1}/$size")
                connectTimeout = 30_000
                readTimeout = 120_000
            }
            conn.outputStream.use { it.write(buffer, 0, length) }
            when (val code = conn.responseCode) {
                200, 201 -> ChunkResult.Done
                308 -> {
                    val end = conn.getHeaderField("Range")?.substringAfterLast('-')?.toLongOrNull()
                    ChunkResult.Next(if (end != null) end + 1 else offset + length)
                }
                404 -> ChunkResult.Expired
                401 -> ChunkResult.AuthExpired
                429, in 500..599 -> ChunkResult.Retryable("청크 업로드 HTTP $code", code)
                else -> {
                    val err = conn.errorStream?.bufferedReader()?.readText() ?: ""
                    throw ErrorDetail.fromHttp("청크 업로드 실패", code, err)
                }
            }
        } catch (e: IOException) {
            ChunkResult.Retryable("${e.javaClass.simpleName}: ${e.message}", cause = e)
        }
    }

    // resumable 세션 상태 조회: 빈 PUT, Content-Range는 전체 크기 기준
    private fun querySession(sessionUrl: String, size: Long): ChunkResult {
        return try {
            val conn = (URL(sessionUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "PUT"
                doOutput = true
                setFixedLengthStreamingMode(0)
                setRequestProperty("Content-Range", "bytes */$size")
                connectTimeout = 30_000
                readTimeout = 60_000
            }
            conn.outputStream.use { }
            when (val code = conn.responseCode) {
                200, 201 -> ChunkResult.Done
                308 -> {
                    val end = conn.getHeaderField("Range")?.substringAfterLast('-')?.toLongOrNull()
                    ChunkResult.Next(if (end != null) end + 1 else 0L)
                }
                404 -> ChunkResult.Expired
                401 -> ChunkResult.AuthExpired
                429, in 500..599 -> ChunkResult.Retryable("세션 조회 HTTP $code", code)
                else -> ChunkResult.Retryable("세션 조회 HTTP $code", code)
            }
        } catch (e: IOException) {
            ChunkResult.Retryable("${e.javaClass.simpleName}: ${e.message}", cause = e)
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
