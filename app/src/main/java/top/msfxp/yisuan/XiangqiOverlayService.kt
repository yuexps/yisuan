package top.msfxp.yisuan

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Bundle
import android.os.IBinder
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import top.msfxp.yisuan.core.EngineInfo
import top.msfxp.yisuan.core.GameConfig
import top.msfxp.yisuan.core.GameController
import top.msfxp.yisuan.core.GameUiCallback
import top.msfxp.yisuan.core.PikafishEngine
import top.msfxp.yisuan.core.ScreenDriver
import top.msfxp.yisuan.device.AccessibilityScreenDriver
import top.msfxp.yisuan.device.ShizukuScreenDriver
import top.msfxp.yisuan.ui.OverlayController
import java.io.File

/** 前台悬浮服务：极薄装配壳，核心引擎与状态机全部复用 :core 模块。 */
class XiangqiOverlayService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private lateinit var vision: BoardVision
    private lateinit var engine: PikafishEngine
    private lateinit var overlay: OverlayController
    private lateinit var controller: GameController

    private val shizukuDriver = ShizukuScreenDriver()
    private val accessibilityDriver = AccessibilityScreenDriver()

    private var gameJob: Job? = null
    private var cpuJob: Job? = null

    @Volatile
    private var config = GameConfig()

    @Volatile
    private var useShizukuMode = true

    @Volatile
    private var threads = 4

    @Volatile
    private var hashMb = 256

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        vision = BoardVision(this)
        engine = PikafishEngine(
            exeProvider = { File(applicationInfo.nativeLibraryDir, "libpikafish.so") },
            nnueProvider = { ensureNnueExtracted() },
            logger = { AppLog.add(it) },
        )
        overlay = OverlayController(
            context = this,
            onToggleRun = { toggleGameLoop() },
            onClose = { stopSelf() },
        )
        controller = GameController(
            recognizer = vision,
            engine = engine,
            driverProvider = { currentDriver() },
            configProvider = { config },
            ui = object : GameUiCallback {
                override fun onStatusChanged(text: String) = overlay.setHeader(text)
                override fun onEvalUpdated(info: EngineInfo) = overlay.updateEval(info)
                override fun onMoveExecuted(moveCn: String, winRatePercent: Float) {
                    updateLiveNotification(moveCn, "胜率 ${winRatePercent}%", winRatePercent.toInt().coerceIn(0, 100))
                }
                override fun onShowArrow(x1: Float, y1: Float, x2: Float, y2: Float, cellSize: Float) {
                    overlay.showArrow(x1, y1, x2, y2, cellSize)
                }
                override fun onClearArrow(fadeOut: Boolean) = overlay.clearArrow(fadeOut)
                override fun onLog(message: String) = AppLog.add(message)
            },
        )
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) return START_NOT_STICKY

        val moveTimeMs = intent.getIntExtra(EXTRA_MOVE_TIME_MS, 1500)
        val autoPlay = intent.getBooleanExtra(EXTRA_AUTO_PLAY, true)
        val startMyTurn = intent.getBooleanExtra(EXTRA_START_MY_TURN, true)
        threads = intent.getIntExtra(EXTRA_THREADS, 4)
        hashMb = intent.getIntExtra(EXTRA_HASH_MB, 256)
        useShizukuMode = intent.getBooleanExtra(EXTRA_USE_SHIZUKU, true)
        config = GameConfig(startMyTurn = startMyTurn, moveTimeMs = moveTimeMs, autoPlay = autoPlay)

        if (intent.action == ACTION_UPDATE_CONFIG && overlay.isAttached) {
            serviceScope.launch {
                engine.configure(threads = threads, hashMb = hashMb)
                AppLog.add("参数更新: ${currentDriver().displayName} ${threads}核/${hashMb}M ${moveTimeMs / 1000f}s")
            }
            return START_NOT_STICKY
        }

        startForeground(NOTIF_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        overlay.attach()
        isServiceRunning = true
        startCpuMonitor()

        serviceScope.launch {
            overlay.setHeader("加载中...")
            try {
                engine.start(threads = threads, hashMb = hashMb)
                overlay.setHeader("就绪")
                AppLog.add("引擎就绪 (${threads}核/${hashMb}M)")
            } catch (e: Exception) {
                overlay.setHeader("引擎异常")
                AppLog.add("启动失败: ${e.message}")
            }
        }

        return START_NOT_STICKY
    }

    override fun onDestroy() {
        isServiceRunning = false
        cpuJob?.cancel()
        stopGameLoop(silent = true)
        serviceScope.cancel()
        engine.close()
        vision.close()
        overlay.detach()
        super.onDestroy()
    }

    private fun ensureNnueExtracted(): File {
        val outFile = File(filesDir, "pikafish.nnue")
        if (outFile.exists() && outFile.length() > 10_000_000L) return outFile
        assets.open("pikafish.nnue").use { input ->
            outFile.outputStream().use { output ->
                input.copyTo(output, bufferSize = 256 * 1024)
            }
        }
        return outFile
    }

    private fun currentDriver(): ScreenDriver =
        if (useShizukuMode) shizukuDriver else accessibilityDriver

    private fun toggleGameLoop() {
        if (gameJob?.isActive == true) stopGameLoop(silent = false) else startGameLoop()
    }

    private fun startGameLoop() {
        val driver = currentDriver()
        if (!driver.isReady()) {
            overlay.setHeader(driver.notReadyTitle())
            AppLog.add(driver.notReadyLog())
            return
        }
        overlay.setRunning(true)
        gameJob = serviceScope.launch {
            try {
                controller.run()
            } catch (_: CancellationException) {
            } finally {
                overlay.setRunning(false)
            }
        }
    }

    private fun stopGameLoop(silent: Boolean) {
        gameJob?.cancel()
        gameJob = null
        engine.stopSearch()
        overlay.clearArrow(false)
        overlay.setRunning(false)
        if (!silent) {
            overlay.setHeader("已暂停")
            AppLog.add("已手动暂停")
        }
    }

    /** 每秒采样本进程与 Pikafish 子进程合计 CPU 占比。 */
    private fun startCpuMonitor() {
        if (cpuJob?.isActive == true) return
        val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
        val clkTck = runCatching { Os.sysconf(OsConstants._SC_CLK_TCK) }.getOrDefault(100L).coerceAtLeast(1L)
        cpuJob = serviceScope.launch(Dispatchers.IO) {
            var lastSelfTicks = readProcTicks("/proc/self/stat")
            var lastEnginePid = -1
            var lastEngineTicks = 0L
            var lastWallMs = SystemClock.elapsedRealtime()
            while (isActive) {
                delay(1000L)
                val nowWallMs = SystemClock.elapsedRealtime()
                val wallDelta = (nowWallMs - lastWallMs).coerceAtLeast(1L)
                val curSelfTicks = readProcTicks("/proc/self/stat")
                val selfDelta = (curSelfTicks - lastSelfTicks).coerceAtLeast(0L)

                val engPid = extractProcessPid(engine.currentProcess())
                val engDelta = if (engPid > 0) {
                    val curEngTicks = readProcTicks("/proc/$engPid/stat")
                    val delta = if (engPid == lastEnginePid) (curEngTicks - lastEngineTicks).coerceAtLeast(0L) else 0L
                    lastEnginePid = engPid
                    lastEngineTicks = curEngTicks
                    delta
                } else {
                    lastEnginePid = -1
                    lastEngineTicks = 0L
                    0L
                }

                lastSelfTicks = curSelfTicks
                lastWallMs = nowWallMs

                val cpuMs = (selfDelta + engDelta) * 1000.0 / clkTck
                val pct = ((cpuMs / (wallDelta * cores)) * 100.0).toInt().coerceIn(0, 100)
                overlay.updateCpu(pct)
            }
        }
    }

    private fun readProcTicks(path: String): Long {
        val text = runCatching { File(path).readText() }.getOrNull() ?: return 0L
        val endIdx = text.lastIndexOf(')')
        if (endIdx < 0 || endIdx + 2 >= text.length) return 0L
        val fields = text.substring(endIdx + 2).trim().split(' ')
        if (fields.size <= 12) return 0L
        val utime = fields[11].toLongOrNull() ?: 0L
        val stime = fields[12].toLongOrNull() ?: 0L
        return utime + stime
    }

    private fun extractProcessPid(proc: Process?): Int {
        if (proc == null || !proc.isAlive) return -1
        return runCatching {
            val f = proc.javaClass.getDeclaredField("pid")
            f.isAccessible = true
            f.getInt(proc)
        }.getOrDefault(-1)
    }

    private fun createNotificationChannel() {
        val ch = NotificationChannel(CHANNEL_ID, "弈算实时对局", NotificationManager.IMPORTANCE_DEFAULT).apply {
            setSound(null, null)
            enableVibration(false)
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
    }

    private fun updateLiveNotification(title: String, detail: String, winRateInt: Int) {
        runCatching {
            getSystemService(NotificationManager::class.java)
                .notify(NOTIF_ID, buildNotification(title, detail, winRateInt))
        }
    }

    private fun buildNotification(
        title: String = "弈算运行中",
        detail: String = "就绪",
        winRateInt: Int = 50,
    ): Notification {
        val extras = Bundle().apply {
            putBoolean("android.requestPromotedOngoing", true)
        }
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(detail)
            .setShortCriticalText("$title ${winRateInt}%".take(12))
            .setProgress(100, winRateInt, false)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setExtras(extras)
            .setSmallIcon(R.drawable.ic_stat_yisuan)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "xiangqi_ai_channel"
        private const val NOTIF_ID = 1001

        @Volatile
        var isServiceRunning = false
            private set

        const val ACTION_UPDATE_CONFIG = "top.msfxp.yisuan.UPDATE_CONFIG"
        const val EXTRA_MOVE_TIME_MS = "move_time_ms"
        const val EXTRA_THREADS = "threads"
        const val EXTRA_HASH_MB = "hash_mb"
        const val EXTRA_AUTO_PLAY = "auto_play"
        const val EXTRA_START_MY_TURN = "start_my_turn"
        const val EXTRA_USE_SHIZUKU = "use_shizuku"
    }
}
