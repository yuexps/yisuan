package top.msfxp.yisuan.desktop

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import top.msfxp.yisuan.core.BoardState
import top.msfxp.yisuan.core.Cell
import top.msfxp.yisuan.core.EngineInfo
import top.msfxp.yisuan.core.GameConfig
import top.msfxp.yisuan.core.GameController
import top.msfxp.yisuan.core.GameUiCallback
import top.msfxp.yisuan.core.PikafishEngine
import top.msfxp.yisuan.core.Side
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Cursor
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Insets
import java.awt.RenderingHints
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.io.File
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import javax.imageio.ImageIO
import javax.swing.BorderFactory
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JFrame
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JSlider
import javax.swing.JTextArea
import javax.swing.SwingUtilities
import javax.swing.border.EmptyBorder
import javax.swing.plaf.basic.BasicSliderUI

private object LightTheme {
    val BG = Color(0xF5, 0xF5, 0xF7)
    val CARD = Color(0xFF, 0xFF, 0xFF)
    val BORDER = Color(0xE5, 0xE5, 0xEA)
    val CONSOLE = Color(0xF2, 0xF2, 0xF7)
    val TEXT = Color(0x1D, 0x1D, 0x1F)
    val SUBTEXT = Color(0x6E, 0x6E, 0x73)
    val BLUE = Color(0x00, 0x7A, 0xFF)
    val GREEN = Color(0x34, 0xC7, 0x59)
    val RED = Color(0xFF, 0x3B, 0x30)
    val ORANGE = Color(0xFF, 0x95, 0x00)
}

/** 弈算桌面端主窗口。 */
class YisuanDesktopWindow(private val projectRoot: File) : JFrame("弈算") {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val timeFmt = DateTimeFormatter.ofPattern("HH:mm:ss")
    private val hashOptions = intArrayOf(128, 256, 512, 1024, 2048, 4096)
    private val maxThreads = Runtime.getRuntime().availableProcessors().coerceIn(2, 64)
    private val defaultThreads = (maxThreads / 2).coerceIn(4, 16).coerceAtMost(maxThreads)

    private val adbPath = AdbScreenDriver.resolveAdbPath(projectRoot)
    private val driver = AdbScreenDriver(
        adbPath = adbPath,
        scrcpyClient = ScrcpyStreamClient(
            adbPath = adbPath,
            serverJar = ScrcpyStreamClient.resolveServerJar(projectRoot),
            ffmpegPath = ScrcpyStreamClient.resolveFfmpegPath(projectRoot),
            logger = { appendLog(it) },
        ),
    )
    private val vision = DesktopBoardVision(resolveAsset(projectRoot, "assets/xiangqi_yolo.onnx"))
    private val engine = PikafishEngine(
        exeProvider = { resolveAsset(projectRoot, "engine/Pikafish-Windows-x86-64-universal.exe") },
        nnueProvider = { resolveAsset(projectRoot, "engine/pikafish.nnue") },
        logger = { appendLog(it) },
    )

    private val boardPanel = XiangqiBoardPanel()
    private val winRateBar = WinRateBar()
    private val lblDevice = createLabel("设备：检测中...", 12, LightTheme.SUBTEXT)
    private val lblStatus = createLabel("就绪", 16, LightTheme.BLUE, bold = true)
    private val lblSide = createLabel("阵营：待识别", 12, LightTheme.TEXT)
    private val lblCpu = createLabel("CPU --%", 11, LightTheme.SUBTEXT)
    private val lblMove = createLabel("推荐着法：--", 18, LightTheme.TEXT, bold = true)
    private val lblEval = createLabel("深度 -- · 评估 --", 12, LightTheme.SUBTEXT)

    private val lblMoveTime = createLabel("思考时间：1.5 秒", 12, LightTheme.TEXT)
    private val lblThreads = createLabel("引擎线程：$defaultThreads 线程", 12, LightTheme.TEXT)
    private val lblHash = createLabel("Hash 置换表：512 MB", 12, LightTheme.TEXT)
    private val sliderMoveTime = createLightSlider(5, 100, 15)
    private val sliderThreads = createLightSlider(1, maxThreads, defaultThreads)
    private val sliderHash = createLightSlider(0, hashOptions.lastIndex, 2)
    private val swAutoPlay = AppleToggleRow("自动落子（关闭仅显示推荐）", true)
    private val swStartMyTurn = AppleToggleRow("开始时轮到我方走棋", true)
    private val btnToggle = RoundedButton("开始接管", LightTheme.BLUE)
    private val logArea = JTextArea().apply {
        isEditable = false
        background = LightTheme.CONSOLE
        foreground = Color(0x3A, 0x3A, 0x3C)
        font = Font("Microsoft YaHei UI", Font.PLAIN, 12)
        lineWrap = true
        wrapStyleWord = true
        border = EmptyBorder(8, 10, 8, 10)
    }

