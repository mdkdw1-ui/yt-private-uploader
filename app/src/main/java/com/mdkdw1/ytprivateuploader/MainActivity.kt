package com.mdkdw1.ytprivateuploader

import android.Manifest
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
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.gms.auth.api.signin.GoogleSignIn
import com.google.android.gms.auth.api.signin.GoogleSignInOptions
import com.google.android.gms.common.api.Scope

class MainActivity : AppCompatActivity() {

    private var selectedUri: Uri? = null
    private lateinit var accountText: TextView
    private lateinit var fileText: TextView
    private lateinit var statusText: TextView
    private lateinit var titleInput: EditText

    private val signInLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val task = GoogleSignIn.getSignedInAccountFromIntent(result.data)
        try {
            val account = task.result
            toast("로그인 완료: ${account.email}")
        } catch (e: Exception) {
            toast("로그인 실패: ${e.message}\nGoogle Cloud OAuth에 이 앱의 SHA-1과 패키지(com.mdkdw1.ytprivateuploader)가 등록됐는지 확인하세요.")
        }
        refreshAccount()
    }

    private val pickVideo = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            selectedUri = uri
            try {
                contentResolver.takePersistableUriPermission(
                    uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: Exception) { }
            val name = queryName(uri)
            fileText.text = "선택됨: $name"
            if (titleInput.text.isNullOrBlank()) {
                titleInput.setText(name.substringBeforeLast('.'))
            }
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
            text = "유튜브 비공개 업로더"
            textSize = 24f
            gravity = Gravity.CENTER
        })
        root.addView(TextView(this).apply {
            text = "동영상을 유튜브에 비공개(private)로만 백그라운드 업로드합니다.\n\n" +
                "⚠️ 처음 한 번은 Google Cloud Console에서 OAuth 클라이언트(Android)를 만들어 " +
                "이 앱의 SHA-1 지문과 패키지 이름 com.mdkdw1.ytprivateuploader 를 등록하고, " +
                "YouTube Data API v3를 사용 설정해야 로그인이 동작합니다."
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

        fileText = TextView(this).apply {
            text = "선택된 동영상 없음"
            textSize = 16f
            setPadding(0, pad, 0, 0)
        }
        root.addView(fileText)
        root.addView(Button(this).apply {
            text = "동영상 선택"
            setOnClickListener { pickVideo.launch(arrayOf("video/*")) }
        })

        titleInput = EditText(this).apply { hint = "동영상 제목" }
        root.addView(titleInput)

        root.addView(Button(this).apply {
            text = "비공개로 백그라운드 업로드 시작"
            setOnClickListener { startUpload() }
        })

        statusText = TextView(this).apply {
            textSize = 15f
            setPadding(0, pad, 0, 0)
        }
        root.addView(statusText)

        setContentView(ScrollView(this).apply { addView(root) })

        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        refreshAccount()
    }

    override fun onResume() {
        super.onResume()
        refreshAccount()
        statusText.text = getSharedPreferences("upload", MODE_PRIVATE)
            .getString("status", "업로드 기록 없음") ?: ""
    }

    private fun signInOptions(): GoogleSignInOptions =
        GoogleSignInOptions.Builder(GoogleSignInOptions.DEFAULT_SIGN_IN)
            .requestEmail()
            .requestScopes(Scope(UploadService.SCOPE))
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

    private fun startUpload() {
        val account = GoogleSignIn.getLastSignedInAccount(this)
        if (account == null) { toast("먼저 Google 계정 로그인하세요"); return }
        val uri = selectedUri
        if (uri == null) { toast("먼저 동영상을 선택하세요"); return }
        val title = titleInput.text.toString().trim()
            .ifBlank { queryName(uri).substringBeforeLast('.') }
        val intent = Intent(this, UploadService::class.java).apply {
            putExtra(UploadService.EXTRA_URI, uri.toString())
            putExtra(UploadService.EXTRA_TITLE, title)
        }
        ContextCompat.startForegroundService(this, intent)
        toast("백그라운드 업로드를 시작했습니다. 알림에서 진행률을 확인하세요.")
        statusText.text = "업로드 시작: $title"
    }

    private fun queryName(uri: Uri): String {
        var name = "video"
        contentResolver.query(uri, null, null, null, null)?.use { c ->
            val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && c.moveToFirst()) name = c.getString(idx) ?: name
        }
        return name
    }

    private fun toast(msg: String) =
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
}
