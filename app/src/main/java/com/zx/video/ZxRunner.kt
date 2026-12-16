package com.zx.video

import android.content.Context
import android.os.Build
import android.os.Process as AndroidProcess
import android.util.Log
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.net.InetAddress
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.Locale
import java.util.TimeZone

object ZxRunner {
    private const val TAG = "ZX_RUNNER"
    private const val LOG_FILE = "zx-engine.log"
    private const val MAX_MEMORY_LINES = 800
    private const val MAX_LOG_BYTES = 1_500_000L
    private const val START_TIMEOUT_MS = 90_000L
    @Volatile
    var PORT = 8080
        private set
    const val BASE_PATH = "/zx"
    val BASE_URL: String
        get() = "http://127.0.0.1:$PORT$BASE_PATH/"

    private val logLock = Any()
    private val processLock = Any()
    private val recentLines = Collections.synchronizedList(mutableListOf<String>())

    @Volatile
    private var proc: Process? = null

    @Volatile
    private var runGeneration: Long = 0

    @Volatile
    var lastError: String = ""
        private set

    fun start(context: Context, onLog: (String) -> Unit = {}): Boolean {
        val generation = synchronized(processLock) {
            runGeneration += 1
            runGeneration
        }
        val existing = proc
        if (existing != null && isAlive(existing)) {
            record(context, onLog, "Engine process is already running")
            return true
        }
        synchronized(processLock) {
            if (proc === existing) proc = null
        }
        lastError = ""

        val app = context.applicationContext
        val bin = File(app.applicationInfo.nativeLibraryDir, "libzx.so")
        val dataDir = File(app.filesDir, "zx-data")
        val tmpDir = File(app.cacheDir, "zx-tmp")
        val mediaDir = File(dataDir, "media")
        val runtimeLibDir = File(app.filesDir, "runtime-libs")

        record(app, onLog, "========== ZX engine startup ==========")
        record(app, onLog, "Time=${timestamp()} pid=${AndroidProcess.myPid()} sdk=${Build.VERSION.SDK_INT} release=${Build.VERSION.RELEASE}")
        record(app, onLog, "Supported ABIs=${Build.SUPPORTED_ABIS.joinToString()}")
        record(app, onLog, "Binary path=${bin.absolutePath}")
        record(app, onLog, "Binary exists=${bin.exists()} readable=${bin.canRead()} executable=${bin.canExecute()} bytes=${if (bin.exists()) bin.length() else 0}")
        record(app, onLog, "nativeLibraryDir=${app.applicationInfo.nativeLibraryDir}")
        record(app, onLog, "filesDir=${app.filesDir.absolutePath}")
        record(app, onLog, "cacheDir=${app.cacheDir.absolutePath}")

        val supportLib = File(app.applicationInfo.nativeLibraryDir, "libandroid-support.so")
        record(app, onLog, "Android compatibility library=${supportLib.absolutePath} exists=${supportLib.exists()} readable=${supportLib.canRead()}")
        if (!supportLib.isFile || !supportLib.canRead()) {
            return fail(app, onLog, "Required libandroid-support.so is not packaged for arm64-v8a")
        }

        if (!bin.exists() || !bin.isFile) {
            return fail(app, onLog, "libzx.so is missing from the installed APK native library directory")
        }
        if (!bin.canRead()) {
            return fail(app, onLog, "libzx.so exists but the app cannot read it")
        }

        try {
            val header = ByteArray(20)
            bin.inputStream().use { input ->
                if (input.read(header) != header.size || header[0] != 0x7f.toByte() || header[1] != 'E'.code.toByte() || header[2] != 'L'.code.toByte() || header[3] != 'F'.code.toByte()) {
                    return fail(app, onLog, "libzx.so is not a valid ELF executable")
                }
                val machine = (header[18].toInt() and 0xff) or ((header[19].toInt() and 0xff) shl 8)
                record(app, onLog, "ELF class=${header[4].toInt() and 0xff} machine=$machine (AArch64=183)")
                if (machine != 183) return fail(app, onLog, "Wrong native ABI: expected AArch64 (arm64-v8a), found ELF machine $machine")
            }
        } catch (e: Exception) {
            return fail(app, onLog, "Could not inspect libzx.so: ${describe(e)}", e)
        }

        for (dir in listOf(dataDir, tmpDir, mediaDir, runtimeLibDir)) {
            if (!dir.exists() && !dir.mkdirs() && !dir.isDirectory) {
                return fail(app, onLog, "Could not create app directory: ${dir.absolutePath}")
            }
            if (!dir.isDirectory || !dir.canWrite() || !dir.canRead()) {
                return fail(app, onLog, "App directory is not readable/writable: ${dir.absolutePath} (read=${dir.canRead()}, write=${dir.canWrite()})")
            }
            record(app, onLog, "Directory OK: ${dir.absolutePath} readable=${dir.canRead()} writable=${dir.canWrite()}")
        }
        val usableBytes = tmpDir.usableSpace
        record(app, onLog, "Available temp storage=${usableBytes / (1024L * 1024L)} MiB")
        if (usableBytes < 120L * 1024L * 1024L) {
            record(app, onLog, "WARNING: less than 120 MiB available for the one-file Python runtime extraction")
        }

        val zlib = File(runtimeLibDir, "libz.so.1")
        try {
            val bundledZlibSize = app.assets.open("runtime/arm64-v8a/libz.so.1").use { source ->
                zlib.outputStream().use { destination -> source.copyTo(destination) }
            }
            zlib.setReadable(true, true)
            record(app, onLog, "Bundled Android zlib copied: ${zlib.absolutePath} bytes=$bundledZlibSize readable=${zlib.canRead()}")
        } catch (e: Exception) {
            return fail(app, onLog, "Cannot prepare required libz.so.1 from APK assets: ${describe(e)}", e)
        }

        val executable = try {
            bin.setExecutable(true, false)
        } catch (e: Exception) {
            record(app, onLog, "setExecutable threw: ${describe(e)}", e)
            false
        }
        record(app, onLog, "setExecutable result=$executable nowExecutable=${bin.canExecute()}")

        val selectedPort = try {
            ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        } catch (e: Exception) {
            return fail(app, onLog, "Could not choose a free local port: ${describe(e)}", e)
        }
        PORT = selectedPort
        record(app, onLog, "Selected free app-local port=$PORT")

        // Keep the invocation in sync with android-arm64/ZxRunner.kt shipped in the binary ZIP.
        // That wrapper does not pass --base; the server itself serves the /zx path.
        val command = listOf(
            bin.absolutePath,
            "serve",
            "--host", "127.0.0.1",
            "--port", PORT.toString(),
            "--data", dataDir.absolutePath,
            "--no-auth"
        )
        record(app, onLog, "Command=${command.joinToString(" ")}")

        return try {
            val builder = ProcessBuilder(command)
                .directory(dataDir)
                .redirectErrorStream(true)
            val env = builder.environment()
            env["HOME"] = dataDir.absolutePath
            env["TMPDIR"] = tmpDir.absolutePath
            env["TEMP"] = tmpDir.absolutePath
            env["TMP"] = tmpDir.absolutePath
            env["PYTHONUNBUFFERED"] = "1"
            env["ZX_DATA_DIR"] = dataDir.absolutePath
            env["PATH"] = "${app.applicationInfo.nativeLibraryDir}:/system/bin:/system/xbin:/vendor/bin"
            env["LD_LIBRARY_PATH"] = "${app.applicationInfo.nativeLibraryDir}:${runtimeLibDir.absolutePath}"
            env.remove("_PYI_APPLICATION_HOME_DIR")
            env.remove("_PYI_PARENT_PROCESS_LEVEL")
            env.remove("_PYI_ARCHIVE_FILE")

            if (generation != runGeneration) {
                lastError = "Startup cancelled before the engine process was launched"
                record(app, onLog, lastError)
                return false
            }
            val process = builder.start()
            synchronized(processLock) {
                if (generation != runGeneration) {
                    process.destroy()
                    lastError = "Startup cancelled while launching the engine process"
                    record(app, onLog, lastError)
                    return false
                }
                proc = process
            }
            record(app, onLog, "Native process started; javaProcessAlive=${isAlive(process)}")

            Thread({
                try {
                    process.inputStream.bufferedReader().useLines { lines ->
                        lines.forEach { line -> record(app, onLog, "[engine] $line") }
                    }
                    record(app, onLog, "Engine output stream closed")
                } catch (e: Exception) {
                    record(app, onLog, "Reading engine output failed: ${describe(e)}", e)
                }
            }, "zx-engine-output").apply { isDaemon = true }.start()

            Thread.sleep(300)
            if (!isAlive(process)) {
                val code = try { process.exitValue() } catch (_: Exception) { -999 }
                lastError = "Engine process exited immediately (exit code $code)"
                record(app, onLog, "ERROR: $lastError")
                synchronized(processLock) { if (proc === process) proc = null }
                return false
            }

            waitForServer(app, process, generation, onLog)
        } catch (e: Exception) {
            synchronized(processLock) { if (generation == runGeneration) proc = null }
            fail(app, onLog, "Could not start native process: ${describe(e)}", e)
        }
    }