    private var gameJob: Job? = null
    private lateinit var controller: GameController

    init {
        defaultCloseOperation = DISPOSE_ON_CLOSE
        loadWindowIcon()
        background = LightTheme.BG
        contentPane.background = LightTheme.BG
        layout = BorderLayout(14, 14)
        (contentPane as JPanel).border = EmptyBorder(16, 18, 16, 18)

        controller = GameController(
            recognizer = vision,
            engine = engine,
            driverProvider = { driver },
            configProvider = {
                GameConfig(
                    startMyTurn = swStartMyTurn.isSelected,
                    moveTimeMs = sliderMoveTime.value * 100,
                    autoPlay = swAutoPlay.isSelected,
                )
            },
            ui = object : GameUiCallback {
                override fun onStatusChanged(text: String) {
                    SwingUtilities.invokeLater {
                        lblStatus.text = text
                        lblStatus.foreground = when {
                            text.contains("思考") || text.contains("识别") -> LightTheme.ORANGE
                            text.contains("落子") || text.contains("就绪") || text.contains("绝杀") -> LightTheme.GREEN
                            text.startsWith("等黑") || text.startsWith("等红") || text.startsWith("推荐") -> LightTheme.BLUE
                            text.contains("未连接") || text.contains("异常") || text.contains("失败") || text.contains("断开") -> LightTheme.RED
                            else -> LightTheme.SUBTEXT
                        }
                    }
                }

                override fun onEvalUpdated(info: EngineInfo) {
                    val wr = info.winRatePercent()
                    SwingUtilities.invokeLater {
                        lblEval.text = "深度 D${info.depth} · ${info.scoreText()} · ${(info.nps / 1000)}k nps"
                        winRateBar.setWinRate(wr)
                    }
                }

                override fun onMoveExecuted(moveCn: String, winRatePercent: Float) {
                    SwingUtilities.invokeLater {
                        lblMove.text = "推荐着法：$moveCn"
                        winRateBar.setWinRate(winRatePercent)
                    }
                }

                override fun onBoardUpdated(
                    board: BoardState,
                    mySide: Side,
                    bestMoveCells: Pair<Cell, Cell>?,
                    lastOppMoveCells: Pair<Cell, Cell>?,
                    lastMyMoveCells: Pair<Cell, Cell>?,
                    isPreview: Boolean,
                ) {
                    SwingUtilities.invokeLater {
                        lblSide.text = "我方阵营：${mySide.cnName}方 (${board.pieceCount()}子)"
                        boardPanel.updateState(board, bestMoveCells, lastOppMoveCells, lastMyMoveCells, isPreview)
                    }
                }

                override fun onLog(message: String) = appendLog(message)
            },
        )

        buildLayout()
        bindActions()
        pack()
        minimumSize = size
        isResizable = true
        setLocationRelativeTo(null)
        startCpuMonitor()
        startStartupInit()
    }

    private fun buildLayout() {
        val upper = JPanel(BorderLayout(16, 0)).apply { isOpaque = false }

        val boardCard = createCardPanel().apply {
            layout = BorderLayout()
            border = EmptyBorder(10, 10, 10, 10)
            add(boardPanel, BorderLayout.CENTER)
        }
        upper.add(boardCard, BorderLayout.WEST)

        val right = JPanel(BorderLayout(0, 14)).apply {
            isOpaque = false
            preferredSize = Dimension(350, boardCard.preferredSize.height)
        }

        val statCard = createCardPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            border = EmptyBorder(16, 16, 16, 16)
            add(lblDevice)
            add(Box.createVerticalStrut(8))
            add(lblStatus)
            add(Box.createVerticalStrut(4))
            val sideRow = JPanel(BorderLayout()).apply {
                isOpaque = false
                alignmentX = Component.LEFT_ALIGNMENT
                maximumSize = Dimension(Int.MAX_VALUE, 20)
                add(lblSide, BorderLayout.WEST)
                add(lblCpu, BorderLayout.EAST)
            }
            add(sideRow)
            add(Box.createVerticalStrut(10))
            add(lblMove)
            add(Box.createVerticalStrut(4))
            add(lblEval)
            add(Box.createVerticalStrut(12))
            add(winRateBar)
        }
        right.add(statCard, BorderLayout.NORTH)

