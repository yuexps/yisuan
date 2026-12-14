import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

plugins {
    id("org.jetbrains.kotlin.jvm")
    application
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

application {
    mainClass.set("top.msfxp.yisuan.desktop.DesktopMainKt")
    applicationDefaultJvmArgs = listOf("-Dfile.encoding=UTF-8", "-Dsun.stdout.encoding=UTF-8")
}

dependencies {
    implementation(project(":core"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
    implementation("com.microsoft.onnxruntime:onnxruntime:1.20.0")
    testImplementation("junit:junit:4.13.2")
}

fun findJdkBin(toolName: String): String {
    val candidates = listOf(
        File(System.getProperty("java.home"), "bin/$toolName"),
        File("C:/Program Files/Java/jdk-21/bin/$toolName"),
        File("C:/Program Files/Java/jdk-17/bin/$toolName"),
    )
    return candidates.firstOrNull { it.exists() }?.absolutePath ?: toolName
}

val prepareSlimLibs = tasks.register("prepareSlimLibs") {
    dependsOn("installDist")
    val srcDir = layout.buildDirectory.dir("install/desktop/lib").get().asFile
    val dstDir = layout.buildDirectory.dir("slim-lib").get().asFile

    doLast {
        dstDir.deleteRecursively()
        dstDir.mkdirs()
        srcDir.listFiles()?.forEach { jar ->
            val target = File(dstDir, jar.name)
            if (jar.name.startsWith("onnxruntime-") && jar.name.endsWith(".jar")) {
                // 仅保留 Windows x64 原生库，剔除 Linux/macOS/ARM64 二进制
                ZipFile(jar).use { zf ->
                    ZipOutputStream(target.outputStream().buffered()).use { zos ->
                        val entries = zf.entries()
                        while (entries.hasMoreElements()) {
                            val e = entries.nextElement()
                            if (e.name.startsWith("ai/onnxruntime/native/") &&
                                !e.name.startsWith("ai/onnxruntime/native/win-x64/")
                            ) {
                                continue
                            }
                            zos.putNextEntry(ZipEntry(e.name))
                            if (!e.isDirectory) {
                                zf.getInputStream(e).use { it.copyTo(zos) }
                            }
                            zos.closeEntry()
                        }
                    }
                }
            } else {
                jar.copyTo(target, overwrite = true)
            }
        }
    }
}

val buildMinimalRuntime = tasks.register<Exec>("buildMinimalRuntime") {
    val runtimeDir = layout.buildDirectory.dir("minimal-runtime").get().asFile
    doFirst {
        runtimeDir.deleteRecursively()
    }
    commandLine(
        findJdkBin("jlink.exe"),
        "--add-modules", "java.base,java.desktop,java.logging",
        "--strip-debug",
        "--no-man-pages",
        "--no-header-files",
        "--compress=zip-6",
        "--output", runtimeDir.absolutePath,
    )
}

tasks.register<Exec>("packageWindows") {
    dependsOn(prepareSlimLibs, buildMinimalRuntime)
    val outDir = layout.buildDirectory.dir("package").get().asFile
    val slimLibDir = layout.buildDirectory.dir("slim-lib").get().asFile
    val runtimeDir = layout.buildDirectory.dir("minimal-runtime").get().asFile
    val iconFile = rootProject.file("assets/yisuan.ico")
    val appVersion = (project.findProperty("appVersion") as? String) ?: "1.1"

    doFirst {
        outDir.deleteRecursively()
        outDir.mkdirs()
    }

    val argsList = mutableListOf(
        findJdkBin("jpackage.exe"),
        "--type", "app-image",
        "--name", "Yisuan",
        "--app-version", appVersion,
        "--vendor", "Yisuan",
        "--description", "弈算 - 中国象棋 AI 助手",
        "--copyright", "Copyright (c) 2026 Yisuan (GPL-3.0)",
        "--input", slimLibDir.absolutePath,
        "--runtime-image", runtimeDir.absolutePath,
        "--main-jar", "desktop.jar",
        "--main-class", "top.msfxp.yisuan.desktop.DesktopMainKt",
        "--dest", outDir.absolutePath,
        "--java-options", "-Dfile.encoding=UTF-8",
        "--java-options", "-Dsun.stdout.encoding=UTF-8",
    )
    if (iconFile.exists()) {
        argsList += listOf("--icon", iconFile.absolutePath)
    }
    commandLine(argsList)
}
