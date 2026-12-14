package top.msfxp.yisuan

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import rikka.shizuku.Shizuku

/** 主界面：权限管理（Stellar / 无障碍二选一共存）、引擎参数与日志查看。 */
class MainActivity : AppCompatActivity() {

    private lateinit var btnPermOverlay: Button
    private lateinit var btnPermShizuku: Button
    private lateinit var btnPermAccessibility: Button
    private lateinit var rgControlMode: RadioGroup
    private lateinit var rbShizuku: RadioButton
    private lateinit var rbAccessibility: RadioButton
    private lateinit var btnLaunchOverlay: Button
    private lateinit var swStartMyTurn: Switch
    private lateinit var tvMoveTime: TextView
    private lateinit var seekMoveTime: SeekBar
    private lateinit var tvThreads: TextView
    private lateinit var seekThreads: SeekBar
    private lateinit var tvHash: TextView
    private lateinit var seekHash: SeekBar
    private lateinit var tvMainLog: TextView
    private lateinit var logScroll: ScrollView

    private val hashOptions = intArrayOf(64, 128, 256, 512)

    private val shizukuPermListener = Shizuku.OnRequestPermissionResultListener { code, _ ->
        if (code == ShizukuBridge.REQ_CODE) {
            runOnUiThread { refreshPermissions() }
        }
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        runOnUiThread { refreshPermissions() }
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        runOnUiThread { refreshPermissions() }
    }

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        val rootView = findViewById<android.view.View>(R.id.mainRoot)
        val basePad = (16 * resources.displayMetrics.density).toInt()
        ViewCompat.setOnApplyWindowInsetsListener(rootView) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(basePad + bars.left, basePad + bars.top, basePad + bars.right, basePad + bars.bottom)
            insets
        }

        btnPermOverlay = findViewById(R.id.btnPermOverlay)
        btnPermShizuku = findViewById(R.id.btnPermShizuku)
        btnPermAccessibility = findViewById(R.id.btnPermAccessibility)
        rgControlMode = findViewById(R.id.rgControlMode)
        rbShizuku = findViewById(R.id.rbShizuku)
        rbAccessibility = findViewById(R.id.rbAccessibility)
        btnLaunchOverlay = findViewById(R.id.btnLaunchOverlay)
        swStartMyTurn = findViewById(R.id.swStartMyTurn)
        tvMoveTime = findViewById(R.id.tvMoveTime)
        seekMoveTime = findViewById(R.id.seekMoveTime)
        tvThreads = findViewById(R.id.tvThreads)
        seekThreads = findViewById(R.id.seekThreads)
        tvHash = findViewById(R.id.tvHash)
        seekHash = findViewById(R.id.seekHash)
        tvMainLog = findViewById(R.id.tvMainLog)
        logScroll = findViewById(R.id.logScroll)

        findViewById<TextView>(R.id.btnCopyLog).setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("XiangqiLog", AppLog.dump()))
            Toast.makeText(this, "日志已复制", Toast.LENGTH_SHORT).show()
        }

        val prefs = getSharedPreferences("xiangqi_prefs", Context.MODE_PRIVATE)
        val maxThreads = Runtime.getRuntime().availableProcessors().coerceIn(2, 8)
        seekThreads.max = maxThreads - 1
        seekThreads.progress = (prefs.getInt("threads", 4) - 1).coerceIn(0, seekThreads.max)
        seekMoveTime.progress = prefs.getInt("move_time_prog", 10).coerceIn(0, seekMoveTime.max)
        seekHash.progress = prefs.getInt("hash_idx", 2).coerceIn(0, hashOptions.lastIndex)
        swStartMyTurn.isChecked = prefs.getBoolean("start_my_turn", true)
        if (prefs.getBoolean("use_shizuku", true)) rbShizuku.isChecked = true else rbAccessibility.isChecked = true
        updateLabels()

        fun savePrefs() {
            prefs.edit()
                .putInt("threads", currentThreads())
                .putInt("move_time_prog", seekMoveTime.progress)
                .putInt("hash_idx", seekHash.progress)
                .putBoolean("start_my_turn", swStartMyTurn.isChecked)
                .putBoolean("use_shizuku", isShizukuSelected())
                .apply()
        }

        seekMoveTime.setOnSeekBarChangeListener(simpleSeekListener { updateLabels(); savePrefs() })
        seekThreads.setOnSeekBarChangeListener(simpleSeekListener { updateLabels(); savePrefs() })
        seekHash.setOnSeekBarChangeListener(simpleSeekListener { updateLabels(); savePrefs() })
        swStartMyTurn.setOnCheckedChangeListener { _, _ -> savePrefs() }
        rgControlMode.setOnCheckedChangeListener { _, _ -> savePrefs() }

        btnPermOverlay.setOnClickListener {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        }

        btnPermShizuku.setOnClickListener {
            if (!ShizukuBridge.isServiceAlive()) {
                Toast.makeText(this, "未检测到运行中的 Stellar / Shizuku", Toast.LENGTH_SHORT).show()
            } else if (!ShizukuBridge.isGranted()) {
                ShizukuBridge.requestPermission()
            } else {
                Toast.makeText(this, "Stellar / Shizuku 已授权", Toast.LENGTH_SHORT).show()
            }
        }

        btnPermAccessibility.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        btnLaunchOverlay.setOnClickListener {
            if (!Settings.canDrawOverlays(this)) {
                Toast.makeText(this, "请先授权悬浮窗权限", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val useShizuku = isShizukuSelected()
            if (useShizuku && !ShizukuBridge.isGranted()) {
                Toast.makeText(this, "当前选择了 Stellar 模式，请先点击【Stellar 授权】", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (!useShizuku && !AutoClickService.isAvailable()) {
                Toast.makeText(this, "当前选择了无障碍模式，请先开启无障碍服务", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }

            val serviceIntent = Intent(this, XiangqiOverlayService::class.java).apply {
                if (XiangqiOverlayService.isServiceRunning) {
                    action = XiangqiOverlayService.ACTION_UPDATE_CONFIG
                }
                putExtra(XiangqiOverlayService.EXTRA_MOVE_TIME_MS, currentMoveTimeMs())
                putExtra(XiangqiOverlayService.EXTRA_THREADS, currentThreads())
                putExtra(XiangqiOverlayService.EXTRA_HASH_MB, currentHashMb())
                putExtra(XiangqiOverlayService.EXTRA_START_MY_TURN, swStartMyTurn.isChecked)
                putExtra(XiangqiOverlayService.EXTRA_USE_SHIZUKU, useShizuku)
            }
            if (!XiangqiOverlayService.isServiceRunning) {
                startForegroundService(serviceIntent)
            } else {
                startService(serviceIntent)
            }
            Toast.makeText(
                this,
                if (XiangqiOverlayService.isServiceRunning) "参数已更新" else "悬浮窗已启动，请切到象棋对局",
                Toast.LENGTH_SHORT,
            ).show()
            moveTaskToBack(true)
        }

        Shizuku.addRequestPermissionResultListener(shizukuPermListener)
        Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
        Shizuku.addBinderDeadListener(binderDeadListener)
    }

    override fun onResume() {
        super.onResume()
        refreshPermissions()
        btnLaunchOverlay.text = if (XiangqiOverlayService.isServiceRunning) "更新参数并返回" else "启动悬浮窗"
        refreshLogView()
        AppLog.onChanged = { runOnUiThread { refreshLogView() } }
    }

    override fun onDestroy() {
        Shizuku.removeRequestPermissionResultListener(shizukuPermListener)
        Shizuku.removeBinderReceivedListener(binderReceivedListener)
        Shizuku.removeBinderDeadListener(binderDeadListener)
        super.onDestroy()
    }

    private fun refreshPermissions() {
        val hasOverlay = Settings.canDrawOverlays(this)
        btnPermOverlay.text = if (hasOverlay) "✓ 悬浮窗权限已开启" else "授权悬浮窗权限"
        btnPermOverlay.backgroundTintList = ColorStateList.valueOf(
            Color.parseColor(if (hasOverlay) "#2E7D32" else "#1E6BD6"),
        )

        val hasShizuku = ShizukuBridge.isGranted()
        val shizukuAlive = ShizukuBridge.isServiceAlive()
        btnPermShizuku.text = when {
            hasShizuku -> "✓ Stellar 已授权"
            shizukuAlive -> "Stellar 授权"
            else -> "Stellar 未运行"
        }
        btnPermShizuku.backgroundTintList = ColorStateList.valueOf(
            Color.parseColor(if (hasShizuku) "#2E7D32" else if (shizukuAlive) "#1E6BD6" else "#6C757D"),
        )

        val hasAcc = AutoClickService.isAvailable()
        btnPermAccessibility.text = if (hasAcc) "✓ 无障碍已开启" else "无障碍设置"
        btnPermAccessibility.backgroundTintList = ColorStateList.valueOf(
            Color.parseColor(if (hasAcc) "#2E7D32" else "#1E6BD6"),
        )
    }

    override fun onPause() {
        super.onPause()
        AppLog.onChanged = null
    }

    private fun refreshLogView() {
        tvMainLog.text = AppLog.dump()
        logScroll.post { logScroll.fullScroll(ScrollView.FOCUS_DOWN) }
    }

    private fun isShizukuSelected(): Boolean = rbShizuku.isChecked

    private fun currentMoveTimeMs(): Int = (5 + seekMoveTime.progress) * 100

    private fun currentThreads(): Int = 1 + seekThreads.progress

    private fun currentHashMb(): Int = hashOptions[seekHash.progress.coerceIn(0, hashOptions.lastIndex)]

    private fun updateLabels() {
        tvMoveTime.text = String.format("思考时间：%.1f 秒", currentMoveTimeMs() / 1000f)
        tvThreads.text = "引擎线程：${currentThreads()} 线程"
        tvHash.text = "Hash 置换表：${currentHashMb()} MB"
    }

    private fun simpleSeekListener(onChanged: () -> Unit) = object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) = onChanged()
        override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
        override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
    }
}