        val ctrlCard = createCardPanel().apply {
            layout = GridBagLayout()
            border = EmptyBorder(16, 16, 16, 16)
            val gbc = GridBagConstraints().apply {
                gridx = 0
                fill = GridBagConstraints.HORIZONTAL
                weightx = 1.0
                insets = Insets(4, 0, 4, 0)
            }
            gbc.gridy = 0; add(swAutoPlay, gbc)
            gbc.gridy = 1; add(swStartMyTurn, gbc)
            gbc.gridy = 2; gbc.insets = Insets(10, 0, 2, 0); add(lblMoveTime, gbc)
            gbc.gridy = 3; gbc.insets = Insets(0, 0, 6, 0); add(sliderMoveTime, gbc)
            gbc.gridy = 4; gbc.insets = Insets(4, 0, 2, 0); add(lblThreads, gbc)
            gbc.gridy = 5; gbc.insets = Insets(0, 0, 6, 0); add(sliderThreads, gbc)
            gbc.gridy = 6; gbc.insets = Insets(4, 0, 2, 0); add(lblHash, gbc)
            gbc.gridy = 7; gbc.insets = Insets(0, 0, 10, 0); add(sliderHash, gbc)
            gbc.gridy = 8; gbc.weighty = 1.0; gbc.anchor = GridBagConstraints.SOUTH
            gbc.insets = Insets(8, 0, 0, 0)
            btnToggle.preferredSize = Dimension(300, 44)
            add(btnToggle, gbc)
        }
        right.add(ctrlCard, BorderLayout.CENTER)
        upper.add(right, BorderLayout.CENTER)
        add(upper, BorderLayout.NORTH)

