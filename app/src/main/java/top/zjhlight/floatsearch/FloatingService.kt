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
import kotlin.math.abs
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.AbsoluteSizeSpan
import android.text.style.StyleSpan
import android.graphics.Typeface
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream

// 🛠️ 定义题目数据结构
data class Question(
    val q: String,        // 题干
    val a: List<String>,  // 选项数组
    val ans: String       // 正确答案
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
    private var isWindowLayerCreated = false
    private var currentLoadedUriString: String? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        getScreenMetrics()
        startInitialForegroundService()
    }

    private fun getScreenMetrics() {
        val metrics = DisplayMetrics()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val windowMetrics = windowManager.currentWindowMetrics
            val bounds = windowMetrics.bounds
            screenWidth = bounds.width()
            screenHeight = bounds.height()
        } else {
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(metrics)
            screenWidth = metrics.widthPixels
            screenHeight = metrics.heightPixels
        }
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getMetrics(metrics)
        screenDensity = metrics.densityDpi
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 🌟 1. 无论是不是重复启动，只要传了新题库 URI，就立刻加载更新
        val fileUriString = intent?.getStringExtra("TIKU_URI")
        if (fileUriString != null) {
            try {
                // 🌟 悬浮窗服务变聪明了：只要主页传进来的路径（或者是重复启动但内容变了），我们就加载
                // 为了防止主页覆盖了本地文件但路径名没变导致不刷新的问题，我们强制要求：只要是显式传了 TIKU_URI 进来，直接无条件重新加载最新的文件！
                loadQuestionBank(fileUriString.toUri())
                currentLoadedUriString = fileUriString
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }

        // 捞取录屏所需的 Intent 数据
        val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra("SCREEN_CAPTURE_INTENT", Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra("SCREEN_CAPTURE_INTENT")
        }

        // 🌟 2. 核心防线：只有在第一次启动时，才允许建立录屏通道和悬浮窗
        if (resultData != null && mediaProjection == null) {
            try {
                val mpManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                val mp = mpManager.getMediaProjection(Activity.RESULT_OK, resultData)
                mediaProjection = mp

                mp?.registerCallback(object : MediaProjection.Callback() {
                    override fun onStop() {
                        super.onStop()
                        stopSelf()
                    }
                }, mainHandler)

                updateServiceToMediaProjection()

                imageReader = ImageReader.newInstance(screenWidth, screenHeight, PixelFormat.RGBA_8888, 2)
                virtualDisplay = mp?.createVirtualDisplay(
                    "ScreenCapture", screenWidth, screenHeight, screenDensity,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    imageReader.surface, null, null
                )

                showFloatingWindow()

            } catch (e: Exception) {
                e.printStackTrace()
            }
        } else {
            // 🌟 3. 如果悬浮窗早已健在，只做色彩即时重绘
            applyCustomColors()
        }

        return START_NOT_STICKY
    }

    private fun loadQuestionBank(uri: Uri) {
        try {
            questionBank.clear()

            // 🚨 完美拆除地雷：只有当路径属于文档选择器（满足 content 且非微信分享）时，才允许申请持久权限
            // 如果是本地 file:// 沙盒路径，或者微信临时路径，直接跳过此行，防止崩溃跳出
            if (uri.scheme == "content" && uri.host == "com.android.externalstorage.documents") {
                try {
                    val takeFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION
                    contentResolver.takePersistableUriPermission(uri, takeFlags)
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }

            contentResolver.openInputStream(uri)?.use { inputStream ->
                BufferedReader(InputStreamReader(inputStream)).use { reader ->

                    var currentType = ""
                    var currentQ = ""
                    val currentOptions = mutableListOf<String>()
                    var successCount = 0

                    reader.forEachLine { originalLine ->
                        val line = originalLine.trim()
                        if (line.isEmpty()) return@forEachLine

                        // 🌟 1. 智能拦截旧版 JSONL 格式的一行
                        if (line.startsWith("{") && line.endsWith("}")) {
                            try {
                                val json = JSONObject(line)
                                val q = json.getString("q")
                                val ans = json.getString("ans")
                                val aArray = json.getJSONArray("a")
                                val aList = mutableListOf<String>()
                                for (i in 0 until aArray.length()) {
                                    aList.add(aArray.getString(i))
                                }
                                questionBank.add(Question(q, aList, ans))
                                successCount++
                            } catch (e: Exception) {
                                e.printStackTrace()
                            }
                            return@forEachLine
                        }

                        // ─── 2. 智能文本格式解析 ───
                        if (line.startsWith("[") && line.endsWith("]")) {
                            currentType = line.substring(1, line.length - 1)
                            return@forEachLine
                        }

                        if (line.startsWith("答案：") || line.startsWith("答案:")) {
                            var ansText = line.substring(3).trim()
                            if (currentType == "判断题") {
                                if (ansText == "对" || ansText == "正确") ansText = "A"
                                if (ansText == "错" || ansText == "错误") ansText = "B"
                            }

                            if (currentQ.isNotBlank()) {
                                if (currentType == "判断题" && currentOptions.isEmpty()) {
                                    currentOptions.add("对")
                                    currentOptions.add("错")
                                }
                                if (currentOptions.isNotEmpty()) {
                                    questionBank.add(Question(currentQ, currentOptions.toList(), ansText))
                                    successCount++
                                }
                            }
                            currentQ = ""
                            currentOptions.clear()
                            return@forEachLine
                        }

                        if (line.matches(Regex("^[A-F][\\.、：:].*"))) {
                            val optionContent = line.replaceFirst(Regex("^[A-F][\\.、：:]\\s*"), "").trim()
                            currentOptions.add(optionContent)
                            return@forEachLine
                        }

                        val cleanLine = if (currentQ.isEmpty()) {
                            line.replaceFirst(Regex("^\\d+[\\.、\\s]\\s*"), "").trim()
                        } else {
                            line
                        }
                        currentQ = if (currentQ.isEmpty()) cleanLine else "$currentQ\n$line"
                    }

                    // 渲染与通知反馈
                    mainHandler.post {
                        if (successCount > 0) {
                            val msg = "题库中有 $successCount 道题目"
                            updateNoticeText(msg)
                            android.widget.Toast.makeText(this@FloatingService, msg, android.widget.Toast.LENGTH_LONG).show()
                        } else {
                            val errorMsg = "❌ 导入失败：未识别到合法的题库格式。"
                            updateNoticeText(errorMsg)
                        }
                    }
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
            mainHandler.post {
                val failMsg = "⚠️ 题库读取崩溃: ${e.localizedMessage}"
                updateNoticeText(failMsg)
            }
        }
    }

    // 🌟 将外部共享过来的临时 URI 深度拷贝到本地私有目录，彻底摆脱外部权限枷锁
    private fun saveUriToPrivateStorage(uri: Uri): Uri? {
        try {
            val inputStream: InputStream? = contentResolver.openInputStream(uri)
            if (inputStream != null) {
                // 在本 App 的私有沙盒内建立一个固定命名的题库缓存文件
                val cacheFile = File(filesDir, "current_tiku_bank.db")

                // 如果之前有老题库，直接覆盖它
                if (cacheFile.exists()) { cacheFile.delete() }

                val outputStream = FileOutputStream(cacheFile)
                val buffer = ByteArray(4 * 1024) // 4KB 缓冲区
                var bytesRead: Int
                while (inputStream.read(buffer).also { bytesRead = it } != -1) {
                    outputStream.write(buffer, 0, bytesRead)
                }

                outputStream.flush()
                outputStream.close()
                inputStream.close()

                // 返回我们自己沙盒文件的安全 Uri
                return cacheFile.toUri()
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return null
    }

    private var resultTextView: TextView? = null
    private fun updateNoticeText(text: String) {
        resultTextView?.text = text
    }

    private var isMinimized = false

    // 🌟 先创建三个按钮的声明，以便后面在各自的点击事件和手势中无序互相引用
    private lateinit var searchButton: Button
    private lateinit var toggleButton: Button
    private lateinit var closeButton: Button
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

        val mainContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(25, 25, 25, 25)
            val gradientDrawable = android.graphics.drawable.GradientDrawable().apply {
                setColor("#EE1A1A1A".toColorInt())
                cornerRadius = 24f
            }
            background = gradientDrawable
        }

        resultTextView = TextView(this).apply {
            text = if (questionBank.isEmpty()) "⚠️ 请先在App主页导入题库" else "💡 题库已就绪，等待搜题"
            setTextColor(android.graphics.Color.WHITE)
            textSize = 14f
            maxLines = 12
            setPadding(10, 10, 10, 20)
        }
        mainContainer.addView(resultTextView)

        val buttonBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }

        searchButton = Button(this)
        toggleButton = Button(this)
        closeButton = Button(this)

        // 配置搜题按钮
        // 配置搜题按钮（完美统一为纯透明图标风格）
// 1. 配置搜题按钮（强行居中，只留图标）
        searchButton.apply {
            text = "" // 清空文字
            // 图标放在第一个参数（Left），其余为 0
            setCompoundDrawablesWithIntrinsicBounds(android.R.drawable.ic_menu_search, 0, 0, 0)
            setBackgroundColor(android.graphics.Color.TRANSPARENT) // 纯透明
            gravity = Gravity.CENTER // 强行居中
            setPadding(0, 0, 0, 0)   // 清空内边距，防止挤压图标
        }

        // 2. 配置关闭按钮（保持一模一样）
        closeButton.apply {
            text = ""
            setCompoundDrawablesWithIntrinsicBounds(android.R.drawable.ic_menu_close_clear_cancel, 0, 0, 0)
            setBackgroundColor(android.graphics.Color.TRANSPARENT)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 0)
            setOnClickListener { stopSelf() }
        }

        // 3. 配置隐藏按钮 (眼睛图标)
        // 配置隐藏按钮 (纯眼睛图标，拒绝汉字污染)
        // 配置隐藏按钮 (点击后连同悬浮窗背景一起蒸发)
        toggleButton.apply {
            setCompoundDrawablesWithIntrinsicBounds(android.R.drawable.ic_menu_view, 0, 0, 0)
            text = ""
            setBackgroundColor(android.graphics.Color.TRANSPARENT)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 0)

            setOnClickListener {
                isMinimized = !isMinimized
                if (isMinimized) {
                    // ─── 【进入极简隐藏状态】 ───
                    resultTextView?.visibility = View.GONE
                    searchButton.visibility = View.GONE
                    closeButton.visibility = View.GONE

                    text = ""
                    // 眼睛变绿
                    setCompoundDrawablesWithIntrinsicBounds(android.R.drawable.ic_menu_view, 0, 0, 0)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        compoundDrawableTintList = android.content.res.ColorStateList.valueOf(android.graphics.Color.GREEN)
                    }

                    // 🌟 核心魔法：将悬浮窗最外层的根布局背景直接扒光，变成 100% 纯透明！
                    // 这样原本多余的方块底色背景就彻底看不见了
                    floatingView?.setBackgroundColor(android.graphics.Color.TRANSPARENT)

                } else {
                    // ─── 【恢复完整显示状态】 ───
                    resultTextView?.visibility = View.VISIBLE
                    searchButton.visibility = View.VISIBLE
                    closeButton.visibility = View.VISIBLE

                    text = ""
                    // 眼睛恢复白色
//                    setCompoundDrawablesWithIntrinsicBounds(android.R.drawable.ic_menu_view, 0, 0, 0)
//                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
//                        compoundDrawableTintList = android.content.res.ColorStateList.valueOf(android.graphics.Color.WHITE)
//                    }
//
//                    // 🌟 核心恢复：把悬浮窗原本的底色重新穿回来
//
//                    floatingView?.setBackgroundColor("#CC000000".toColorInt())

                    applyCustomColors()
                }

                // 刷新物理视窗
                try {
                    windowManager.updateViewLayout(floatingView, layoutParams)
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
        }
        // 🌟 4. 关键所在：在组装工具栏时，强行给这三个按钮规定一模一样的“硬核正方形体积”
        // 100x100 像素既精致，又拥有非常舒服的防误触点击热区
        val params = LinearLayout.LayoutParams(100, 100).apply {
            setMargins(15, 0, 15, 0) // 按钮和按钮之间的左右间距
        }

        // 绑定点击（因为 searchButton 的 onClick 被抽离出来了，这里原封不动保留）
        searchButton.setOnClickListener {
            if (questionBank.isEmpty()) {
                resultTextView?.text = "❌ 错误：请先在App主页导入题库！"
                return@setOnClickListener
            }
            resultTextView?.text = "🔍 正在捕捉屏幕..."
            val bitmap = captureCurrentScreen()
            if (bitmap != null) {
                val image = InputImage.fromBitmap(bitmap, 0)
                recognizer.process(image)
                    .addOnSuccessListener { visionText ->
                        val ocrText = visionText.text.replace("\\s+".toRegex(), "")
                        if (ocrText.isNotBlank()) {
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

//        val params = LinearLayout.LayoutParams(
//            LinearLayout.LayoutParams.WRAP_CONTENT,
//            LinearLayout.LayoutParams.WRAP_CONTENT
//        ).apply {
//            setMargins(10, 0, 10, 0)
//        }

        buttonBar.addView(searchButton, params)
        buttonBar.addView(toggleButton, params)
        buttonBar.addView(closeButton, params)

        mainContainer.addView(buttonBar)
        floatingView = mainContainer

        // 🌟【核心修复：智能多目标绑定】
        // 彻底解决由于子View拦截导致的无法拖动，确保点哪都能拖动，且不影响按钮正常点击
        applySmartDragListener(mainContainer)
        applySmartDragListener(resultTextView!!)
        applySmartDragListener(searchButton)
        applySmartDragListener(toggleButton)
        applySmartDragListener(closeButton)

        windowManager.addView(floatingView, layoutParams)
        applyCustomColors()
        warmUpOcrEngine()
    }

    // ✨ 智能高级手势拖拽适配器
    private fun applySmartDragListener(view: View) {
        view.setOnTouchListener(object : View.OnTouchListener {
            private var initialX: Int = 0
            private var initialY: Int = 0
            private var initialTouchX: Float = 0f
            private var initialTouchY: Float = 0f
            private var isClickEvent = true

            override fun onTouch(v: View, event: MotionEvent): Boolean {
                if (floatingView == null) return false

                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        initialX = layoutParams.x
                        initialY = layoutParams.y
                        initialTouchX = event.rawX
                        initialTouchY = event.rawY
                        isClickEvent = true
                        // Button 必须返回 true 拦截按下状态，否则收不到随后的 MOVE 与 UP 事件
                        return v is Button
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val deltaX = (event.rawX - initialTouchX).toInt()
                        val deltaY = (event.rawY - initialTouchY).toInt()

                        // 设定 10 像素抖动过滤阈值，超过 10 像素则严格转为拖动，取消点击状态
                        if (abs(deltaX) > 10 || abs(deltaY) > 10) {
                            isClickEvent = false
                        }

                        if (!isClickEvent) {
                            layoutParams.x = initialX + deltaX
                            layoutParams.y = initialY + deltaY

                            layoutParams.width = WindowManager.LayoutParams.WRAP_CONTENT
                            layoutParams.height = WindowManager.LayoutParams.WRAP_CONTENT

                            try {
                                windowManager.updateViewLayout(floatingView, layoutParams)
                            } catch (e: Exception) {
                                e.printStackTrace()
                            }
                        }
                        return true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (isClickEvent) {
                            // 若没有滑动，说明用户仅仅是想触发常规点击
                            v.performClick()
                        }
                        return true
                    }
                }
                return false
            }
        })
    }

    private fun matchAndShowAnswer(ocrText: String) {
        if (questionBank.isEmpty()) return

        var bestMatchQuestion: Question? = null
        var maxLcsLength = 0
        var bestMatchRatio = 0.0

        val cleanOcr = ocrText.replace("[\\s\\p{Punct}\\p{IsPunctuation}]".toRegex(), "")

        for (item in questionBank) {
            val cleanQ = item.q.replace("[\\s\\p{Punct}\\p{IsPunctuation}]".toRegex(), "")
            val lcsLength = computeLCS(cleanOcr, cleanQ)
            val ratio = lcsLength.toDouble() / cleanQ.length

            if (lcsLength > maxLcsLength || (lcsLength == maxLcsLength && ratio > bestMatchRatio)) {
                maxLcsLength = lcsLength
                bestMatchRatio = ratio
                bestMatchQuestion = item
            }
        }

        if (bestMatchQuestion != null && maxLcsLength >= 6 && bestMatchRatio >= 0.4) {
            val ans = bestMatchQuestion.ans.uppercase().trim()
            val options = bestMatchQuestion.a
            val similarityText = "  (相似度: ${(bestMatchRatio * 100).toInt()}%)"

            // 🌟 使用 SpannableStringBuilder 构建富文本
            val ssb = SpannableStringBuilder()

            // 1️⃣ 第一步：拼接核心大字号答案
            val answerLine = ans
            ssb.append(answerLine)

            // 给【🔥 答案: X】加粗、放大（这里设为 24sp，你可以根据实际视觉效果调整）
            ssb.setSpan(
                AbsoluteSizeSpan(24, true), // true 表示单位是 sp
                0,
                answerLine.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            ssb.setSpan(
                StyleSpan(Typeface.BOLD),
                0,
                answerLine.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )

            // 2️⃣ 第二步：在答案右边紧接着拼接正常字号的相似度
            val similarityStart = ssb.length
            ssb.append(similarityText).append("\n")

            // 强制指定相似度为正常字号（14sp）和普通粗细、灰色
            ssb.setSpan(
                AbsoluteSizeSpan(14, true),
                similarityStart,
                ssb.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            ssb.setSpan(
                StyleSpan(Typeface.NORMAL),
                similarityStart,
                ssb.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )

            // 分割线
            ssb.append("------------------------\n")

            // 3️⃣ 第三步：拼接原题干与选项（均为正常字号 14sp）
            val infoStart = ssb.length

            ssb.append(bestMatchQuestion.q).append("\n\n")

            for (i in options.indices) {
                val optionLetter = ('A' + i).toString()
                if (ans.contains(optionLetter)) {
                    ssb.append(" [").append(optionLetter).append("] ").append(options[i]).append(" ⭐\n")
                } else {
                    ssb.append(" [").append(optionLetter).append("] ").append(options[i]).append("\n")
                }
            }

            // 将分割线以下的所有文字统一设为正常 14sp 大小
            ssb.setSpan(
                AbsoluteSizeSpan(14, true),
                infoStart,
                ssb.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )

            // 🌟 最后把富文本直接灌入 TextView
            resultTextView?.text = ssb

        } else {
            // 未找到题目的普通文本保持原样
            resultTextView?.text = "🔍 未能在题库中找到高度相似的题目\n\n" +
                    "💡 请确保悬浮窗未遮挡完整题干。\n" +
                    "(📸 识别到: ${if(ocrText.length > 20) ocrText.take(20)+"..." else ocrText})"
        }
    }

    private fun computeLCS(str1: String, str2: String): Int {
        val n = str1.length
        val m = str2.length
        if (n == 0 || m == 0) return 0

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

    private fun applyCustomColors() {
        // 🌟 核心防线 4：安全隔离防御
        // 如果用户在没有创建过悬浮窗（比如刚装 App 还没点开启）的时候跑来读颜色
        // 或者 View 还没被 showFloatingWindow 生产出来，直接拦截返回，防止 lateinit 爆红
        if (!::searchButton.isInitialized || !::toggleButton.isInitialized || !::closeButton.isInitialized) {
            return
        }

        try {
            val prefs = getSharedPreferences("TikuPrefs", android.content.Context.MODE_PRIVATE)
            val bgHex = prefs.getString("FLOAT_BG_COLOR", "#CC000000") ?: "#CC000000"
            val textHex = prefs.getString("FLOAT_TEXT_COLOR", "#FFFFFF") ?: "#FFFFFF"

            val bgColor = bgHex.toColorInt()
            val textColor = textHex.toColorInt()

            if (!isMinimized) {
                floatingView?.setBackgroundColor(bgColor)
            }
            resultTextView?.setTextColor(textColor)

            val tintList = android.content.res.ColorStateList.valueOf(textColor)
            searchButton.compoundDrawableTintList = tintList
            closeButton.compoundDrawableTintList = tintList
            if (!isMinimized) {
                toggleButton.compoundDrawableTintList = tintList
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun startInitialForegroundService() {
        val channelId = "float_search_channel"
        val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(channelId, "搜题服务后台运行", NotificationManager.IMPORTANCE_LOW)
        notificationManager.createNotificationChannel(channel)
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

    private fun warmUpOcrEngine() {
        // 1. 在后台偷偷创建一张 1x1 像素的极小空白图片
        val dummyBitmap = createBitmap(1, 1)
        val dummyImage = InputImage.fromBitmap(dummyBitmap, 0)

        // 2. 强行让 OCR 引擎跑一次识别
        recognizer.process(dummyImage)
            .addOnSuccessListener {
                // 预热成功！此时模型已经被硬生生加载到内存里了
                dummyBitmap.recycle() // 释放内存
            }
            .addOnFailureListener {
                dummyBitmap.recycle()
            }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (floatingView != null) windowManager.removeView(floatingView)
        virtualDisplay?.release()
        mediaProjection?.stop()
        recognizer.close()
        isWindowLayerCreated = false
    }
}