package top.msfxp.yisuan.device

import android.graphics.Bitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.msfxp.yisuan.AutoClickService
import top.msfxp.yisuan.ShizukuBridge
import top.msfxp.yisuan.core.ScreenDriver
import top.msfxp.yisuan.core.ScreenFrame

/** 封装 Android Bitmap 的跨平台屏幕帧实现。 */
class BitmapScreenFrame(val bitmap: Bitmap) : ScreenFrame {
    override val width: Int get() = bitmap.width
    override val height: Int get() = bitmap.height

    override fun close() {
        if (!bitmap.isRecycled) {
            bitmap.recycle()
        }
    }
}

/** 基于 Shizuku / Stellar 的屏幕驱动。 */
class ShizukuScreenDriver : ScreenDriver {
    override val displayName: String = "Stellar"
    override val pollIntervalMs: Long = 300L

    override fun isReady(): Boolean = ShizukuBridge.isGranted()
    override fun notReadyTitle(): String = "Stellar未授权"
    override fun notReadyLog(): String = "请先在主界面授权 Stellar"

    override suspend fun captureFrame(): ScreenFrame? = withContext(Dispatchers.IO) {
        ShizukuBridge.captureScreen()?.let { BitmapScreenFrame(it) }
    }

    override suspend fun tap(x: Int, y: Int): Boolean = withContext(Dispatchers.IO) {
        ShizukuBridge.tap(x, y)
    }
}

/** 基于系统无障碍服务的屏幕驱动。 */
class AccessibilityScreenDriver : ScreenDriver {
    override val displayName: String = "无障碍"
    override val pollIntervalMs: Long = 550L

    override fun isReady(): Boolean = AutoClickService.isAvailable()
    override fun notReadyTitle(): String = "无障碍未开"
    override fun notReadyLog(): String = "请先在主界面开启无障碍"

    override suspend fun captureFrame(): ScreenFrame? {
        return AutoClickService.instance?.takeScreenshotBitmap()?.let { BitmapScreenFrame(it) }
    }

    override suspend fun tap(x: Int, y: Int): Boolean {
        return AutoClickService.instance?.tap(x, y) == true
    }
}