        val logCard = createCardPanel().apply {
            layout = BorderLayout(0, 8)
            border = EmptyBorder(12, 14, 12, 14)

            val logTop = JPanel(BorderLayout()).apply {
                isOpaque = false
                add(createLabel("运行日志", 12, LightTheme.SUBTEXT, bold = true), BorderLayout.WEST)

                val actions = JPanel(FlowLayout(FlowLayout.RIGHT, 8, 0)).apply {
                    isOpaque = false
                    add(createActionChip("复制", "已复制 ✓") {
                        Toolkit.getDefaultToolkit().systemClipboard
                            .setContents(StringSelection(logArea.text), null)
                    })
                    add(createActionChip("清空", "已清空 ✓") {
                        logArea.text = ""
                    })
                }
                add(actions, BorderLayout.EAST)
            }
            add(logTop, BorderLayout.NORTH)

            val scroll = JScrollPane(logArea).apply {
                border = BorderFactory.createLineBorder(LightTheme.BORDER)
                preferredSize = Dimension(820, 150)
            }
            add(scroll, BorderLayout.CENTER)
        }
        add(logCard, BorderLayout.CENTER)
    }

    private fun bindActions() {
        sliderMoveTime.addChangeListener {
            lblMoveTime.text = String.format("思考时间：%.1f 秒", sliderMoveTime.value / 10.0)
        }
        sliderThreads.addChangeListener {
            val th = sliderThreads.value
            lblThreads.text = "引擎线程：$th 线程"
            if (!sliderThreads.valueIsAdjusting) {
                scope.launch { runCatching { engine.configure(threads = th, hashMb = currentHashMb()) } }
            }
        }
        sliderHash.addChangeListener {
            val hash = currentHashMb()
            lblHash.text = "Hash 置换表：$hash MB"
            if (!sliderHash.valueIsAdjusting) {
                scope.launch { runCatching { engine.configure(threads = sliderThreads.value, hashMb = hash) } }
            }
        }
        btnToggle.addActionListener {
            if (gameJob?.isActive == true) stopLoop() else startLoop()
        }
        addWindowListener(object : WindowAdapter() {
            override fun windowClosing(e: WindowEvent?) {
                stopLoop()
                scope.cancel()
                driver.close()
                engine.close()
                vision.close()
            }
        })
    }

    private fun currentHashMb(): Int = hashOptions[sliderHash.value.coerceIn(0, hashOptions.lastIndex)]

    /** 每秒采样本进程与 Pikafish 子进程合计 CPU 占比。 */
    private fun startCpuMonitor() {
        val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
        val selfHandle = ProcessHandle.current()
        scope.launch {
            var lastSelfMs = selfHandle.info().totalCpuDuration().map { it.toMillis() }.orElse(0L)
            var lastEngPid = -1L
            var lastEngMs = 0L
            var lastWallMs = System.nanoTime() / 1_000_000L
            while (isActive) {
                delay(1000L)
                val nowWallMs = System.nanoTime() / 1_000_000L
                val wallDelta = (nowWallMs - lastWallMs).coerceAtLeast(1L)
                val curSelfMs = selfHandle.info().totalCpuDuration().map { it.toMillis() }.orElse(lastSelfMs)
                val selfDelta = (curSelfMs - lastSelfMs).coerceAtLeast(0L)

                val engHandle = runCatching { engine.currentProcess()?.takeIf { it.isAlive }?.toHandle() }.getOrNull()
                val engDelta = if (engHandle != null) {
                    val pid = engHandle.pid()
                    val curEngMs = engHandle.info().totalCpuDuration().map { it.toMillis() }.orElse(0L)
                    val delta = if (pid == lastEngPid) (curEngMs - lastEngMs).coerceAtLeast(0L) else 0L
                    lastEngPid = pid
                    lastEngMs = curEngMs
                    delta
                } else {
                    lastEngPid = -1L
                    lastEngMs = 0L
                    0L
                }

                lastSelfMs = curSelfMs
                lastWallMs = nowWallMs

                val pct = (((selfDelta + engDelta).toDouble() / (wallDelta * cores)) * 100.0).toInt().coerceIn(0, 100)
                SwingUtilities.invokeLater { lblCpu.text = "CPU ${pct}%" }
            }
        }
    }

    private fun startStartupInit() {
        scope.launch {
            appendLog("正在初始化模型与引擎...")
            try {
                vision.ensureLoaded()
                engine.start(threads = sliderThreads.value, hashMb = currentHashMb())
                appendLog("模型与引擎初始化完成")
            } catch (e: Exception) {
                appendLog("初始化失败: ${e.message}")
            }
            while (isActive) {
                val serial = driver.refreshDevice()
                SwingUtilities.invokeLater {
                    lblDevice.text = if (serial != null) "ADB 已连接：$serial" else "ADB 未连接（请插线并开调试）"
                    lblDevice.foreground = if (serial != null) Color(0x24, 0x8A, 0x3D) else LightTheme.SUBTEXT
                }
                if (serial != null && gameJob?.isActive != true) {
                    runCatching {
                        driver.captureFrame()?.use { frame ->
                            val grid = vision.detectBoardGrid(frame) ?: return@use
                            val (board, _) = vision.recognizeBoard(frame, grid)
                            if (board.validate().isValid) {
                                val side = board.detectMySide()
                                SwingUtilities.invokeLater {
                                    if (side != null) {
                                        lblSide.text = "我方阵营：${side.cnName}方 (${board.pieceCount()}子)"
                                    }
                                    boardPanel.updateState(board, null)
                                }
                            }
                        }
                    }
                }
                delay(2000)
            }
        }
    }

    private fun startLoop() {
        btnToggle.setVisual("暂停接管", LightTheme.RED)
        gameJob = scope.launch {
            try {
                controller.run()
            } catch (_: CancellationException) {
            } finally {
                SwingUtilities.invokeLater { btnToggle.setVisual("开始接管", LightTheme.BLUE) }
            }
        }
    }

    private fun stopLoop() {
        gameJob?.cancel()
        gameJob = null
        engine.stopSearch()
        btnToggle.setVisual("开始接管", LightTheme.BLUE)
        lblStatus.text = "已暂停"
        lblStatus.foreground = LightTheme.SUBTEXT
    }

    private fun appendLog(msg: String) {
        val line = "[${LocalTime.now().format(timeFmt)}] $msg\n"
        SwingUtilities.invokeLater {
            logArea.append(line)
            logArea.caretPosition = logArea.document.length
        }
    }

    private fun createCardPanel(): JPanel = object : JPanel() {
        init {
            isOpaque = false
            alignmentX = Component.LEFT_ALIGNMENT
        }

        override fun paintComponent(g: Graphics) {
            val g2 = g.create() as Graphics2D
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.color = LightTheme.CARD
            g2.fillRoundRect(0, 0, width - 1, height - 1, 16, 16)
            g2.color = LightTheme.BORDER
            g2.drawRoundRect(0, 0, width - 1, height - 1, 16, 16)
            g2.dispose()
            super.paintComponent(g)
        }
    }

    private fun createLabel(text: String, size: Int, color: Color, bold: Boolean = false): JLabel =
        JLabel(text).apply {
            font = Font("Microsoft YaHei UI", if (bold) Font.BOLD else Font.PLAIN, size)
            foreground = color
            alignmentX = Component.LEFT_ALIGNMENT
        }

    private fun createActionChip(text: String, doneText: String, onClick: () -> Unit): JLabel {
        var hovered = false
        var pressed = false
        var feedbackTimer: javax.swing.Timer? = null
        val chip = object : JLabel(text) {
            override fun paintComponent(g: Graphics) {
                if (hovered || pressed) {
                    val g2 = g.create() as Graphics2D
                    g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                    g2.color = if (pressed) Color(0xD8, 0xE8, 0xFF) else Color(0xEA, 0xF3, 0xFF)
                    g2.fillRoundRect(0, 0, width, height, 8, 8)
                    g2.dispose()
                }
                super.paintComponent(g)
            }
        }
        chip.font = Font("Microsoft YaHei UI", Font.BOLD, 11)
        chip.foreground = LightTheme.BLUE
        chip.border = EmptyBorder(2, 8, 2, 8)
        chip.cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        chip.addMouseListener(object : MouseAdapter() {
            override fun mouseEntered(e: MouseEvent?) {
                hovered = true; chip.repaint()
            }

            override fun mouseExited(e: MouseEvent?) {
                hovered = false; pressed = false; chip.repaint()
            }

            override fun mousePressed(e: MouseEvent?) {
                pressed = true; chip.repaint()
            }

            override fun mouseReleased(e: MouseEvent?) {
                val shouldFire = pressed && chip.contains(e?.point ?: return)
                pressed = false
                chip.repaint()
                if (shouldFire) {
                    onClick()
                    chip.text = doneText
                    chip.foreground = Color(0x24, 0x8A, 0x3D)
                    feedbackTimer?.stop()
                    feedbackTimer = javax.swing.Timer(1200) {
                        chip.text = text
                        chip.foreground = LightTheme.BLUE
                        chip.repaint()
                    }.apply { isRepeats = false; start() }
                }
            }
        })
        return chip
    }

    private fun createLightSlider(min: Int, max: Int, value: Int): JSlider =
        JSlider(min, max, value).apply {
            isOpaque = false
            setUI(AppleSliderUI(this))
        }

    private fun loadWindowIcon() {
        runCatching {
            val stream = javaClass.getResourceAsStream("/yisuan.png") ?: return
            val base = stream.use { ImageIO.read(it) } ?: return
            iconImages = listOf(16, 32, 48, 64, 128).map { sz ->
                base.getScaledInstance(sz, sz, java.awt.Image.SCALE_SMOOTH)
            }
        }
    }

    private fun resolveAsset(root: File, relative: String): File {
        val direct = File(root, relative)
        if (direct.exists()) return direct
        val parent = File(root.parentFile ?: root, relative)
        return if (parent.exists()) parent else direct
    }
}

