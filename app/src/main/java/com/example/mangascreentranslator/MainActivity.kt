package com.example.mangascreentranslator

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.provider.Settings
import android.view.View
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.materialswitch.MaterialSwitch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

class MainActivity : AppCompatActivity() {

    private lateinit var projectionManager: MediaProjectionManager
    private lateinit var modeSwitch: MaterialSwitch
    private lateinit var modeStatusText: TextView
    private lateinit var offlineContainer: LinearLayout
    private lateinit var apiContainer: LinearLayout
    private lateinit var modelFileStatusText: TextView
    private lateinit var apiKeyInput: EditText

    private val prefs by lazy { getSharedPreferences("mst_prefs", Context.MODE_PRIVATE) }

    private val modelPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        modelFileStatusText.text = "모델 파일 복사 중... (10~20초 소요, 창을 닫지 마세요)"
        lifecycleScope.launch(Dispatchers.IO) {
            val fileName = getFileName(uri) ?: "local_model.task"
            val destFile = File(getExternalFilesDir(null), fileName)
            contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(destFile).use { output ->
                    input.copyTo(output)
                }
            }
            prefs.edit().putString("local_model_file", fileName).apply()
            withContext(Dispatchers.Main) {
                modelFileStatusText.text = "준비된 모델: $fileName"
                Toast.makeText(this@MainActivity, "오프라인 모델 등록 완료!", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private val captureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            saveCurrentSettings()
            val serviceIntent = Intent(this, ScreenTranslateService::class.java).apply {
                putExtra("RESULT_CODE", result.resultCode)
                putExtra("DATA", result.data)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(serviceIntent)
            } else {
                startService(serviceIntent)
            }
            moveTaskToBack(true)
        } else {
            Toast.makeText(this, "화면 캡처 권한이 취소되었습니다.", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        projectionManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(56, 80, 56, 56)
        }

        val title = TextView(this).apply {
            text = "Manga Screen Translator"
            textSize = 24f
            setPadding(0, 0, 0, 32)
        }

        modeStatusText = TextView(this).apply {
            textSize = 16f
            setPadding(0, 0, 0, 12)
        }

        modeSwitch = MaterialSwitch(this).apply {
            text = "번역 엔진 전환 (OFF: 오프라인 모델 / ON: Claude API)"
            isChecked = !prefs.getBoolean("use_offline", true)
            setOnCheckedChangeListener { _, isChecked ->
                updateModeUI(!isChecked)
            }
        }

        offlineContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 24, 0, 24)
        }
        val savedModel = prefs.getString("local_model_file", null)
        modelFileStatusText = TextView(this).apply {
            text = if (savedModel != null) "준비된 모델: $savedModel" else "등록된 모델 없음 (.task / .bin 파일 선택 필요)"
            setPadding(0, 0, 0, 16)
        }
        val pickModelBtn = Button(this).apply {
            text = "폰 저장소에서 로컬 모델(.task/.bin) 불러오기"
            setOnClickListener { modelPickerLauncher.launch(arrayOf("*/*")) }
        }
        offlineContainer.addView(modelFileStatusText)
        offlineContainer.addView(pickModelBtn)

        apiContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 24, 0, 24)
        }
        apiKeyInput = EditText(this).apply {
            hint = "Claude API 키 입력 (sk-ant-...)"
            setText(prefs.getString("api_key", ""))
        }
        apiContainer.addView(apiKeyInput)

        val startBtn = Button(this).apply {
            text = "실시간 화면 번역 시작 (플로팅 버튼 띄우기)"
            setOnClickListener { checkPermissionsAndStart() }
        }

        val stopBtn = Button(this).apply {
            text = "번역 서비스 종료"
            setOnClickListener {
                stopService(Intent(this@MainActivity, ScreenTranslateService::class.java))
                Toast.makeText(this@MainActivity, "번역 서비스가 종료되었습니다.", Toast.LENGTH_SHORT).show()
            }
        }

        root.addView(title)
        root.addView(modeStatusText)
        root.addView(modeSwitch)
        root.addView(offlineContainer)
        root.addView(apiContainer)
        root.addView(startBtn)
        root.addView(stopBtn)

        setContentView(root)
        updateModeUI(!modeSwitch.isChecked)
    }

    private fun updateModeUI(isOffline: Boolean) {
        if (isOffline) {
            modeStatusText.text = "현재 모드: 완전 오프라인 온디바이스 모드"
            offlineContainer.visibility = View.VISIBLE
            apiContainer.visibility = View.GONE
        } else {
            modeStatusText.text = "현재 모드: 클라우드 API 모드"
            offlineContainer.visibility = View.GONE
            apiContainer.visibility = View.VISIBLE
        }
    }

    private fun saveCurrentSettings() {
        val isOffline = !modeSwitch.isChecked
        prefs.edit()
            .putBoolean("use_offline", isOffline)
            .putString("api_key", apiKeyInput.text.toString().trim())
            .apply()
    }

    private fun checkPermissionsAndStart() {
        saveCurrentSettings()

        // 1. 다른 앱 위에 표시 권한 체크
        if (!Settings.canDrawOverlays(this)) {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
            Toast.makeText(this, "'다른 앱 위에 표시' 권한을 허용해주세요.", Toast.LENGTH_LONG).show()
            return
        }

        // 2. 모델 파일 또는 API 키 누락 사전 체크
        val isOffline = !modeSwitch.isChecked
        if (isOffline) {
            val modelName = prefs.getString("local_model_file", "") ?: ""
            val modelFile = File(getExternalFilesDir(null), modelName)
            if (modelName.isBlank() || !modelFile.exists()) {
                Toast.makeText(this, "먼저 오프라인 모델(.task/.bin) 파일을 불러와주세요.", Toast.LENGTH_LONG).show()
                return
            }
        } else {
            if (apiKeyInput.text.toString().trim().isBlank()) {
                Toast.makeText(this, "Claude API 키를 먼저 입력해주세요.", Toast.LENGTH_LONG).show()
                return
            }
        }

        // 3. 화면 캡처 권한 요청
        captureLauncher.launch(projectionManager.createScreenCaptureIntent())
    }

    private fun getFileName(uri: Uri): String? {
        contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (cursor.moveToFirst() && nameIndex >= 0) {
                return cursor.getString(nameIndex)
            }
        }
        return null
    }
}
