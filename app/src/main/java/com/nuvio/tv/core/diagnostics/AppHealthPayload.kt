package com.nuvio.tv.core.diagnostics

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Pure pieces of the app-health reporter (sevd's ingest contract): the JSON body for one probe and
 * the tag rules. No Android calls here, so it is unit-tested on the JVM.
 *
 * Privacy: only numbers and sanitized tags leave the device. Never an exception message, path, URL,
 * name or id of a person or thread.
 */
object AppHealthPayload {
    const val MAX_BODY_BYTES = 64 * 1024
    const val MAX_TAG_LENGTH = 40
    const val MAX_BUILD_LENGTH = 40
    const val OUR_PACKAGE = "com.nuvio.tv."

    private val EVENT_NAME = Regex("^[a-z][a-z0-9-]{1,40}$")
    private val TAG_DISALLOWED = Regex("[^a-z0-9._-]")
    private val BUILD_DISALLOWED = Regex("[^A-Za-z0-9._+-]")

    /** Lowercase, [a-z0-9._-] only (others become '-'), at most 40 chars; "unknown" when empty. */
    fun sanitizeTag(raw: String?): String {
        val tag = TAG_DISALLOWED.replace(raw.orEmpty().lowercase(), "-").take(MAX_TAG_LENGTH)
        return tag.ifEmpty { "unknown" }
    }

    /** versionName with only [A-Za-z0-9._+-] (others become '-'), at most 40 chars. */
    fun sanitizeBuild(versionName: String?): String {
        val build = BUILD_DISALLOWED.replace(versionName.orEmpty(), "-").take(MAX_BUILD_LENGTH)
        return build.ifEmpty { "unknown" }
    }

    fun isValidEvent(event: String): Boolean = EVENT_NAME.matches(event)

    /** exc tag: the throwable's simple class name, lowercased. */
    fun excTag(throwable: Throwable): String = sanitizeTag(throwable.javaClass.simpleName)

    /**
     * where tag: the top stack frame inside our package as simpleClass.method, lowercased, at most
     * 40 chars. "outside" when no frame is ours.
     */
    fun whereTag(stack: Array<StackTraceElement>): String {
        val frame = stack.firstOrNull { it.className.startsWith(OUR_PACKAGE) } ?: return "outside"
        val simpleClass = frame.className.substringAfterLast('.')
        return sanitizeTag("$simpleClass.${frame.methodName}")
    }

    /**
     * The JSON body for one probe, or null when the event name is invalid or the body would exceed
     * 64 KB. Field values: numbers are sent as numbers, anything else as a sanitized tag.
     */
    fun body(
        id: String,
        versionName: String?,
        event: String,
        atEpochSeconds: Long,
        fields: Map<String, Any> = emptyMap(),
    ): String? {
        if (!isValidEvent(event)) return null
        val probe = buildJsonObject {
            put("event", event)
            put("at", atEpochSeconds)
            fields.forEach { (key, value) ->
                if (key == "event" || key == "at") return@forEach
                when (value) {
                    is Int -> put(key, value.toLong())
                    is Long -> put(key, value)
                    else -> put(key, sanitizeTag(value.toString()))
                }
            }
        }
        val root = JsonObject(
            mapOf(
                "kind" to JsonPrimitive("web"),
                "id" to JsonPrimitive(id),
                "app" to buildJsonObject {
                    put("version", "tv-android")
                    put("build", sanitizeBuild(versionName))
                },
                "payload" to JsonObject(mapOf("probe" to probe)),
            )
        )
        val text = root.toString()
        return if (text.toByteArray(Charsets.UTF_8).size <= MAX_BODY_BYTES) text else null
    }

    const val MAX_QUEUE = 20

    /** The queue with [record] appended, keeping at most [MAX_QUEUE] records (oldest dropped). */
    fun appendCapped(queue: List<String>, record: String): List<String> =
        (queue + record).takeLast(MAX_QUEUE)

    const val CRASH_DEDUPE_SECONDS = 3600L

    /** One line "<exc>|<where> <epoch seconds>" remembering the last recorded crash. */
    fun crashMark(exc: String, where: String, atEpochSeconds: Long): String = "$exc|$where $atEpochSeconds"

    /**
     * False when [lastMark] is the same crash recorded less than an hour ago, so a crash loop queues
     * one record per hour, not one per launch.
     */
    fun shouldRecordCrash(lastMark: String?, exc: String, where: String, nowEpochSeconds: Long): Boolean {
        val parts = lastMark?.trim()?.split(' ') ?: return true
        if (parts.size != 2 || parts[0] != "$exc|$where") return true
        val lastAt = parts[1].toLongOrNull() ?: return true
        return nowEpochSeconds - lastAt !in 0 until CRASH_DEDUPE_SECONDS
    }

    const val SLOW_START_MS = 5_000L

    /** ActivityManager.RunningAppProcessInfo.IMPORTANCE_PERCEPTIBLE. */
    const val IMPORTANCE_PERCEPTIBLE = 230

    /**
     * REASON_LOW_MEMORY also fires for routine cleanup of idle and cached processes. Only a kill
     * while foreground, foreground service or perceptible (importance 1..230) is worth reporting;
     * background service (300), cached (400) and unknown (0) are skipped. Same rule as adbkeep 1.6
     * and tv-sidecar 1.2.
     */
    fun isUserFacingLowMemoryKill(importance: Int): Boolean = importance in 1..IMPORTANCE_PERCEPTIBLE

    enum class Outcome { SENT, DROP, KEEP }

    /** 204 stored; 400/401 dropped; 429, network error (code < 0) or anything else kept for the next launch. */
    fun outcome(httpCode: Int): Outcome = when (httpCode) {
        204 -> Outcome.SENT
        400, 401 -> Outcome.DROP
        else -> Outcome.KEEP
    }
}
