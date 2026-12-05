package com.nuvio.tv.core.diagnostics

/** Which ingest key the reporter runs with. Pure logic, so it is unit-tested without a device. */
object AppHealthKey {
    enum class Action { STORE, CLEAR, REFUSE }

    // Result codes of the SET_APP_HEALTH_KEY broadcast, as `am broadcast` prints them ("result=N").
    // 0 is what am reports when no receiver ran (wrong package or component).
    const val RESULT_STORED = 1
    const val RESULT_CLEARED = 2
    const val RESULT_REFUSED = 3

    private val HEX64 = Regex("[0-9a-f]{64}")

    /** 64 lowercase hex stores, an empty value clears, anything else (missing included) is refused. */
    fun classify(raw: String?): Action = when {
        raw == null -> Action.REFUSE
        raw.isEmpty() -> Action.CLEAR
        HEX64.matches(raw) -> Action.STORE
        else -> Action.REFUSE
    }

    /** The build's key wins; else a valid stored one; else "" (reporter off). */
    fun choose(buildKey: String, storedKey: String?): String = when {
        buildKey.isNotEmpty() -> buildKey
        classify(storedKey) == Action.STORE -> storedKey!!
        else -> ""
    }
}