private class AppleToggleRow(label: String, initial: Boolean) : JPanel(BorderLayout()) {
    var isSelected: Boolean = initial
        private set

    private val toggle = object : JPanel() {
        init {
            preferredSize = Dimension(40, 22)
            minimumSize = Dimension(40, 22)
            maximumSize = Dimension(40, 22)
            isOpaque = false
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            addMouseListener(object : MouseAdapter() {
                override fun mouseClicked(e: MouseEvent?) {
                    isSelected = !isSelected
                    repaint()
                }
            })
        }

        override fun paintComponent(g: Graphics) {
            val g2 = g.create() as Graphics2D
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.color = if (isSelected) LightTheme.GREEN else Color(0xD1, 0xD1, 0xD6)
            g2.fillRoundRect(0, 0, width, height, height, height)
            val pad = 2
            val d = height - pad * 2
            val kx = if (isSelected) width - d - pad else pad
            g2.color = Color(0, 0, 0, 24)
            g2.fillOval(kx, pad + 1, d, d)
            g2.color = Color.WHITE
            g2.fillOval(kx, pad, d, d)
            g2.dispose()
        }
    }

    init {
        isOpaque = false
        add(
            JLabel(label).apply {
                font = Font("Microsoft YaHei UI", Font.PLAIN, 12)
                foreground = LightTheme.TEXT
            },
            BorderLayout.WEST,
        )
        add(toggle, BorderLayout.EAST)
    }
}

