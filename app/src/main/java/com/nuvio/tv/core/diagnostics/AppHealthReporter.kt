package com.nuvio.tv.core.diagnostics

import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.FrameMetrics
import android.view.Window
import androidx.annotation.RequiresApi
import com.nuvio.tv.BuildConfig
import java.io.File
import java.net.URL
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection

/**
 * App-health reporter for sevd's ingest over HTTPS. Off unless it has a key: [BuildConfig.APP_HEALTH_KEY]
 * (empty in every committed build), else one set per device over adb ([AppHealthKeyReceiver], kept in
 * the "app_health" prefs). With no key, [install] returns before starting a thread, writing or sending.
 *
 * Main thread: only registration (handler, lifecycle callbacks). All disk and network work runs on
 * one low-priority background thread; every entry point swallows its own failures, so the reporter
 * cannot crash or slow the app. The one synchronous write is the crash record in the uncaught handler.
 */
object AppHealthReporter {
    private const val TAG = "AppHealth"
    private const val INGEST_URL = "https://app-health.7ven.org:8843/v1/app-health/ingest"
    private const val TIMEOUT_MS = 5_000
    private const val LAUNCH_DELAY_SECONDS = 15L
    private const val QUEUE_FILE = "app-health-queue.txt"
    private const val CRASH_MARK_FILE = "app-health-crash.txt"
    private const val PREFS = "app_health"
    private const val PREF_LAST_EXIT_MS = "last_exit_ms"
    private const val PREF_KEY = "key"
    private const val FIRST_RUN_LOOKBACK_MS = 24 * 60 * 60 * 1000L
    private const val COLD_LAUNCH_GAP_MS = 2_000L

    private val lock = Any()
    @Volatile private var installed = false
    @Volatile private var holdUntilNextLaunch = false
    private lateinit var appContext: Context
    @Volatile private var key: String = ""
    private lateinit var executor: ScheduledExecutorService

    // Frame-metrics state, touched only on frameHandler's thread.
    private lateinit var frameHandler: Handler
    private val slowFrames = SlowFrameWindow()
    private var foregroundAccumMs = 0L
    private var resumedAtUptime = -1L
    private var resumedCount = 0
    private var firstFrameSeen = false
    private var processStartElapsed = 0L
    private var installElapsed = 0L
    @Volatile private var coldLaunch = true
    private var firstActivitySeen = false // main thread

    private val frameListener = Window.OnFrameMetricsAvailableListener { _, metrics, _ ->
        try {
            onFrame(metrics.getMetric(FrameMetrics.TOTAL_DURATION))
        } catch (_: Throwable) {
        }
    }

    /** The key to run with: the build's, else the one stored on this device, else "" (off). */
    fun resolveKey(context: Context): String = try {
        AppHealthKey.choose(
            BuildConfig.APP_HEALTH_KEY,
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(PREF_KEY, null),
        )
    } catch (_: Throwable) {
        BuildConfig.APP_HEALTH_KEY
    }

    /**
     * Stores (64 hex) or clears ("") the device key; a stored key starts the reporter now if it is
     * not running, a cleared one stops sends and crash writes if there is no key built into the APK
     * (the threads end with the process). False if the write failed.
     */
    fun setKey(app: Application, newKey: String): Boolean {
        val stored = try {
            val edit = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            if (newKey.isEmpty()) edit.remove(PREF_KEY) else edit.putString(PREF_KEY, newKey)
            edit.commit()
        } catch (_: Throwable) {
            false
        }
        if (!stored) return false
        val effective = resolveKey(app)
        if (installed) {
            synchronized(lock) { key = effective }
        } else {
            install(app, effective)
        }
        return true
    }

