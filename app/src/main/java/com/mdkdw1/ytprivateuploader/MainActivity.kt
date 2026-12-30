package com.mdkdw1.ytprivateuploader

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.gms.auth.api.signin.GoogleSignIn
import com.google.android.gms.auth.api.signin.GoogleSignInOptions
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.Scope

class MainActivity : AppCompatActivity() {

    private var queue: MutableList<QueueItem> = mutableListOf()
    private lateinit var queueContainer: LinearLayout
    private val titleInputs = mutableListOf<EditText>()
    private lateinit var accountText: TextView
    private lateinit var fileText: TextView
    private lateinit var statusText: TextView
    private lateinit var titleInput: EditText
    private var selectedTarget = "youtube"

    private val signInLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val task = GoogleSignIn.getSignedInAccountFromIntent(result.data)
        try {
            val account = task.result
            toast("로그인 완료: ${account.email}")
        } catch (e: ApiException) {
            val detail = "분류: 로그인 실패 (Google Sign-In)\n" +
                "statusCode: ${e.statusCode}\n" +
                "예외: ${e.javaClass.name}: ${e.message}\n" +
                "확인: Google Cloud OAuth에 이 앱의 SHA-1과 패키지(com.mdkdw1.ytprivateuploader) 등록, " +
                "테스트 사용자에 이 계정 추가 여부 (statusCode 10=개발자 오류/OAuth 설정 불일치, 7=네트워크, 12501=사용자 취소)"
            statusText.text = detail
            toast("로그인 실패 statusCode=${e.statusCode} (자세한 사유는 화면 아래, 길게 눌러 복사)")
        } catch (e: Exception) {
            val detail = ErrorDetail.fromThrowable("로그인 실패", e)
            statusText.text = detail
            toast("로그인 실패 (자세한 사유는 화면 아래, 길게 눌러 복사)")
        }
        refreshAccount()
    }

    private val pickVideo = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) {
            val picked = uris.take(QueueStore.MAX)
            if (uris.size > QueueStore.MAX) toast("최대 ${QueueStore.MAX}개까지만 선택됩니다")
            queue = picked.map { uri ->
                try {
                    contentResolver.takePersistableUriPermission(
                        uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                } catch (_: Exception) { }
                QueueItem(uri.toString(), queryName(uri).substringBeforeLast('.'), target = selectedTarget)
            }.toMutableList()
            QueueStore.save(this, queue)
            renderQueue()
        }
    }

    private val notifPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val pad = (16 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }

        root.addView(TextView(this).apply {
            text = "유튜브·드라이브 업로더"
            textSize = 24f
            gravity = Gravity.CENTER
        })
        root.addView(TextView(this).apply {
            text = "동영상을 유튜브 비공개(private) 또는 구글 드라이브로 백그라운드 업로드합니다.\n" +
                "구글 드라이브로 올리는 파일은 드라이브의 YT-up 폴더(MyDrive > YT-up)로 업로드됩니다.\n" +
                "드라이브에 같은 이름·크기의 파일이 이미 있으면 업로드를 건너뜁니다.\n\n" +
                "⚠️ 1.06으로 업데이트한 뒤 드라이브 업로드를 처음 한 번 할 때는 Google Drive 권한(drive) " +
                "승인이 필요할 수 있습니다. 드라이브 업로드가 권한 오류로 실패하면 로그아웃 → 다시 로그인하세요.\n\n" +
                "⚠️ 처음 한 번은 Google Cloud Console에서 OAuth 클라이언트(Android)에 " +
                "이 앱의 SHA-1 지문과 패키지 이름 com.mdkdw1.ytprivateuploader 를 등록하고, " +
                "YouTube Data API v3와 Google Drive API를 모두 사용 설정해야 합니다. " +
                "드라이브 업로드가 실패하면 Drive API 활성화 여부부터 확인하세요."
            textSize = 14f
            setPadding(0, pad, 0, pad)
        })

        accountText = TextView(this).apply { textSize = 16f }
        root.addView(accountText)

        root.addView(Button(this).apply {
            text = "Google 계정 로그인"
            setOnClickListener { signIn() }
        })
        root.addView(Button(this).apply {
            text = "로그아웃"
            setOnClickListener {
                GoogleSignIn.getClient(this@MainActivity, signInOptions()).signOut()
                    .addOnCompleteListener { refreshAccount() }
            }
        })

        root.addView(TextView(this).apply {
            text = "업로드 대상"
            textSize = 16f
            setPadding(0, pad, 0, 0)
        })
        val targetGroup = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        val ytRadio = RadioButton(this).apply { text = "유튜브 비공개"; isChecked = true }
        val driveRadio = RadioButton(this).apply { text = "구글 드라이브" }
        targetGroup.addView(ytRadio); targetGroup.addView(driveRadio)
        targetGroup.setOnCheckedChangeListener { _, checkedId ->
            selectedTarget = if (checkedId == driveRadio.id) "drive" else "youtube"
            toast(if (selectedTarget == "drive") "새로 고르는 파일은 드라이브 YT-up 폴더로 올라갑니다" else "새로 고르는 파일은 유튜브 비공개로 올라갑니다")
        }
        root.addView(targetGroup)

        fileText = TextView(this).apply {
            text = "파일을 최대 ${QueueStore.MAX}개까지 고르면 선택한 대상으로 순서대로 업로드합니다"
            textSize = 16f
            setPadding(0, pad, 0, 0)
        }
        root.addView(fileText)
        root.addView(Button(this).apply {
            text = "파일 선택 (최대 ${QueueStore.MAX}개)"
            setOnClickListener { pickVideo.launch(arrayOf("*/*")) }
        })
        queueContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(queueContainer)
        titleInput = EditText(this).apply { visibility = android.view.View.GONE }
        root.addView(titleInput)

        root.addView(Button(this).apply {
            text = "큐 순서대로 백그라운드 업로드 시작"
            setOnClickListener { startUpload() }
        })
        root.addView(Button(this).apply {
            text = "실패 항목 재시도"
            setOnClickListener {
                syncTitles()
                var n = 0
                queue.forEach { if (it.status == "실패") { it.status = "대기"; it.error = ""; n++ } }
                QueueStore.save(this@MainActivity, queue)
                renderQueue()
                if (n == 0) toast("실패 항목이 없습니다") else startUpload()
            }
        })

        root.addView(Button(this).apply {
            text = "업데이트 확인 (현재 1.06)"
            setOnClickListener {
                Updater.check(this@MainActivity, true) { msg -> statusText.text = msg }
            }
        })

        statusText = TextView(this).apply {
            textSize = 15f
            setPadding(0, pad, 0, 0)
            setTextIsSelectable(true)
            setOnLongClickListener {
                copyText(text.toString())
                true
            }
        }
        root.addView(statusText)

        setContentView(ScrollView(this).apply { addView(root) })

        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        queue = QueueStore.load(this)
        renderQueue()
        refreshAccount()
        Updater.check(this, false) { msg -> statusText.text = msg }
    }

    override fun onResume() {
        super.onResume()
        queue = QueueStore.load(this)
        if (::queueContainer.isInitialized) renderQueue()
        refreshAccount()
        statusText.text = getSharedPreferences("upload", MODE_PRIVATE)
            .getString("status", "업로드 기록 없음") ?: ""
    }

    private fun signInOptions(): GoogleSignInOptions =
        GoogleSignInOptions.Builder(GoogleSignInOptions.DEFAULT_SIGN_IN)
            .requestEmail()
            .requestScopes(Scope(UploadService.SCOPE), Scope(UploadService.DRIVE_SCOPE))
            .build()

    private fun signIn() {
        val client = GoogleSignIn.getClient(this, signInOptions())
        signInLauncher.launch(client.signInIntent)
    }

    private fun refreshAccount() {
        val account = GoogleSignIn.getLastSignedInAccount(this)
        accountText.text = if (account != null) "로그인됨: ${account.email}"
        else "로그인 안 됨"
    }

    private fun syncTitles() {
        titleInputs.forEachIndexed { i, input ->
            if (i < queue.size) {
                val t = input.text.toString().trim()
                if (t.isNotBlank()) queue[i].title = t
            }
        }
    }

    private fun renderQueue() {
        if (!::queueContainer.isInitialized) return
        queueContainer.removeAllViews()
        titleInputs.clear()
        if (queue.isEmpty()) {
            queueContainer.addView(TextView(this).apply { text = "선택된 동영상 없음" })
            return
        }
        queue.forEachIndexed { i, item ->
            queueContainer.addView(TextView(this).apply {
                text = "${i + 1}. [${item.status}] [${if (item.target == "drive") "드라이브" else "유튜브 비공개"}]"
                textSize = 15f
            })
            val input = EditText(this).apply {
                setText(item.title)
                hint = "${i + 1}번 동영상 제목"
            }
            titleInputs.add(input)
            queueContainer.addView(input)
            if (item.error.isNotBlank()) {
                queueContainer.addView(TextView(this).apply {
                    text = "실패 사유 (길게 눌러 복사):\n${item.error}"
                    textSize = 14f
                    setTextIsSelectable(true)
                    setOnLongClickListener {
                        copyText(item.error)
                        true
                    }
                })
            }
            if (item.status == "건너뜀") {
                queueContainer.addView(TextView(this).apply {
                    text = "드라이브에 같은 이름·크기 파일이 이미 있어 건너뛰었습니다"
                    textSize = 14f
                })
            }
        }
        val done = queue.count { it.status == "완료" || it.status == "건너뜀" }
        queueContainer.addView(TextView(this).apply {
            text = "전체 진행률: $done/${queue.size} 완료"
            textSize = 15f
        })
    }

    private fun startUpload() {
        val account = GoogleSignIn.getLastSignedInAccount(this)
        if (account == null) { toast("먼저 Google 계정 로그인하세요"); return }
        syncTitles()
        if (queue.isEmpty()) { toast("먼저 동영상을 선택하세요"); return }
        if (queue.none { it.status == "대기" }) {
            toast("대기 항목이 없습니다. 실패 항목은 재시도를 누르세요"); return
        }
        QueueStore.save(this, queue)
        renderQueue()
        ContextCompat.startForegroundService(
            this, Intent(this, UploadService::class.java))
        toast("큐 업로드를 시작했습니다. 알림에서 전체 진행률을 확인하세요.")
        statusText.text = QueueStore.summary(queue)
    }

    private fun queryName(uri: Uri): String {
        var name = "video"
        contentResolver.query(uri, null, null, null, null)?.use { c ->
            val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && c.moveToFirst()) name = c.getString(idx) ?: name
        }
        return name
    }

    private fun copyText(s: String) {
        if (s.isBlank()) return
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("실패 사유", s))
        toast("실패 사유를 복사했습니다")
    }

    private fun toast(msg: String) =
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
}
