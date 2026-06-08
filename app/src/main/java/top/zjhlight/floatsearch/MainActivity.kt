package top.zjhlight.floatsearch

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.net.toUri
import androidx.core.content.edit
import androidx.core.content.IntentCompat

@Composable
fun MainScreen(
    tikuFileName: String, // 动态显示选择的文件名
    onPickTikuFile: () -> Unit,
    onCheckOverlayPermission: () -> Unit,
    onStartService: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = "欢迎使用轻浮搜题",
            fontSize = 20.sp,
            modifier = Modifier.padding(bottom = 32.dp)
        )

        // 按钮 1：悬浮窗权限
        Button(
            onClick = { onCheckOverlayPermission() },
            modifier = Modifier.fillMaxWidth().height(50.dp)
        ) {
            Text(text = "第一步：开启悬浮窗权限", fontSize = 15.sp)
        }

        Spacer(modifier = Modifier.height(16.dp))

        // ✨ 新增按钮 2：选择题库文件（保持完美的 Material 3 统一圆角和水波纹）
        Button(
            onClick = { onPickTikuFile() },
            modifier = Modifier.fillMaxWidth().height(50.dp)
        ) {
            Text(text = "第二步：📂 导入本地题库文件", fontSize = 15.sp)
        }

        // 实时提示题库导入状态
        Text(
            text = tikuFileName,
            color = if (tikuFileName.contains("未导入")) Color.Red else Color(0xFF007D2C),
            fontSize = 13.sp,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 8.dp, bottom = 24.dp)
        )

        // 按钮 3：启动截屏服务
        Button(
            onClick = { onStartService() },
            modifier = Modifier.fillMaxWidth().height(50.dp)
        ) {
            Text(text = "第三步：🚀 开启悬浮窗搜题服务", fontSize = 15.sp)
        }
    }
}

class MainActivity : ComponentActivity() {

    private lateinit var mediaProjectionManager: MediaProjectionManager
    private var selectedTikuUri: Uri? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        mediaProjectionManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        // 🌟 核心拦截：检查是不是由“分享”或“其他应用打开”唤醒的
        handleIncomingIntent(intent)
        setContent {
            // 用 Compose 内部的状态管理来驱动界面的文本刷新
            var tikuStatusText by remember { mutableStateOf("⚠️ 当前未导入题库，请先选择题库文件") }

// 🌟 新增：在刚打开主界面时，自动去冷存储里检查有没有历史导入记录
            LaunchedEffect(Unit) {
                val prefs = getSharedPreferences("TikuPrefs", Context.MODE_PRIVATE)
                val savedUriStr = prefs.getString("LAST_TIKU_URI", null)
                if (savedUriStr != null) {
                    val uri = savedUriStr.toUri()
                    val fileName = uri.lastPathSegment?.substringAfterLast("/") ?: "历史题库.txt"
                    tikuStatusText = "✅ 已自动加载历史题库：$fileName"
                    // 更新 Activity 内部的变量，确保不点击按钮直接启动时也能带过去
                    selectedTikuUri = uri
                }
            }

// ✨ 修改文件选择器回调
            val filePickerLauncher = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.OpenDocument()
            ) { uri: Uri? ->
                if (uri != null) {
                    // 🌟 1. 先进行严苛的格式审查，不盲目保存
                    val isLegit = checkTikuCountAndToast(uri)

                    if (isLegit) {
                        // 🌟 2. 只有审查通过了，才允许执行锁定权限和写入冷存储
                        try {
                            val takeFlags: Int = Intent.FLAG_GRANT_READ_URI_PERMISSION
                            contentResolver.takePersistableUriPermission(uri, takeFlags)

                            selectedTikuUri = uri
                            val fileName = uri.lastPathSegment?.substringAfterLast("/") ?: "tiku.txt"
                            tikuStatusText = "✅ 已加载题库：$fileName"

                            // 记录到冷存储
                            val prefs = getSharedPreferences("TikuPrefs", Context.MODE_PRIVATE)
                            prefs.edit().putString("LAST_TIKU_URI", uri.toString()).apply()
                        } catch (e: Exception) {
                            e.printStackTrace()
                        }
                    } else {
                        // 🌟 3. 审查失败，这里绝不执行任何 prefs.edit() 操作，原本好端端的历史题库路径被完好保留！
                    }
                }
            }

