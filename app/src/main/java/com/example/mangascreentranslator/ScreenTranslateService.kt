package com.example.mangascreentranslator

import android.app.*
import android.content.Context
import android.content.Intent
import android.graphics.*
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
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
    private val recognizer = TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())

    private var screenWidth = 0
    private var screenHeight = 0
    private var screenDensity = 0

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        val metrics = resources.displayMetrics
        screenWidth = metrics.widthPixels
        screenHeight = metrics.heightPixels
        screenDensity = metrics.densityDpi

        initTranslatorEngine()
        startForegroundNotification()
        setupOverlayViews()
    }

    private fun initTranslatorEngine() {
        val prefs = getSharedPreferences("mst_prefs", Context.MODE_PRIVATE)
        val useOffline = prefs.getBoolean("use_offline", true)
        val modelFileName = prefs.getString("local_model_file", "") ?: ""
        val apiKey = prefs.getString("api_key", "") ?: ""

        translatorEngine = MangaTranslatorEngine(this).apply {
            currentMode = if (useOffline) EngineMode.OFFLINE_LOCAL_MODEL else EngineMode.CLOUD_CLAUDE_API
            claudeApiKey = apiKey
        }

        if (useOffline && modelFileName.isNotBlank()) {
            serviceScope.launch {
                translatorEngine.initOfflineModel(modelFileName)
            }
        }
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

        val projectionManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mediaProjection = projectionManager.getMediaProjection(resultCode, data)

        setupVirtualDisplay()
        return START_STICKY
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
            alpha = 0.85f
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
                            btnParams.x = initialX + dx
                            btnParams.y = initialY + dy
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
            true
        }

        windowManager.addView(floatingButton, btnParams)
    }

    private fun triggerTranslation() {
        floatingButton.text = "..."
        overlayView.clear()
        serviceScope.launch {
            delay(140)
            captureAndTranslate()
            withContext(Dispatchers.Main) {
                floatingButton.text = "번역"
            }
        }
    }

    private fun setupVirtualDisplay() {
        imageReader = ImageReader.newInstance(screenWidth, screenHeight, PixelFormat.RGBA_8888, 2)
        virtualDisplay = mediaProjection?.createVirtualDisplay(
            "MangaScreenCapture",
            screenWidth, screenHeight, screenDensity,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader?.surface, null, null
        )
    }

    private suspend fun captureAndTranslate() {
        val image = imageReader?.acquireLatestImage() ?: return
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
            if (validBlocks.isEmpty()) return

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

        startForeground(1001, notification)
    }

    override fun onDestroy() {
        super.onDestroy()
        serviceScope.cancel()
        translatorEngine.release()
        virtualDisplay?.release()
        mediaProjection?.stop()
        if (::overlayView.isInitialized) windowManager.removeView(overlayView)
        if (::floatingButton.isInitialized) windowManager.removeView(floatingButton)
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
