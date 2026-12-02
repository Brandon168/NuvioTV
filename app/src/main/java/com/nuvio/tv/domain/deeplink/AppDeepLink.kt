package com.nuvio.tv.domain.deeplink

sealed interface AppDeepLink {
    data class Meta(
        val type: String,
        val id: String
    ) : AppDeepLink

    /**
     * Open a title and start it the way its Play button would (resume point or next-up episode),
     * optionally on a given profile (name or 1-based position) instead of asking "Who's watching?".
     */
    data class Play(
        val type: String,
        val id: String,
        val profile: String? = null
    ) : AppDeepLink

    data class AddonInstall(
        val manifestUrl: String
    ) : AppDeepLink

    data class Party(
        val code: String
    ) : AppDeepLink
}
