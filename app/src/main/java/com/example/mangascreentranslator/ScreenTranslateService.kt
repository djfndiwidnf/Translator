package com.example.mangascreentranslator

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.*
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.Toast
import androidx.core.app.NotificationCompat
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import kotlinx.coroutines.*
import kotlinx.coroutines.tasks.await
import kotlin.math.abs

class ScreenTranslateService : Service() {

    private lateinit var windowManager: WindowManager
    private lateinit var overlayView: OverlayView
    private lateinit var floatingButton: Button
    private lateinit var translatorEngine: MangaTranslatorEngine

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null

    private val serviceScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private val mainHandler = Handler(Looper.getMainLooper())
    private val recognizer = TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())

    private var screenWidth = 0
    private var screenHeight = 0
    private var screenDensity = 0
    private var isOverlayAdded = false
    private var isEngineReady = false

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        val metrics = resources.displayMetrics
        screenWidth = metrics.widthPixels
        screenHeight = metrics.heightPixels
        screenDensity = metrics.densityDpi

        translatorEngine = MangaTranslatorEngine(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val resultCode = intent?.getIntExtra("RESULT_CODE", Activity.RESULT_CANCELED) ?: return START_NOT_STICKY
        val data: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra("DATA", Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra("DATA")
        }
        if (data == null) return START_NOT_STICKY

        // 1. Android 14+ 포그라운드 서비스 타입 명시 실행
        startForegroundNotification()

        // 2. 오버레이 및 플로팅 버튼 즉시 생성
        if (!isOverlayAdded) {
            setupOverlayViews()
            isOverlayAdded = true
        }

        // 3. 번역 엔진 초기화 (오프라인 모델 로딩 또는 API 키 세팅)
        initTranslatorEngine()

        // 4. MediaProjection 초기화 (Android 14+ 필수 콜백 등록 포함)
        val projectionManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mediaProjection?.stop()
        mediaProjection = projectionManager.getMediaProjection(resultCode, data)?.apply {
            registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    mainHandler.post {
                        stopSelf()
                    }
                }
            }, mainHandler)
        }

        setupVirtualDisplay()
        return START_STICKY
    }

    private fun initTranslatorEngine() {
        val prefs = getSharedPreferences("mst_prefs", Context.MODE_PRIVATE)
        val useOffline = prefs.getBoolean("use_offline", true)
        val modelFileName = prefs.getString("local_model_file", "") ?: ""
        val apiKey = prefs.getString("api_key", "") ?: ""

        translatorEngine.currentMode = if (useOffline) EngineMode.OFFLINE_LOCAL_MODEL else EngineMode.CLOUD_CLAUDE_API
        translatorEngine.claudeApiKey = apiKey

        if (useOffline) {
            isEngineReady = false
            floatingButton.text = "로딩.."
            serviceScope.launch {
                val success = translatorEngine.initOfflineModel(modelFileName)
                withContext(Dispatchers.Main) {
                    isEngineReady = success
                    floatingButton.text = if (success) "번역" else "모델없음"
                    if (!success) {
                        Toast.makeText(this@ScreenTranslateService, "오프라인 모델 파일을 먼저 불러와주세요.", Toast.LENGTH_LONG).show()
                    }
                }
            }
        } else {
            isEngineReady = apiKey.isNotBlank()
            floatingButton.text = if (isEngineReady) "번역" else "키없음"
        }
    }

    private fun setupOverlayViews() {
        overlayView = OverlayView(this)
        val overlayParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        )
        windowManager.addView(overlayView, overlayParams)

        floatingButton = Button(this).apply {
            text = "번역"
            alpha = 0.92f
        }

        val btnParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = 24
            y = 220
        }

        floatingButton.setOnTouchListener(object : View.OnTouchListener {
            private var initialX = 0
            private var initialY = 0
            private var initialTouchX = 0f
            private var initialTouchY = 0f
            private var isDragging = false

            override fun onTouch(v: View, event: MotionEvent): Boolean {
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        initialX = btnParams.x
                        initialY = btnParams.y
                        initialTouchX = event.rawX
                        initialTouchY = event.rawY
                        isDragging = false
                        return false
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = (initialTouchX - event.rawX).toInt()
                        val dy = (event.rawY - initialTouchY).toInt()
                        if (abs(dx) > 10 || abs(dy) > 10) {
                            isDragging = true
                            btnParams.x = (initialX + dx).coerceIn(0, screenWidth - 150)
                            btnParams.y = (initialY + dy).coerceIn(0, screenHeight - 150)
                            windowManager.updateViewLayout(floatingButton, btnParams)
                        }
                        return true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (!isDragging) {
                            triggerTranslation()
                        }
                        return true
                    }
                }
                return false
            }
        })

        floatingButton.setOnLongClickListener {
            overlayView.clear()
            Toast.makeText(this, "번역 오버레이 지움", Toast.LENGTH_SHORT).show()
            true
        }

        windowManager.addView(floatingButton, btnParams)
    }

    private fun triggerTranslation() {
        if (!isEngineReady) {
            Toast.makeText(this, "모델 로딩 중이거나 설정(모델/API키)이 완료되지 않았습니다.", Toast.LENGTH_SHORT).show()
            return
        }
        floatingButton.text = "..."
        overlayView.clear()
        serviceScope.launch {
            delay(180)
            captureAndTranslate()
            withContext(Dispatchers.Main) {
                floatingButton.text = "번역"
            }
        }
    }

    private fun setupVirtualDisplay() {
        virtualDisplay?.release()
        imageReader?.close()
        imageReader = ImageReader.newInstance(screenWidth, screenHeight, PixelFormat.RGBA_8888, 3)
        virtualDisplay = mediaProjection?.createVirtualDisplay(
            "MangaScreenCapture",
            screenWidth, screenHeight, screenDensity,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader?.surface, null, mainHandler
        )
    }

    private suspend fun captureAndTranslate() {
        val image = imageReader?.acquireLatestImage() ?: imageReader?.acquireNextImage()
        if (image == null) {
            withContext(Dispatchers.Main) {
                Toast.makeText(this@ScreenTranslateService, "화면을 한 번 터치한 뒤 다시 눌러주세요.", Toast.LENGTH_SHORT).show()
            }
            return
        }

        val planes = image.planes
        val buffer = planes[0].buffer
        val pixelStride = planes[0].pixelStride
        val rowStride = planes[0].rowStride
        val rowPadding = rowStride - pixelStride * screenWidth

        val bitmap = Bitmap.createBitmap(
            screenWidth + rowPadding / pixelStride,
            screenHeight,
            Bitmap.Config.ARGB_8888
        )
        bitmap.copyPixelsFromBuffer(buffer)
        image.close()

        val croppedBitmap = Bitmap.createBitmap(bitmap, 0, 0, screenWidth, screenHeight)

        try {
            val inputImage = InputImage.fromBitmap(croppedBitmap, 0)
            val visionText = recognizer.process(inputImage).await()

            val validBlocks = visionText.textBlocks.filter {
                it.boundingBox != null && it.text.isNotBlank()
            }
            if (validBlocks.isEmpty()) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@ScreenTranslateService, "인식된 일본어 글자가 없습니다.", Toast.LENGTH_SHORT).show()
                }
                return
            }

            val rawTexts = validBlocks.map { it.text.replace("\n", " ").trim() }
            val translatedTexts = translatorEngine.translateBatch(rawTexts)

            val translatedBlocks = validBlocks.mapIndexed { index, block ->
                val box = block.boundingBox!!
                val bgColor = sampleBubbleBackgroundColor(croppedBitmap, box)
                val textColor = if (isColorDark(bgColor)) Color.WHITE else Color.BLACK
                TranslatedBlock(
                    boundingBox = box,
                    translatedText = translatedTexts.getOrElse(index) { "" },
                    bgColor = bgColor,
                    textColor = textColor
                )
            }
            overlayView.updateTranslations(translatedBlocks)
        } catch (e: Exception) {
            withContext(Dispatchers.Main) {
                Toast.makeText(this@ScreenTranslateService, "번역 오류: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        } finally {
            croppedBitmap.recycle()
            bitmap.recycle()
        }
    }

    private fun sampleBubbleBackgroundColor(bitmap: Bitmap, box: Rect): Int {
        val sampleX = box.centerX().coerceIn(0, bitmap.width - 1)
        val sampleY = (box.top - 4).coerceAtLeast(0).coerceIn(0, bitmap.height - 1)
        return bitmap.getPixel(sampleX, sampleY)
    }

    private fun isColorDark(color: Int): Boolean {
        val darkness = 1 - (0.299 * Color.red(color) + 0.587 * Color.green(color) + 0.114 * Color.blue(color)) / 255
        return darkness >= 0.5
    }

    private fun startForegroundNotification() {
        val channelId = "manga_translator_channel"
        val channel = NotificationChannel(channelId, "화면 번역기", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)

        val notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle("Manga Screen Translator 실행 중")
            .setContentText("플로팅 '번역' 버튼을 탭하면 번역되고, 길게 누르면 지워집니다.")
            .setSmallIcon(android.R.drawable.ic_menu_search)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(1001, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(1001, notification)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        serviceScope.cancel()
        translatorEngine.release()
        virtualDisplay?.release()
        mediaProjection?.stop()
        if (isOverlayAdded) {
            try {
                windowManager.removeView(overlayView)
                windowManager.removeView(floatingButton)
            } catch (_: Exception) {}
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
