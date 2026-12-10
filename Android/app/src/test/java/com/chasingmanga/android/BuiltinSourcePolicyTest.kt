package com.chasingmanga.android

import org.junit.Assert.*
import org.junit.Test

class BuiltinSourcePolicyTest {
    private val retired = MangaSource("00000000-0000-0000-0000-000000000111", "77漫画", "https://www.77hh.net/", "77-mccms")

    @Test fun newInstallsExcludeRetiredSourcesWithoutRenumbering() {
        val sources = SourceEngine.builtinSources()
        assertEquals(listOf("101", "102", "103", "104", "105", "106", "107", "108", "109", "112"), sources.map { it.id.takeLast(3) })
        assertEquals("00000000-0000-0000-0000-000000000112", sources.first { it.kind == "haokan-mccms" }.id)
    }

    @Test fun allConfirmedRetiredBuiltinsBecomeInactiveTombstones() {
        val originals = listOf(
            "100" to "www.manhuazhan.com", "110" to "www.fengchemh.com",
            "111" to "www.77hh.net", "113" to "www.gugu5.com",
        ).map { (suffix, host) ->
            MangaSource("00000000-0000-0000-0000-000000000$suffix", host, "https://$host/", "fixture")
        }
        val archived = BuiltinSourcePolicy.migrate(originals)
        assertEquals(originals.map { it.id }, archived.map { it.id })
        assertEquals(originals.map { it.name }, archived.map { it.name })
        assertTrue(archived.all { !it.enabled && BuiltinSourcePolicy.isRetired(it) })
        assertEquals(archived, BuiltinSourcePolicy.migrate(archived))
    }

    @Test fun migrationRetainsMetadataAndNeverChangesCustomSources() {
        val custom = retired.copy(id = "custom", custom = true)
        val edited = retired.copy(baseUrl = "https://custom.test/")
        val migrated = BuiltinSourcePolicy.migrate(listOf(retired, custom, edited))
        assertEquals(retired.copy(enabled = false), migrated[0])
        assertEquals(custom, migrated[1])
        assertEquals(edited, migrated[2])
        assertEquals(migrated, BuiltinSourcePolicy.migrate(migrated))
    }

    @Test fun retirementRequiresExactOriginalBaseURL() {
        assertFalse(BuiltinSourcePolicy.isRetired(retired.copy(baseUrl = "https://www.77hh.net/user-library/")))
        assertFalse(BuiltinSourcePolicy.isRetired(retired.copy(custom = true)))
        assertTrue(BuiltinSourcePolicy.isRetired(retired.copy(baseUrl = "https://www.77hh.net")))
    }
}
