package com.chasingmanga.android

import java.net.URI

/** Retain old records for offline attribution, but never offer retired built-ins online. */
object BuiltinSourcePolicy {
    private val retiredURLs = mapOf(
        "00000000-0000-0000-0000-000000000100" to "https://www.manhuazhan.com/",
        "00000000-0000-0000-0000-000000000110" to "https://www.fengchemh.com/",
        "00000000-0000-0000-0000-000000000111" to "https://www.77hh.net/",
        "00000000-0000-0000-0000-000000000113" to "https://www.gugu5.com/",
    )

    fun isRetired(source: MangaSource): Boolean {
        if (source.custom) return false
        val original = retiredURLs[source.id] ?: return false
        return runCatching {
            val value = URI(source.baseUrl).normalize()
            val expected = URI(original)
            value.scheme.equals(expected.scheme, ignoreCase = true) &&
                value.host.equals(expected.host, ignoreCase = true) &&
                value.port == expected.port && value.userInfo == null &&
                value.rawQuery == null && value.rawFragment == null &&
                value.path.orEmpty().trimEnd('/') == ""
        }.getOrDefault(false)
    }

    fun migrate(sources: List<MangaSource>): List<MangaSource> =
        sources.map { if (isRetired(it)) it.copy(enabled = false) else it }
}
