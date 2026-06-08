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
            text = "欢迎使用悬浮窗搜题助手",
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

        setContent {
            // 用 Compose 内部的状态管理来驱动界面的文本刷新
            var tikuStatusText by remember { mutableStateOf("⚠️ 当前未导入题库，请先选择题库文件") }

            // ✨ 在 Compose 内部优雅地注册文件选择器回调
            val filePickerLauncher = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.GetContent()
            ) { uri: Uri? ->
                if (uri != null) {
                    selectedTikuUri = uri
                    // 提取文件名展示到界面上
                    val fileName = uri.lastPathSegment?.substringAfterLast("/") ?: "tiku.txt"
                    tikuStatusText = "✅ 已加载题库：$fileName"
                    Toast.makeText(this, "题库加载成功", Toast.LENGTH_SHORT).show()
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
                        onPickTikuFile = {
                            // 唤起系统文件选择器
                            filePickerLauncher.launch("*/*")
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
}