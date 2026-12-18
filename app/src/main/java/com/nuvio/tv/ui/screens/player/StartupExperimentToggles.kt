package com.nuvio.tv.ui.screens.player

import android.annotation.SuppressLint
import android.util.Log

/**
 * Family A/B switches for the startup work, read from system properties on every use so one APK
 * can be measured both ways: `adb shell setprop debug.nuvio.warm 0` turns the warm player off,
 * `debug.nuvio.cues 0` the video-only Cues rewrite, `debug.nuvio.ksync 0` the keyframe resume,
 * `debug.nuvio.prep 0` serving prepare's reads from the preloaded bytes.
 * Absent, empty or anything but "0" means on.
 */
internal object StartupExperimentToggles {
    const val PROP_WARM = "debug.nuvio.warm"
    const val PROP_CUES = "debug.nuvio.cues"
    const val PROP_KSYNC = "debug.nuvio.ksync"
    /** Serve prepare's reads (head tail, first cluster, Cues) from preloaded memory. */
    const val PROP_PREP = "debug.nuvio.prep"

    data class Values(val warm: Boolean, val cues: Boolean, val ksync: Boolean, val prep: Boolean) {
        override fun toString(): String =
            "warm=${if (warm) 1 else 0} cues=${if (cues) 1 else 0} ksync=${if (ksync) 1 else 0} " +
                "prep=${if (prep) 1 else 0}"
    }

    val warm: Boolean get() = isOn(PROP_WARM)
    val cues: Boolean get() = isOn(PROP_CUES)
    val ksync: Boolean get() = isOn(PROP_KSYNC)
    val prep: Boolean get() = isOn(PROP_PREP)

    fun read(): Values = Values(warm = warm, cues = cues, ksync = ksync, prep = prep)

    fun isOn(prop: String): Boolean = parse(systemProperty(prop))

    /** Absent, empty or anything but "0" is on. */
    fun parse(value: String?): Boolean = value?.trim() != "0"

    @Volatile private var reflectionFailed = false
    @Volatile private var systemPropertiesGet: java.lang.reflect.Method? = null

    @SuppressLint("PrivateApi")
    private fun systemProperty(prop: String): String? {
        if (!reflectionFailed) {
            try {
                val get = systemPropertiesGet ?: Class.forName("android.os.SystemProperties")
                    .getMethod("get", String::class.java, String::class.java)
                    .also { systemPropertiesGet = it }
                return get.invoke(null, prop, "") as String
            } catch (e: Throwable) {
                reflectionFailed = true
                Log.w("StartupTrace", "SystemProperties unavailable (${e.javaClass.simpleName}); using getprop")
            }
        }
        return try {
            val process = ProcessBuilder("getprop", prop).redirectErrorStream(true).start()
            try {
                process.inputStream.bufferedReader().use { it.readText() }.also { process.waitFor() }
            } finally {
                process.destroy()
            }
        } catch (_: Exception) {
            null
        }
    }
}
