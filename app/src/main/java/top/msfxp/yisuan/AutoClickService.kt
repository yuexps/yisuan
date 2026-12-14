package top.msfxp.yisuan

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Bitmap
import android.graphics.Path
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import kotlin.random.Random

/** 无障碍服务：负责原生无损截屏（带超时保护）与手势点击。 */
class AutoClickService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        super.onDestroy()
        if (instance === this) instance = null
    }

    fun tap(x: Int, y: Int, jitter: Int = 4): Boolean {
        val tx = (x + Random.nextInt(-jitter, jitter + 1)).coerceAtLeast(1).toFloat()
        val ty = (y + Random.nextInt(-jitter, jitter + 1)).coerceAtLeast(1).toFloat()
        val path = Path().apply { moveTo(tx, ty) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 45L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGesture(gesture, null, null)
    }

    /** 通过无障碍接口截屏，超时返回 null 防止永久挂起。 */
    suspend fun takeScreenshotBitmap(timeoutMs: Long = 3000L): Bitmap? = withTimeoutOrNull(timeoutMs) {
        suspendCancellableCoroutine { cont ->
            try {
                takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    mainExecutor,
                    object : TakeScreenshotCallback {
                        override fun onSuccess(screenshot: ScreenshotResult) {
                            val hwBuf = screenshot.hardwareBuffer
                            val softBmp = try {
                                val hwBmp = Bitmap.wrapHardwareBuffer(hwBuf, screenshot.colorSpace)
                                val copy = hwBmp?.copy(Bitmap.Config.ARGB_8888, false)
                                hwBmp?.recycle()
                                copy
                            } catch (_: Exception) {
                                null
                            } finally {
                                hwBuf.close()
                            }
                            if (cont.isActive) {
                                cont.resume(softBmp)
                            } else {
                                softBmp?.recycle()
                            }
                        }

                        override fun onFailure(errorCode: Int) {
                            if (cont.isActive) cont.resume(null)
                        }
                    },
                )
            } catch (_: Exception) {
                if (cont.isActive) cont.resume(null)
            }
        }
    }

    companion object {
        @Volatile
        var instance: AutoClickService? = null
            private set

        fun isAvailable(): Boolean = instance != null
    }
}
