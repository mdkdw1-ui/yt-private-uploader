package com.mdkdw1.ytprivateuploader

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import com.google.android.gms.auth.api.signin.GoogleSignIn
import com.google.android.gms.auth.api.signin.GoogleSignInOptions
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.Scope
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.textfield.TextInputEditText

class MainActivity : AppCompatActivity() {

    private var queue: MutableList<QueueItem> = mutableListOf()
    private var selectedTarget = "youtube"
    private var isHelpOpen = false
    private var isResumedUi = false
    private var lastPrefStatus: String? = null

    private lateinit var tvVersionBadge: TextView
    private lateinit var tvAvatar: TextView
    private lateinit var tvAccountCaption: TextView
    private lateinit var tvAccountName: TextView
    private lateinit var tvAccountSub: TextView
    private lateinit var btnSignIn: MaterialButton
    private lateinit var btnSignOut: MaterialButton
    private lateinit var tvFolderBadge: TextView
    private lateinit var toggleTarget: MaterialButtonToggleGroup
    private lateinit var btnTargetYoutube: MaterialButton
    private lateinit var btnTargetDrive: MaterialButton
    private lateinit var tvTargetHint: TextView
    private lateinit var tvQueueCount: TextView
    private lateinit var progressOverall: LinearProgressIndicator
    private lateinit var tvQueueSummary: TextView
    private lateinit var layoutEmptyState: View
    private lateinit var queueContainer: LinearLayout
    private lateinit var btnPickFiles: MaterialButton
    private lateinit var btnStartUpload: MaterialButton
    private lateinit var btnRetry: MaterialButton
    private lateinit var btnUpdateCheck: MaterialButton
    private lateinit var tvStatus: TextView
    private lateinit var tvHelp: TextView
    private lateinit var ivHelpArrow: View