    fun install(app: Application, key: String = BuildConfig.APP_HEALTH_KEY) {
        if (key.isEmpty() || installed) return
        try {
            installed = true
            this.key = key
            appContext = app.applicationContext
            installElapsed = SystemClock.elapsedRealtime()
            processStartElapsed = Process.getStartElapsedRealtime()
            executor = Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, "app-health").apply {
                    isDaemon = true
                    priority = Thread.MIN_PRIORITY
                }
            }
            installCrashHandler()
            executor.schedule({ safely { onLaunch() } }, LAUNCH_DELAY_SECONDS, TimeUnit.SECONDS)
            frameHandler = Handler(
                HandlerThread("app-health-frames", Process.THREAD_PRIORITY_BACKGROUND).apply { start() }.looper
            )
            app.registerActivityLifecycleCallbacks(lifecycle)
        } catch (t: Throwable) {
            Log.w(TAG, "install failed: ${t.javaClass.simpleName}")
        }
    }

    private inline fun safely(block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            Log.w(TAG, "reporter step failed: ${t.javaClass.simpleName}")
        }
    }

    private fun nowSeconds(): Long = System.currentTimeMillis() / 1000

    // ---- uncaught exceptions: record now, send at the next launch ----

    private fun installCrashHandler() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                recordCrash(throwable)
            } catch (_: Throwable) {
            }
            if (previous != null) {
                previous.uncaughtException(thread, throwable)
            } else {
                Process.killProcess(Process.myPid())
                System.exit(10)
            }
        }
    }

    private fun recordCrash(throwable: Throwable) {
        val exc = AppHealthPayload.excTag(throwable)
        val where = AppHealthPayload.whereTag(throwable.stackTrace)
        val now = nowSeconds()
        synchronized(lock) {
            if (key.isEmpty()) return
            val markFile = File(appContext.filesDir, CRASH_MARK_FILE)
            val lastMark = if (markFile.exists()) markFile.readText() else null
            if (!AppHealthPayload.shouldRecordCrash(lastMark, exc, where, now)) return
            val body = AppHealthPayload.body(
                UUID.randomUUID().toString(), BuildConfig.VERSION_NAME, "uncaught-exception", now,
                mapOf("exc" to exc, "where" to where),
            ) ?: return
            writeQueue(AppHealthPayload.appendCapped(readQueue(), body))
            markFile.writeText(AppHealthPayload.crashMark(exc, where, now))
        }
    }

    // ---- the queue (app-private file, one JSON body per line, at most 20) ----

    private fun queueFile() = File(appContext.filesDir, QUEUE_FILE)

    private fun readQueue(): List<String> {
        val file = queueFile()
        if (!file.exists()) return emptyList()
        return file.readLines().filter { it.isNotBlank() }
    }

    private fun writeQueue(records: List<String>) {
        val file = queueFile()
        if (records.isEmpty()) {
            file.delete()
            return
        }
        val tmp = File(file.parentFile, "$QUEUE_FILE.tmp")
        tmp.writeText(records.joinToString("\n", postfix = "\n"))
        if (!tmp.renameTo(file)) {
            file.writeText(records.joinToString("\n", postfix = "\n"))
            tmp.delete()
        }
    }

    private fun enqueue(records: List<String>) {
        if (records.isEmpty()) return
        synchronized(lock) {
            writeQueue(records.fold(readQueue()) { queue, record -> AppHealthPayload.appendCapped(queue, record) })
        }
    }

    // ---- launch: exit reasons, then one pass over the queue ----

    private fun onLaunch() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
        if (key.isEmpty()) return
        if (Build.VERSION.SDK_INT >= 30) safely { scanExitReasons() }
        // A live probe that already failed this launch means the server or network is down: wait.
        if (!holdUntilNextLaunch) holdUntilNextLaunch = !flushQueue()
    }

    @RequiresApi(30)
    private fun scanExitReasons() {
        val am = appContext.getSystemService(ActivityManager::class.java) ?: return
        val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val since = prefs.getLong(PREF_LAST_EXIT_MS, System.currentTimeMillis() - FIRST_RUN_LOOKBACK_MS)
        var newest = since
        val records = ArrayList<String>()
        for (info in am.getHistoricalProcessExitReasons(appContext.packageName, 0, 0).sortedBy { it.timestamp }) {
            if (info.timestamp <= since) continue
            newest = maxOf(newest, info.timestamp)
            val (event, fields) = when (info.reason) {
                ApplicationExitInfo.REASON_CRASH_NATIVE -> "native-crash" to mapOf<String, Any>("status" to info.status.toLong())
                ApplicationExitInfo.REASON_ANR -> "anr" to emptyMap<String, Any>()
                ApplicationExitInfo.REASON_LOW_MEMORY ->
                    if (AppHealthPayload.isUserFacingLowMemoryKill(info.importance)) {
                        "low-memory-kill" to emptyMap<String, Any>()
                    } else {
                        continue
                    }
                else -> continue
            }
            AppHealthPayload.body(
                UUID.randomUUID().toString(), BuildConfig.VERSION_NAME, event, info.timestamp / 1000, fields,
            )?.let(records::add)
        }
        enqueue(records)
        if (newest != since || !prefs.contains(PREF_LAST_EXIT_MS)) {
            prefs.edit().putLong(PREF_LAST_EXIT_MS, newest).commit()
        }
    }

    /** Sends the queue oldest first; stops at the first 429/network error. False when it stopped. */
    private fun flushQueue(): Boolean {
        val snapshot = synchronized(lock) { readQueue() }
        if (snapshot.isEmpty()) return true
        val done = HashSet<String>()
        var ok = true
        for (record in snapshot) {
            val code = post(record)
            when (AppHealthPayload.outcome(code)) {
                AppHealthPayload.Outcome.SENT -> done += record
                AppHealthPayload.Outcome.DROP -> {
                    done += record
                    Log.w(TAG, "ingest rejected a record: HTTP $code")
                }
                AppHealthPayload.Outcome.KEEP -> {
                    ok = false
                    break
                }
            }
        }
        if (done.isNotEmpty()) {
            synchronized(lock) { writeQueue(readQueue().filterNot { it in done }) }
        }
        return ok
    }

    /** A probe seen while running: one send now; on 429/network error it waits in the queue for the next launch. */
    private fun report(event: String, fields: Map<String, Any>) {
        if (key.isEmpty()) return
        val at = nowSeconds()
        try {
            executor.execute {
                safely {
                    val body = AppHealthPayload.body(
                        UUID.randomUUID().toString(), BuildConfig.VERSION_NAME, event, at, fields,
                    ) ?: return@safely
                    if (holdUntilNextLaunch) {
                        enqueue(listOf(body))
                        return@safely
                    }
                    val code = post(body)
                    when (AppHealthPayload.outcome(code)) {
                        AppHealthPayload.Outcome.SENT -> Unit
                        AppHealthPayload.Outcome.DROP -> Log.w(TAG, "ingest rejected a record: HTTP $code")
                        AppHealthPayload.Outcome.KEEP -> {
                            holdUntilNextLaunch = true
                            enqueue(listOf(body))
                        }
                    }
                }
            }
        } catch (_: Throwable) {
        }
    }

    /** HTTP status, or -1 on a network error. Never logs the key. */
    private fun post(body: String): Int {
        val key = key
        if (key.isEmpty()) return -1
        var conn: HttpsURLConnection? = null
        return try {
            val bytes = body.toByteArray(Charsets.UTF_8)
            // Keep Android's default certificate and hostname verification for the bearer.
            conn = (URL(INGEST_URL).openConnection() as HttpsURLConnection).apply {
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                requestMethod = "POST"
                doOutput = true
                useCaches = false
                instanceFollowRedirects = false
                setRequestProperty("Authorization", "Bearer $key")
                setRequestProperty("Content-Type", "application/json")
                setFixedLengthStreamingMode(bytes.size)
            }
            conn.outputStream.use { it.write(bytes) }
            conn.responseCode
        } catch (_: Exception) {
            -1
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Throwable) {
            }
        }
    }

    // ---- frames: slow-start (first frame) and slow-frames (per 10 min of foreground) ----

    private fun foregroundMs(): Long =
        foregroundAccumMs + if (resumedAtUptime >= 0) SystemClock.uptimeMillis() - resumedAtUptime else 0L

    private fun onFrame(totalDurationNs: Long) {
        if (!firstFrameSeen) {
            firstFrameSeen = true
            val ms = SystemClock.elapsedRealtime() - processStartElapsed
            if (coldLaunch && ms >= AppHealthPayload.SLOW_START_MS) report("slow-start", mapOf("ms" to ms))
        }
        slowFrames.onFrame(totalDurationNs)
        slowFrames.check(foregroundMs(), backgrounding = false)?.let(::reportSlowFrames)
    }

    private fun reportSlowFrames(counts: LongArray) {
        report("slow-frames", mapOf("frames" to counts[0], "slow" to counts[1]))
    }

    private val lifecycle = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
            if (firstActivitySeen) return
            firstActivitySeen = true
            // A process started for a service or broadcast is not a launch the user waited on.
            if (SystemClock.elapsedRealtime() - installElapsed > COLD_LAUNCH_GAP_MS) coldLaunch = false
        }

        override fun onActivityResumed(activity: Activity) {
            try {
                activity.window.addOnFrameMetricsAvailableListener(frameListener, frameHandler)
                frameHandler.post {
                    if (resumedCount++ == 0) resumedAtUptime = SystemClock.uptimeMillis()
                }
            } catch (_: Throwable) {
            }
        }

        override fun onActivityPaused(activity: Activity) {
            try {
                activity.window.removeOnFrameMetricsAvailableListener(frameListener)
            } catch (_: Throwable) {
            }
            try {
                frameHandler.post {
                    if (resumedCount > 0 && --resumedCount == 0 && resumedAtUptime >= 0) {
                        foregroundAccumMs += SystemClock.uptimeMillis() - resumedAtUptime
                        resumedAtUptime = -1
                        slowFrames.check(foregroundAccumMs, backgrounding = true)?.let(::reportSlowFrames)
                    }
                }
            } catch (_: Throwable) {
            }
        }

        override fun onActivityStarted(activity: Activity) = Unit
        override fun onActivityStopped(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
        override fun onActivityDestroyed(activity: Activity) = Unit
    }
}