    private fun waitForServer(context: Context, process: Process, generation: Long, onLog: (String) -> Unit): Boolean {
        val startedAt = System.currentTimeMillis()
        var lastProbe = "not attempted"
        var attempt = 0
        while (System.currentTimeMillis() - startedAt < START_TIMEOUT_MS) {
            if (generation != runGeneration) {
                lastError = "Engine startup was cancelled"
                record(context, onLog, lastError)
                return false
            }
            attempt++
            if (!isAlive(process)) {
                val code = try { process.exitValue() } catch (_: Exception) { -999 }
                lastError = "Engine exited during startup (exit code $code)"
                record(context, onLog, "ERROR: $lastError")
                record(context, onLog, "Last HTTP probe: $lastProbe")
                synchronized(processLock) { if (proc === process) proc = null }
                return false
            }

            var connection: HttpURLConnection? = null
            try {
                connection = URL(BASE_URL).openConnection() as HttpURLConnection
                connection.connectTimeout = 800
                connection.readTimeout = 800
                connection.instanceFollowRedirects = false
                connection.requestMethod = "GET"
                val code = connection.responseCode
                lastProbe = "HTTP $code from $BASE_URL"
                if (attempt == 1 || code in 200..399 || attempt % 10 == 0) {
                    record(context, onLog, "Readiness probe #$attempt: $lastProbe")
                }
                if (!isAlive(process)) {
                    val exitCode = try { process.exitValue() } catch (_: Exception) { -999 }
                    lastError = "Engine process exited while checking HTTP readiness (exit code $exitCode)"
                    record(context, onLog, "ERROR: $lastError; ignoring localhost reply from a different process")
                    synchronized(processLock) { if (proc === process) proc = null }
                    return false
                }
                if (code in 200..399) {
                    record(context, onLog, "Engine HTTP endpoint is reachable after ${(System.currentTimeMillis() - startedAt) / 1000}s")
                    return true
                }
                if (code == 401 || code == 403) {
                    lastError = "Unexpected HTTP $code from the selected localhost port; refusing to open another service as ZX Video"
                    record(context, onLog, "ERROR: $lastError (the engine is configured with --no-auth)")
                    try { process.destroy() } catch (_: Exception) {}
                    synchronized(processLock) { if (proc === process) proc = null }
                    return false
                }
                if (code == 404) {
                    lastError = "ZX server responded, but dashboard route $BASE_PATH returned HTTP 404"
                    record(context, onLog, "ERROR: $lastError")
                    try { process.destroy() } catch (_: Exception) {}
                    synchronized(processLock) { if (proc === process) proc = null }
                    return false
                }
            } catch (e: Exception) {
                lastProbe = "${e.javaClass.simpleName}: ${e.message ?: "no detail"}"
                if (attempt == 1 || attempt % 10 == 0) {
                    record(context, onLog, "Readiness probe #$attempt failed: $lastProbe")
                }
            } finally {
                connection?.disconnect()
            }
            try {
                Thread.sleep(500)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                lastError = "Startup wait was interrupted"
                record(context, onLog, "ERROR: $lastError")
                return false
            }
        }

        lastError = "Engine process stayed alive but no HTTP response arrived within ${START_TIMEOUT_MS / 1000}s"
        record(context, onLog, "ERROR: $lastError")
        record(context, onLog, "Last HTTP probe: $lastProbe")
        record(context, onLog, "Possible causes: unsupported CLI option, bind failure, extraction failure, or server route/config mismatch")
        try { process.destroy() } catch (e: Exception) { record(context, onLog, "Could not stop timed-out process: ${describe(e)}", e) }
        synchronized(processLock) { if (proc === process) proc = null }
        return false
    }

