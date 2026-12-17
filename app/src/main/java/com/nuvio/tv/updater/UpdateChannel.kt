package com.nuvio.tv.updater

enum class UpdateChannel(val storedValue: String) {
    STABLE("stable"),
    BETA("beta");

    companion object {
        fun fromStoredValue(value: String?): UpdateChannel? = entries.firstOrNull {
            it.storedValue.equals(value, ignoreCase = true)
        }

        fun defaultForVersion(versionName: String): UpdateChannel =
            if (VersionUtils.isPrerelease(versionName)) BETA else STABLE

        /**
         * Follow the installed build's track (BETA for prerelease builds, STABLE for stable
         * builds) unless the user explicitly picked a channel in Settings. That lets TVs upgraded
         * from a stable family build onto a prerelease build auto-track subsequent betas and then
         * settle back onto STABLE once the matching stable release installs.
         */
        fun resolve(
            stored: UpdateChannel?,
            manual: Boolean,
            versionName: String
        ): UpdateChannel = if (manual && stored != null) stored else defaultForVersion(versionName)
    }
}
