package com.zx.video

import android.content.Context
import android.util.Log
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

object ZxRunner {
    private const val TAG = "ZX_RUNNER"
    const val PORT = 8080
    const val BASE_PATH = "/zx"
    const val BASE_URL = "http://127.0.0.1:$PORT$BASE_PATH/"

    @Volatile
    private var proc: Process? = null

    @Synchronized
    fun start(context: Context, onLog: (String) -> Unit = {}): Boolean {
        val existing = proc
        if (existing != null && isAlive(existing)) {
            onLog("ZX already running")
            return true
        }

        val bin = File(context.applicationInfo.nativeLibraryDir, "libzx.so")
        if (!bin.exists()) {
            onLog("ERROR: libzx.so missing in nativeLibraryDir")
            onLog("nativeLibraryDir = ${context.applicationInfo.nativeLibraryDir}")
            return false
        }

        try {
            bin.setExecutable(true, false)
        } catch (_: Exception) {}

        val dataDir = File(context.filesDir, "zx-data").apply { mkdirs() }
        val mediaDir = File(dataDir, "media").apply { mkdirs() }
        val tmpDir = File(context.cacheDir, "zx-tmp").apply { mkdirs() }

        val cmd = listOf(
            bin.absolutePath,
            "serve",
            "--host", "127.0.0.1",
            "--port", PORT.toString(),
            "--data", dataDir.absolutePath,
            "--base", BASE_PATH,
            "--no-auth"
        )

        onLog("CMD: ${cmd.joinToString(" ")}")

        return try {
            val pb = ProcessBuilder(cmd)
            pb.directory(dataDir)
            pb.redirectErrorStream(true)

            val env = pb.environment()
            env["HOME"] = dataDir.absolutePath
            env["TMPDIR"] = tmpDir.absolutePath
            env["TEMP"] = tmpDir.absolutePath
            env["TMP"] = tmpDir.absolutePath
            env["PYTHONUNBUFFERED"] = "1"
            env["ZX_DATA_DIR"] = dataDir.absolutePath
            env["PATH"] = "${context.applicationInfo.nativeLibraryDir}:/system/bin:/system/xbin:/vendor/bin"
            env["LD_LIBRARY_PATH"] = context.applicationInfo.nativeLibraryDir

            val p = pb.start()
            proc = p

            // Drain output continuously so pipe never blocks
            Thread {
                try {
                    p.inputStream.bufferedReader().useLines { lines ->
                        lines.forEach { line ->
                            Log.d(TAG, line)
                            onLog(line)
                        }
                    }
                } catch (_: Exception) {}
            }.apply { isDaemon = true }.start()

            // Wait for HTTP server ready (max 25 seconds)
            if (waitForServer(onLog)) {
                true
            } else {
                if (!isAlive(p)) {
                    onLog("Process exited early: ${p.exitValue()}")
                } else {
                    onLog("Server timeout on port $PORT")
                }
                stop()
                false
            }
        } catch (e: Exception) {
            Log.e(TAG, "Start failed", e)
            onLog("Exception: ${e.localizedMessage}")
            proc = null
            false
        }
    }

    private fun isAlive(p: Process): Boolean {
        return try {
            p.exitValue()
            false
        } catch (_: IllegalThreadStateException) {
            true
        }
    }

    private fun waitForServer(onLog: (String) -> Unit): Boolean {
        val target = URL(BASE_URL)
        for (i in 1..50) {
            val p = proc
            if (p != null && !isAlive(p)) return false

            try {
                val conn = target.openConnection() as HttpURLConnection
                conn.connectTimeout = 400
                conn.readTimeout = 400
                conn.requestMethod = "GET"
                val code = conn.responseCode
                conn.disconnect()
                if (code in 200..399) {
                    onLog("✅ Server ready (${i * 500}ms)")
                    return true
                }
            } catch (_: Exception) {}

            try { Thread.sleep(500) } catch (_: InterruptedException) {}
        }
        return false
    }

    @Synchronized
    fun stop() {
        try {
            proc?.destroy()
        } catch (_: Exception) {}
        proc = null
    }
}