    fun stop(context: Context? = null) {
        val process = synchronized(processLock) {
            runGeneration += 1
            val active = proc
            proc = null
            active
        }
        if (process != null) {
            try {
                process.destroy()
                record(context, {}, "Stop requested for engine process")
            } catch (e: Exception) {
                record(context, {}, "Stopping engine failed: ${describe(e)}", e)
            }
        }
    }

    fun log(context: Context, message: String) {
        record(context.applicationContext, {}, message)
    }

    fun getLogs(context: Context): String {
        val logFile = File(context.applicationContext.filesDir, LOG_FILE)
        return synchronized(logLock) {
            try {
                if (logFile.exists()) logFile.readText().takeLast(200_000) else recentLines.joinToString("\n")
            } catch (e: Exception) {
                (recentLines.joinToString("\n") + "\n[Unable to read log file: ${describe(e)}]").takeLast(200_000)
            }
        }
    }

    fun clearLogs(context: Context) {
        synchronized(logLock) {
            recentLines.clear()
            val logFile = File(context.applicationContext.filesDir, LOG_FILE)
            try { logFile.delete() } catch (_: Exception) {}
        }
        lastError = ""
        record(context.applicationContext, {}, "Logs cleared")
    }

    private fun fail(context: Context, onLog: (String) -> Unit, message: String, error: Throwable? = null): Boolean {
        lastError = message
        record(context, onLog, "ERROR: $message", error)
        return false
    }

