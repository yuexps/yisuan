package top.msfxp.yisuan.desktop

import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class DesktopModelVerifyTest {

    @Test
    fun `校验 YOLO ONNX 模型输入输出签名符合预期`() {
        val root = File(System.getProperty("user.dir")).let {
            if (File(it, "assets").exists()) it else it.parentFile
        }
        val modelFile = File(root, "assets/xiangqi_yolo.onnx")
        assertTrue("模型文件不存在: ${modelFile.absolutePath}", modelFile.exists())

        val env = OrtEnvironment.getEnvironment()
        env.createSession(modelFile.absolutePath, OrtSession.SessionOptions()).use { sess ->
            assertTrue(sess.inputNames.contains("images"))
            assertEquals(1, sess.outputNames.size)
        }
    }
}
