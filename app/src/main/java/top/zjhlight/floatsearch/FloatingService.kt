package top.zjhlight.floatsearch

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import androidx.core.graphics.createBitmap
import androidx.core.net.toUri
import androidx.core.graphics.toColorInt

// 🛠️ 定义题目数据结构
data class Question(
    val q: String,        // 题干
    val a: List<String>,  // 选项数组
    val ans: String       // 正确答案 (如 "C", "ABC", "B")
)

class FloatingService : Service() {

    private lateinit var windowManager: WindowManager
    private var floatingView: View? = null
    private lateinit var layoutParams: WindowManager.LayoutParams

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private lateinit var imageReader: ImageReader

    private var screenWidth = 1080
    private var screenHeight = 2400
    private var screenDensity = 400

    private val recognizer = TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
    private val mainHandler = Handler(Looper.getMainLooper())

    // 内存题库缓存
    private val questionBank = mutableListOf<Question>()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        getScreenMetrics()
        startInitialForegroundService()
    }

    private fun getScreenMetrics() {
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val metrics = DisplayMetrics()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // Android 11 及以上高版本的标准获取真实分辨率方法
            val windowMetrics = windowManager.currentWindowMetrics
            val bounds = windowMetrics.bounds
            screenWidth = bounds.width()
            screenHeight = bounds.height()
        } else {
            // 老版本的兼容方法
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(metrics)
            screenWidth = metrics.widthPixels
            screenHeight = metrics.heightPixels
        }
        // 获取屏幕密度，用于虚拟显示屏的配置
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getMetrics(metrics)
        screenDensity = metrics.densityDpi
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 接收录屏 Intent
        val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra("SCREEN_CAPTURE_INTENT", Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra("SCREEN_CAPTURE_INTENT")
        }

        // ✨ 接收从 MainActivity 传过来的题库文件路径 (如果有的话)
        val fileUriString = intent?.getStringExtra("TIKU_URI")
        if (fileUriString != null) {
            loadQuestionBank(fileUriString.toUri())
        }

        if (resultData != null && mediaProjection == null) {
            val mpManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val mp = mpManager.getMediaProjection(Activity.RESULT_OK, resultData)
            mediaProjection = mp

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                mp?.registerCallback(object : MediaProjection.Callback() {
                    override fun onStop() {
                        super.onStop()
                        stopSelf()
                    }
                }, mainHandler)
            }

            updateServiceToMediaProjection()

            imageReader = ImageReader.newInstance(screenWidth, screenHeight, PixelFormat.RGBA_8888, 2)
            virtualDisplay = mp?.createVirtualDisplay(
                "ScreenCapture", screenWidth, screenHeight, screenDensity,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                imageReader.surface, null, null
            )

            showFloatingWindow()
        }
        return START_NOT_STICKY
    }

    // 解析固定格式的本地题库
    private fun loadQuestionBank(uri: Uri) {
        try {
            questionBank.clear()
            contentResolver.openInputStream(uri)?.use { inputStream ->
                BufferedReader(InputStreamReader(inputStream)).use { reader ->
                    var line: String?
                    while (reader.readLine().also { line = it } != null) {
                        val trimmed = line!!.trim()
                        if (trimmed.isEmpty()) continue
                        try {
                            val json = JSONObject(trimmed)
                            val q = json.getString("q")
                            val ans = json.getString("ans")
                            val aArray = json.getJSONArray("a")
                            val aList = mutableListOf<String>()
                            for (i in 0 until aArray.length()) {
                                aList.add(aArray.getString(i))
                            }
                            questionBank.add(Question(q, aList, ans))
                        } catch (e: Exception) {
                            // 跳过单行解析失败的脏数据
                            e.printStackTrace()
                        }
                    }
                }
            }
            mainHandler.post {
                updateNoticeText("成功导入题库，共 ${questionBank.size} 道题")
            }
        } catch (e: Exception) {
            e.printStackTrace()
            mainHandler.post { updateNoticeText("题库读取失败: ${e.localizedMessage}") }
        }
    }

    private var resultTextView: TextView? = null
    private fun updateNoticeText(text: String) {
        resultTextView?.text = text
    }

    private fun showFloatingWindow() {
        if (floatingView != null) return

        layoutParams = WindowManager.LayoutParams().apply {
            type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            format = PixelFormat.TRANSLUCENT
            flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            width = WindowManager.LayoutParams.WRAP_CONTENT
            height = WindowManager.LayoutParams.WRAP_CONTENT
            gravity = Gravity.TOP or Gravity.START
            x = 100
            y = 400
        }

        val linearLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor("#FA111111".toColorInt()) // 带有透明度的深黑背景
            setPadding(35, 35, 35, 35)
        }

        resultTextView = TextView(this).apply {
            text = if (questionBank.isEmpty()) "请先在主界面选择导入题库" else "题库已就绪，等待截屏识别"
            setTextColor(android.graphics.Color.WHITE)
            textSize = 14f
            maxLines = 15
        }

        val searchButton = Button(this).apply {
            text = "⚡ 一键精准搜题 ⚡"
            setOnClickListener {
                if (questionBank.isEmpty()) {
                    resultTextView?.text = "❌ 错误：题库为空，请先在App主页导入题库文件！"
                    return@setOnClickListener
                }

                resultTextView?.text = "正在捕捉屏幕文字..."
                val bitmap = captureCurrentScreen()

                if (bitmap != null) {
                    val image = InputImage.fromBitmap(bitmap, 0)
                    recognizer.process(image)
                        .addOnSuccessListener { visionText ->
                            val ocrText = visionText.text.replace("\\s+".toRegex(), "") // 去掉所有空格以便匹配
                            if (ocrText.isNotBlank()) {
                                // 核心算法：从本地题库检索最匹配的题
                                matchAndShowAnswer(ocrText)
                            } else {
                                resultTextView?.text = "未能识别到屏幕文字"
                            }
                        }
                        .addOnFailureListener { e ->
                            resultTextView?.text = "OCR 出错: ${e.localizedMessage}"
                        }
                } else {
                    resultTextView?.text = "截图失败，请重试"
                }
            }
        }

        linearLayout.addView(searchButton)
        linearLayout.addView(resultTextView)
        floatingView = linearLayout

        setupDragListener(linearLayout)
        windowManager.addView(floatingView, layoutParams)
    }

    // ✨ 本地题库模糊搜索匹配核心算法
    private fun matchAndShowAnswer(ocrText: String) {
        if (questionBank.isEmpty()) return

        var bestMatchQuestion: Question? = null
        var maxLcsLength = 0
        var bestMatchRatio = 0.0

        // 预处理 OCR 文本：去掉所有标点符号和空白，只留核心汉字和字母
        val cleanOcr = ocrText.replace("[\\s\\p{Punct}\\p{IsPunctuation}]".toRegex(), "")

        for (item in questionBank) {
            // 预处理题库题干
            val cleanQ = item.q.replace("[\\s\\p{Punct}\\p{IsPunctuation}]".toRegex(), "")

            // 计算两者的最长公共子序列长度
            val lcsLength = computeLCS(cleanOcr, cleanQ)

            // 计算相似度比例 = 公共子序列长度 / 题库题目的总长度
            val ratio = lcsLength.toDouble() / cleanQ.length

            // 策略：优先选择连续匹配字数最多，且相似度比例最高的题目
            if (lcsLength > maxLcsLength || (lcsLength == maxLcsLength && ratio > bestMatchRatio)) {
                maxLcsLength = lcsLength
                bestMatchRatio = ratio
                bestMatchQuestion = item
            }
        }

        // 🛠️ 设定严格的防瞎配阈值：
        // 1. 最长公共子序列至少要有 6 个字相同
        // 2. 相似度比例至少要达到 40% 以上（防止题目太长导致强行匹配）
        if (bestMatchQuestion != null && maxLcsLength >= 6 && bestMatchRatio >= 0.4) {
            val sb = StringBuilder()
            sb.append("📌 最佳匹配题干 (相似度: ${(bestMatchRatio * 100).toInt()}%):\n")
                .append(bestMatchQuestion.q).append("\n\n")

            val ans = bestMatchQuestion.ans.uppercase().trim()
            val options = bestMatchQuestion.a

            sb.append("💡 题型: ")
            when {
                options.size == 2 && (options.contains("对") || options.contains("错") || options.contains("正确") || options.contains("错误")) -> sb.append("【判断题】\n")
                ans.length > 1 -> sb.append("【多选题】\n")
                else -> sb.append("【单选题】\n")
            }

            sb.append("🔥 正确答案: ").append(ans).append("\n")
            sb.append("------------------------\n")

            // 渲染选项并精准高亮
            for (i in options.indices) {
                val optionLetter = ('A' + i).toString()
                if (ans.contains(optionLetter)) {
                    sb.append("⭐ [").append(optionLetter).append("] ").append(options[i]).append(" ✔️\n")
                } else {
                    sb.append("   [").append(optionLetter).append("] ").append(options[i]).append("\n")
                }
            }

            resultTextView?.text = sb.toString()
        } else {
            resultTextView?.text = "🔍 未能在题库中找到高度相似的题目\n\n" +
                    "💡 提示：请确保悬浮窗未遮挡完整题干。\n" +
                    "(📸 OCR 识别到: ${if(ocrText.length > 30) ocrText.take(30)+"..." else ocrText})"
        }
    }

    // ✨ 标准动态规划实现最长公共子序列 (LCS)
    private fun computeLCS(str1: String, str2: String): Int {
        val n = str1.length
        val m = str2.length
        if (n == 0 || m == 0) return 0

        // 空间优化：使用一维数组降低内存开销
        var dp = IntArray(m + 1)
        for (i in 1..n) {
            var prev = 0
            for (j in 1..m) {
                val temp = dp[j]
                if (str1[i - 1] == str2[j - 1]) {
                    dp[j] = prev + 1
                } else {
                    dp[j] = mutableListOf(dp[j], dp[j - 1]).maxOrNull() ?: 0
                }
                prev = temp
            }
        }
        return dp[m]
    }

    // 拖动监听逻辑
    private fun setupDragListener(view: View) {
        view.setOnTouchListener(object : View.OnTouchListener {
            private var initialX: Int = 0
            private var initialY: Int = 0
            private var initialTouchX: Float = 0f
            private var initialTouchY: Float = 0f
            override fun onTouch(v: View, event: MotionEvent): Boolean {
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        initialX = layoutParams.x
                        initialY = layoutParams.y
                        initialTouchX = event.rawX
                        initialTouchY = event.rawY
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        layoutParams.x = initialX + (event.rawX - initialTouchX).toInt()
                        layoutParams.y = initialY + (event.rawY - initialTouchY).toInt()
                        if (floatingView != null) {
                            windowManager.updateViewLayout(floatingView, layoutParams)
                        }
                        return true
                    }
                }
                return false
            }
        })
    }

    private fun captureCurrentScreen(): Bitmap? {
        val image = imageReader.acquireLatestImage() ?: return null
        try {
            val planes = image.planes
            val buffer = planes[0].buffer
            val pixelStride = planes[0].pixelStride
            val rowStride = planes[0].rowStride
            val rowPadding = rowStride - pixelStride * screenWidth

            val bitmap = createBitmap(screenWidth + rowPadding / pixelStride, screenHeight)
            bitmap.copyPixelsFromBuffer(buffer)
            val cleanBitmap = Bitmap.createBitmap(bitmap, 0, 0, screenWidth, screenHeight)

            if (floatingView != null) {
                val floatX = layoutParams.x.toFloat()
                val floatY = layoutParams.y.toFloat()
                val floatWidth = floatingView!!.width.toFloat()
                val floatHeight = floatingView!!.height.toFloat()
                val canvas = android.graphics.Canvas(cleanBitmap)
                val paint = android.graphics.Paint().apply {
                    color = android.graphics.Color.BLACK
                    style = android.graphics.Paint.Style.FILL
                }
                canvas.drawRect(floatX, floatY, floatX + floatWidth, floatY + floatHeight, paint)
            }
            return cleanBitmap
        } catch (e: Exception) {
            e.printStackTrace()
            return null
        } finally {
            image.close()
        }
    }

    private fun startInitialForegroundService() {
        val channelId = "float_search_channel"
        val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(channelId, "搜题服务后台运行", NotificationManager.IMPORTANCE_LOW)
            notificationManager.createNotificationChannel(channel)
        }
        val notification: Notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle("悬浮窗搜题助手已启动").setContentText("正在运行...").setSmallIcon(android.R.drawable.ic_menu_info_details).build()
        startForeground(1, notification)
    }

    private fun updateServiceToMediaProjection() {
        val channelId = "float_search_channel"
        val notification: Notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle("悬浮窗搜题助手已就绪").setContentText("题库检索内核已开启").setSmallIcon(android.R.drawable.ic_menu_info_details).build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(1, notification)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (floatingView != null) windowManager.removeView(floatingView)
        virtualDisplay?.release()
        mediaProjection?.stop()
        recognizer.close()
    }
}