    private fun record(context: Context?, onLog: (String) -> Unit, message: String, error: Throwable? = null) {
        val formatted = buildString {
            append(timestamp())
            append(" ")
            append(message)
            if (error != null) {
                val trace = StringWriter().also { error.printStackTrace(PrintWriter(it)) }.toString()
                append("\n")
                append(trace.trimEnd())
            }
        }
        Log.i(TAG, message)
        if (error != null) Log.e(TAG, "Details for: $message", error)
        synchronized(logLock) {
            recentLines.add(formatted)
            while (recentLines.size > MAX_MEMORY_LINES) recentLines.removeAt(0)
            if (context != null) {
                try {
                    val file = File(context.applicationContext.filesDir, LOG_FILE)
                    if (file.exists() && file.length() > MAX_LOG_BYTES) {
                        val tail = file.readLines().takeLast(MAX_MEMORY_LINES / 2).joinToString("\n")
                        file.writeText(tail + "\n")
                    }
                    file.appendText(formatted + "\n")
                } catch (e: Exception) {
                    Log.e(TAG, "Could not persist engine log", e)
                }
            }
        }
        try { onLog(formatted) } catch (e: Exception) { Log.e(TAG, "Log callback failed", e) }
    }

    private fun timestamp(): String = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS Z", Locale.US).apply {
        timeZone = TimeZone.getDefault()
    }.format(Date())

    private fun describe(error: Throwable): String = buildString {
        append(error.javaClass.name)
        error.message?.let { append(": ").append(it) }
        error.cause?.let { cause -> append("; caused by ").append(cause.javaClass.name).append(": ").append(cause.message ?: "") }
    }

    private fun isAlive(process: Process): Boolean = try {
        process.exitValue()
        false
    } catch (_: IllegalThreadStateException) {
        true
    } catch (_: Exception) {
        false
    }
}