    /** 업로드 중에는 서비스가 저장한 진행률·상태를 주기적으로 화면에 반영한다. */
    private val pollHandler = Handler(Looper.getMainLooper())
    private val pollRunnable = object : Runnable {
        override fun run() {
            if (!isResumedUi) return
            syncFromStore()
            refreshStatusText()
            pollHandler.postDelayed(this, 600L)
        }
    }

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
            showTransientStatus(detail)
            toast("로그인 실패 statusCode=${e.statusCode} (자세한 사유는 화면 아래, 길게 눌러 복사)")
        } catch (e: Exception) {
            val detail = ErrorDetail.fromThrowable("로그인 실패", e)
            showTransientStatus(detail)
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
            syncTitles()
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
        setContentView(R.layout.activity_main)

        bindViews()
        applyEdgeToEdge()
        setupInsets()

        tvVersionBadge.text = "v${versionName()}"
        btnUpdateCheck.text = "업데이트 확인"
        styleChip(tvFolderBadge, R.color.status_success_bg, R.color.status_success, "고정")

        btnSignIn.setOnClickListener { signIn() }
        btnSignOut.setOnClickListener {
            GoogleSignIn.getClient(this@MainActivity, signInOptions()).signOut()
                .addOnCompleteListener { refreshAccount() }
        }

        toggleTarget.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            selectedTarget = if (checkedId == R.id.btnTargetDrive) "drive" else "youtube"
            updateTargetUi()
        }
        updateTargetUi()

        layoutEmptyState.visibility = View.VISIBLE

        btnPickFiles.setOnClickListener {
            pickVideo.launch(arrayOf("*/*"))
        }
        btnStartUpload.setOnClickListener { startUpload() }
        btnRetry.setOnClickListener {
            syncTitles()
            var n = 0
            queue.forEach {
                if (it.status == "실패") {
                    it.status = "대기"; it.error = ""; it.progress = 0; n++
                }
            }
            QueueStore.save(this@MainActivity, queue)
            renderQueue()
            if (n == 0) toast("실패 항목이 없습니다") else startUpload()
        }
        btnUpdateCheck.setOnClickListener {
            Updater.check(this@MainActivity, true) { msg -> runOnUiThread { showTransientStatus(msg) } }
        }
        tvStatus.setOnLongClickListener {
            copyText(tvStatus.text.toString())
            true
        }
        findViewById<View>(R.id.layoutHelpHeader).setOnClickListener {
            isHelpOpen = !isHelpOpen
            tvHelp.visibility = if (isHelpOpen) View.VISIBLE else View.GONE
            ivHelpArrow.rotation = if (isHelpOpen) 180f else 0f
        }

        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        queue = QueueStore.load(this)
        renderQueue()
        refreshAccount()
        refreshStatusText()
        Updater.check(this, false) { msg -> runOnUiThread { showTransientStatus(msg) } }
    }

    override fun onResume() {
        super.onResume()
        isResumedUi = true
        queue = QueueStore.load(this)
        renderQueue()
        refreshAccount()
        refreshStatusText()
        pollHandler.removeCallbacks(pollRunnable)
        pollHandler.postDelayed(pollRunnable, 600L)
    }

    override fun onPause() {
        isResumedUi = false
        pollHandler.removeCallbacks(pollRunnable)
        super.onPause()
    }

    private fun bindViews() {
        tvVersionBadge = findViewById(R.id.tvVersionBadge)
        tvAvatar = findViewById(R.id.tvAvatar)
        tvAccountCaption = findViewById(R.id.tvAccountCaption)
        tvAccountName = findViewById(R.id.tvAccountName)
        tvAccountSub = findViewById(R.id.tvAccountSub)
        btnSignIn = findViewById(R.id.btnSignIn)
        btnSignOut = findViewById(R.id.btnSignOut)
        tvFolderBadge = findViewById(R.id.tvFolderBadge)
        toggleTarget = findViewById(R.id.toggleTarget)
        btnTargetYoutube = findViewById(R.id.btnTargetYoutube)
        btnTargetDrive = findViewById(R.id.btnTargetDrive)
        tvTargetHint = findViewById(R.id.tvTargetHint)
        tvQueueCount = findViewById(R.id.tvQueueCount)
        progressOverall = findViewById(R.id.progressOverall)
        tvQueueSummary = findViewById(R.id.tvQueueSummary)
        layoutEmptyState = findViewById(R.id.layoutEmptyState)
        queueContainer = findViewById(R.id.queueContainer)
        btnPickFiles = findViewById(R.id.btnPickFiles)
        btnStartUpload = findViewById(R.id.btnStartUpload)
        btnRetry = findViewById(R.id.btnRetry)
        btnUpdateCheck = findViewById(R.id.btnUpdateCheck)
        tvStatus = findViewById(R.id.tvStatus)
        tvHelp = findViewById(R.id.tvHelp)
        ivHelpArrow = findViewById(R.id.ivHelpArrow)
    }

    /** Android 15(API 35)부터는 화면 가장자리까지 그려지므로 상태/내비게이션 바 여백과 아이콘 색을 맞춘다. */
    private fun applyEdgeToEdge() {
        val isNight = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.isAppearanceLightStatusBars = if (Build.VERSION.SDK_INT >= 35) false else !isNight
        controller.isAppearanceLightNavigationBars = !isNight
    }

    private fun setupInsets() {
        val root = findViewById<View>(R.id.root)
        val header = findViewById<View>(R.id.header)
        val content = findViewById<View>(R.id.content)
        val headerTop = header.paddingTop
        val contentBottom = content.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            header.updatePadding(top = headerTop + bars.top)
            content.updatePadding(bottom = contentBottom + bars.bottom)
            insets
        }
    }

    private fun versionName(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: "1.07"
    } catch (_: Exception) {
        "1.07"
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
        if (account != null) {
            val email = account.email ?: "Google 계정"
            tvAvatar.text = email.substringBefore("@").take(1).uppercase().ifBlank { "G" }
            tvAccountCaption.text = "Google 계정 연결됨"
            tvAccountName.text = email
            tvAccountSub.text = "YouTube 업로드 · Drive 권한 연결됨"
            btnSignIn.visibility = View.GONE
            btnSignOut.visibility = View.VISIBLE
        } else {
            tvAvatar.text = "G"
            tvAccountCaption.text = "Google 계정"
            tvAccountName.text = "로그인 안 됨"
            tvAccountSub.text = "Google 계정을 연결해 주세요"
            btnSignIn.visibility = View.VISIBLE
            btnSignOut.visibility = View.GONE
        }
    }

    private fun updateTargetUi() {
        val ytSelected = selectedTarget == "youtube"
        styleToggleButton(btnTargetYoutube, ytSelected)
        styleToggleButton(btnTargetDrive, !ytSelected)
        tvTargetHint.text = if (ytSelected) {
            "새로 고르는 파일은 YouTube에 비공개로 올라갑니다"
        } else {
            "새로 고르는 파일은 Drive › YT-up 폴더로 올라갑니다"
        }
    }

    private fun styleToggleButton(btn: MaterialButton, selected: Boolean) {
        if (selected) {
            btn.backgroundTintList = ColorStateList.valueOf(color(R.color.brand_primary))
            btn.setTextColor(color(R.color.brand_on_primary))
            btn.iconTint = ColorStateList.valueOf(color(R.color.brand_on_primary))
            btn.strokeWidth = 0
        } else {
            btn.backgroundTintList = ColorStateList.valueOf(color(R.color.card_surface))
            btn.setTextColor(color(R.color.text_secondary))
            btn.iconTint = ColorStateList.valueOf(color(R.color.text_secondary))
            btn.strokeWidth = resources.displayMetrics.density.toInt().coerceAtLeast(1)
            btn.strokeColor = ColorStateList.valueOf(color(R.color.outline_color))
        }
    }

    private fun color(res: Int): Int = ContextCompat.getColor(this, res)

    private fun styleChip(tv: TextView, bgRes: Int, fgRes: Int, label: String) {
        tv.text = label
        tv.backgroundTintList = ColorStateList.valueOf(color(bgRes))
        tv.setTextColor(color(fgRes))
    }

    private fun syncTitles() {
        for (i in 0 until queueContainer.childCount) {
            val v = queueContainer.getChildAt(i)
            val et = v.findViewById<TextInputEditText?>(R.id.etTitle) ?: continue
            if (i < queue.size) {
                val t = et.text?.toString()?.trim().orEmpty()
                if (t.isNotBlank()) queue[i].title = t
            }
        }
    }

    /** 서비스가 저장한 큐(진행률·상태)를 화면에 반영한다. 제목 입력 중에는 입력 값을 덮지 않는다. */
    private fun syncFromStore() {
        val stored = QueueStore.load(this)
        val editing = queueContainer.findFocus() != null
        if (stored.size != queue.size || stored.indices.any { stored[it].uri != queue[it].uri }) {
            if (!editing) {
                queue = stored.toMutableList()
                renderQueue()
            }
            return
        }
        var changed = false
        for (i in stored.indices) {
            val cur = queue[i]
            val s = stored[i]
            val titleDiff = !editing && cur.title != s.title
            if (cur.status != s.status || cur.progress != s.progress || cur.error != s.error ||
                cur.target != s.target || titleDiff
            ) {
                cur.status = s.status
                cur.progress = s.progress
                cur.error = s.error
                cur.target = s.target
                if (!editing) cur.title = s.title
                changed = true
            }
        }
        if (changed && !editing) renderQueue()
    }

    private fun renderQueue() {
        queueContainer.removeAllViews()
        val size = queue.size
        tvQueueCount.text = "$size / ${QueueStore.MAX}"
        val done = queue.count { it.status == "완료" || it.status == "건너뜀" }
        val failed = queue.count { it.status == "실패" }
        val uploading = queue.count { it.status == "업로드 중" }
        progressOverall.progress = if (size == 0) 0 else done * 100 / size
        tvQueueSummary.text = if (size == 0) {
            "아직 선택한 동영상이 없습니다"
        } else {
            buildString {
                append("완료 $done/$size")
                if (uploading > 0) append(" · 업로드 중 $uploading")
                if (failed > 0) append(" · 실패 $failed")
            }
        }
        layoutEmptyState.visibility = if (size == 0) View.VISIBLE else View.GONE
        queueContainer.visibility = if (size == 0) View.GONE else View.VISIBLE
        for (i in queue.indices) {
            val view = layoutInflater.inflate(R.layout.item_queue, queueContainer, false)
            bindItem(view, i, queue[i])
            queueContainer.addView(view)
        }
    }

    private fun bindItem(view: View, index: Int, item: QueueItem) {
        val tvIndex = view.findViewById<TextView>(R.id.tvIndex)
        val etTitle = view.findViewById<TextInputEditText>(R.id.etTitle)
        val tvStatusChip = view.findViewById<TextView>(R.id.tvStatusChip)
        val tvTargetChip = view.findViewById<TextView>(R.id.tvTargetChip)
        val tvPercent = view.findViewById<TextView>(R.id.tvPercent)
        val progressItem = view.findViewById<LinearProgressIndicator>(R.id.progressItem)
        val tvMessage = view.findViewById<TextView>(R.id.tvItemMessage)

        tvIndex.text = (index + 1).toString()
        etTitle.setText(item.title)
        etTitle.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (index < queue.size) queue[index].title = s?.toString() ?: ""
            }
        })

        // 업로드 대상 칩
        if (item.target == "drive") {
            styleChip(tvTargetChip, R.color.brand_secondary_container, R.color.brand_on_secondary_container, "Drive · YT-up")
        } else {
            styleChip(tvTargetChip, R.color.brand_primary_container, R.color.brand_on_primary_container, "YouTube 비공개")
        }

        // 상태 칩 + 진행률 + 안내 문구
        tvMessage.visibility = View.GONE
        tvMessage.setTextIsSelectable(false)
        tvMessage.setOnLongClickListener(null)
        tvMessage.setTextColor(color(R.color.text_secondary))
        tvPercent.text = ""
        progressItem.progress = 0
        progressItem.setIndicatorColor(color(R.color.brand_primary))

        when (item.status) {
            "업로드 중" -> {
                styleChip(tvStatusChip, R.color.status_info_bg, R.color.status_info, "업로드 중")
                progressItem.progress = item.progress
                progressItem.setIndicatorColor(color(R.color.status_info))
                tvPercent.text = "${item.progress}%"
            }
            "완료" -> {
                styleChip(tvStatusChip, R.color.status_success_bg, R.color.status_success, "완료")
                progressItem.progress = 100
                progressItem.setIndicatorColor(color(R.color.status_success))
                tvPercent.text = "100%"
                tvMessage.visibility = View.VISIBLE
                tvMessage.setTextColor(color(R.color.status_success))
                tvMessage.text = if (item.target == "drive") {
                    "Drive › YT-up 폴더로 업로드 완료"
                } else {
                    "YouTube에 비공개로 업로드 완료"
                }
            }
            "건너뜀" -> {
                styleChip(tvStatusChip, R.color.status_warning_bg, R.color.status_warning, "건너뜀")
                progressItem.progress = 100
                progressItem.setIndicatorColor(color(R.color.status_warning))
                tvPercent.text = "100%"
                tvMessage.visibility = View.VISIBLE
                tvMessage.text = "드라이브에 같은 이름·크기 파일이 이미 있어 건너뛰었습니다"
            }
            "실패" -> {
                styleChip(tvStatusChip, R.color.status_error_bg, R.color.status_error, "실패")
                progressItem.progress = item.progress
                progressItem.setIndicatorColor(color(R.color.status_error))
                tvPercent.text = if (item.progress > 0) "${item.progress}%" else ""
                tvMessage.visibility = View.VISIBLE
                tvMessage.setTextColor(color(R.color.status_error))
                tvMessage.setTextIsSelectable(true)
                tvMessage.text = "실패 사유 (길게 눌러 복사)\n${item.error}"
                tvMessage.setOnLongClickListener {
                    copyText(item.error)
                    true
                }
            }
            else -> {
                styleChip(tvStatusChip, R.color.chip_neutral_bg, R.color.chip_neutral_fg, "대기")
            }
        }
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
        showTransientStatus(QueueStore.summary(queue))
    }

    private fun refreshStatusText() {
        val s = getSharedPreferences("upload", MODE_PRIVATE)
            .getString("status", "") ?: ""
        if (s == lastPrefStatus) return
        lastPrefStatus = s
        tvStatus.text = s.ifBlank { "업로드 기록이 아직 없습니다" }
    }

    private fun showTransientStatus(msg: String) {
        tvStatus.text = msg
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