private class AppleSliderUI(slider: JSlider) : BasicSliderUI(slider) {
    override fun getThumbSize(): Dimension = Dimension(16, 16)

    override fun paintFocus(g: Graphics) = Unit

    override fun paintTrack(g: Graphics) {
        val g2 = g.create() as Graphics2D
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        val cy = trackRect.y + trackRect.height / 2 - 2
        g2.color = LightTheme.BORDER
        g2.fillRoundRect(trackRect.x, cy, trackRect.width, 4, 4, 4)

        val fillW = (thumbRect.x + thumbRect.width / 2 - trackRect.x).coerceIn(0, trackRect.width)
        g2.color = LightTheme.BLUE
        g2.fillRoundRect(trackRect.x, cy, fillW, 4, 4, 4)
        g2.dispose()
    }

    override fun paintThumb(g: Graphics) {
        val g2 = g.create() as Graphics2D
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g2.color = Color(0, 0, 0, 28)
        g2.fillOval(thumbRect.x, thumbRect.y + 1, thumbRect.width, thumbRect.height)
        g2.color = Color.WHITE
        g2.fillOval(thumbRect.x, thumbRect.y, thumbRect.width, thumbRect.height)
        g2.color = Color(0xD1, 0xD1, 0xD6)
        g2.drawOval(thumbRect.x, thumbRect.y, thumbRect.width - 1, thumbRect.height - 1)
        g2.dispose()
    }
}

private class WinRateBar : JPanel() {
    private var displayRate: Float = 50f
    private var targetRate: Float = 50f
    private val smoothTimer = javax.swing.Timer(16) {
        val diff = targetRate - displayRate
        if (kotlin.math.abs(diff) < 0.15f) {
            displayRate = targetRate
            stopSmoothTimer()
        } else {
            displayRate += diff * 0.25f
        }
        repaint()
    }

    init {
        minimumSize = Dimension(300, 34)
        preferredSize = Dimension(300, 34)
        maximumSize = Dimension(360, 34)
        isOpaque = false
        alignmentX = Component.LEFT_ALIGNMENT
    }

    fun setWinRate(value: Float) {
        targetRate = value.coerceIn(0f, 100f)
        if (!smoothTimer.isRunning) smoothTimer.start()
    }

    private fun stopSmoothTimer() {
        if (smoothTimer.isRunning) smoothTimer.stop()
    }

    override fun paintComponent(g: Graphics) {
        super.paintComponent(g)
        val g2 = g.create() as Graphics2D
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)

        g2.font = Font("Microsoft YaHei UI", Font.PLAIN, 11)
        g2.color = LightTheme.SUBTEXT
        g2.drawString("胜率估算", 0, 12)

        val pct = String.format("%.1f%%", displayRate)
        g2.font = Font("Microsoft YaHei UI", Font.BOLD, 11)
        g2.color = LightTheme.TEXT
        val fm = g2.fontMetrics
        g2.drawString(pct, width - fm.stringWidth(pct), 12)

        val barY = 20
        val barH = 8
        g2.color = LightTheme.BORDER
        g2.fillRoundRect(0, barY, width, barH, barH, barH)

        val fillW = (width * (displayRate / 100f)).toInt().coerceIn(0, width)
        g2.color = when {
            displayRate >= 55f -> LightTheme.GREEN
            displayRate <= 45f -> LightTheme.RED
            else -> LightTheme.BLUE
        }
        g2.fillRoundRect(0, barY, fillW, barH, barH, barH)
        g2.dispose()
    }
}

private class RoundedButton(label: String, private var bgColor: Color) : JButton(label) {
    init {
        isFocusPainted = false
        isContentAreaFilled = false
        isBorderPainted = false
        foreground = Color.WHITE
        font = Font("Microsoft YaHei UI", Font.BOLD, 14)
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
    }

    fun setVisual(label: String, color: Color) {
        text = label
        bgColor = color
        repaint()
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g2.color = if (model.isPressed) bgColor.darker() else bgColor
        g2.fillRoundRect(0, 0, width, height, 12, 12)
        g2.dispose()
        super.paintComponent(g)
    }
}

fun main() {
    val cwd = File(System.getProperty("user.dir"))
    val root = if (File(cwd, "engine").exists()) cwd else cwd.parentFile ?: cwd
    SwingUtilities.invokeLater {
        YisuanDesktopWindow(root).isVisible = true
    }
}