            // 在 Compose 内部注册录屏权限授权回调
            val recordScreenLauncher = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.StartActivityForResult()
            ) { result ->
                if (result.resultCode == Activity.RESULT_OK && result.data != null) {
                    // 带着录屏令牌和题库路径，轰轰烈烈启动 Service
                    val serviceIntent = Intent(this, FloatingService::class.java).apply {
                        putExtra("SCREEN_CAPTURE_INTENT", result.data)
                        selectedTikuUri?.let {
                            putExtra("TIKU_URI", it.toString())
                        }
                    }
                    startForegroundService(serviceIntent)
                    finish() // 功成身退，关闭主界面
                } else {
                    Toast.makeText(this, "拒绝截屏权限将无法搜题", Toast.LENGTH_SHORT).show()
                }
            }

            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    MainScreen(
                        tikuFileName = tikuStatusText,
                        // 找到原本的 onPickTikuFile 触发地方，改成传入常见的文本/任意类型数组
                        onPickTikuFile = {
                            // 唤起现代文档选择器，过滤选择任意类型的文件
                            filePickerLauncher.launch(arrayOf("*/*"))
                        },
                        onCheckOverlayPermission = {
                            if (!Settings.canDrawOverlays(this@MainActivity)) {
                                val intent = Intent(
                                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                    "package:$packageName".toUri()
                                )
                                startActivity(intent)
                            } else {
                                Toast.makeText(this@MainActivity, "悬浮窗权限已开启", Toast.LENGTH_SHORT).show()
                            }
                        },
                        onStartService = {
                            if (!Settings.canDrawOverlays(this@MainActivity)) {
                                Toast.makeText(this@MainActivity, "请先开启第一步的悬浮窗权限", Toast.LENGTH_SHORT).show()
                                return@MainScreen
                            }
                            if (selectedTikuUri == null) {
                                Toast.makeText(this@MainActivity, "❌ 请先执行第二步导入题库文件！", Toast.LENGTH_SHORT).show()
                                return@MainScreen
                            }
                            // 触发系统录屏授权弹窗
                            val captureIntent = mediaProjectionManager.createScreenCaptureIntent()
                            recordScreenLauncher.launch(captureIntent)
                        }
                    )
                }
            }
        }
    }
    // 🌟 每次打开或者有新 Intent 传进来时都会触发（防止 App 在后台时拦截失效）
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    // ✨ 核心天降文件处理器
    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) return
        val action = intent.action
        val type = intent.type

        var fileUri: Uri? = null

        // 1. 判断是“分享”过来的文件还是“用其他应用打开”的文件
        if (Intent.ACTION_SEND == action && type != null) {
            // 🌟 完美修复：使用 IntentCompat 自动做版本判断与安全强转，支持所有 Android 版本
            fileUri = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)

        } else if (Intent.ACTION_VIEW == action) {
            // 使用其他应用打开的情况下，Uri 就是 intent.data 本身
            fileUri = intent.data
        }

        // 2. 如果成功抓到了外界传过来的题库 Uri
        if (fileUri != null) {
            // 🌟 1. 先验货
            val isLegit = checkTikuCountAndToast(fileUri)

            if (isLegit) {
                // 🌟 2. 验货通过，执行持久化封签
                try {
                    val takeFlags: Int = intent.flags and (Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    if (takeFlags != 0) {
                        try { contentResolver.takePersistableUriPermission(fileUri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (e: Exception) {}
                    }

                    // 写入持久化冷存储
                    val prefs = getSharedPreferences("TikuPrefs", Context.MODE_PRIVATE)
                    prefs.edit().putString("LAST_TIKU_URI", fileUri.toString()).apply()

                    // 如果有界面变量，也可以在这里更新
                    // selectedTikuUri = fileUri

                } catch (e: Exception) {
                    e.printStackTrace()
                }
            } else {
                // 🌟 3. 验货失败，直接拒绝。本地冷存储里依然保留着上一次那个健康的旧题库路径
            }
        }
    }
    // 🌟 新增：专门在主界面即时清点文本题库数量的侦察兵方法
    private fun checkTikuCountAndToast(uri: Uri): Boolean {
        try {
            var successCount = 0
            var currentQ = ""
            var currentType = ""

            contentResolver.openInputStream(uri)?.use { inputStream ->
                java.io.BufferedReader(java.io.InputStreamReader(inputStream)).use { reader ->
                    reader.forEachLine { originalLine ->
                        val line = originalLine.trim()
                        if (line.isEmpty()) return@forEachLine

                        // 智能拦截 JSONL
                        if (line.startsWith("{") && line.endsWith("}")) {
                            try {
                                val json = org.json.JSONObject(line)
                                if (json.has("q") && json.has("ans")) successCount++
                            } catch (e: Exception) {}
                            return@forEachLine
                        }

                        // 纯文本状态机
                        if (line.startsWith("[") && line.endsWith("]")) {
                            currentType = line.substring(1, line.length - 1)
                            return@forEachLine
                        }
                        if (line.startsWith("答案：") || line.startsWith("答案:")) {
                            if (currentQ.isNotBlank()) successCount++
                            currentQ = ""
                            return@forEachLine
                        }
                        if (line.matches(Regex("^[A-F][\\.、：:].*"))) return@forEachLine

                        currentQ = if (currentQ.isEmpty()) line else "$currentQ\n$line"
                    }
                }
            }

            return if (successCount > 0) {
                Toast.makeText(this, "🎉 题库格式正确！成功导入 $successCount 道题", Toast.LENGTH_LONG).show()
                true // 🌟 验票通过
            } else {
                Toast.makeText(this, "❌ 导入失败：未解析到合法的题目，已拒绝替换历史题库！", Toast.LENGTH_LONG).show()
                false // 🌟 严厉拒绝
            }
        } catch (e: Exception) {
            e.printStackTrace()
            Toast.makeText(this, "⚠️ 读取崩溃: ${e.localizedMessage}，拒绝导入！", Toast.LENGTH_LONG).show()
            return false
        }
    }
}