package com.chasingmanga.android

import android.content.Context
import android.content.ContextWrapper
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.UUID

class RepositoryDeviceTest {
    private class IsolatedContext(base: Context) : ContextWrapper(base) {
        private val directory = File(base.cacheDir, "repository-test-${UUID.randomUUID()}").apply { mkdirs() }
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = File(directory, "files").apply { mkdirs() }
        override fun getCacheDir(): File = File(directory, "cache").apply { mkdirs() }
    }

    @Test
    fun retiredSourceUpgradePreservesLibraryAndOfflineContent() = runBlocking {
        val context = IsolatedContext(InstrumentationRegistry.getInstrumentation().targetContext)
        val library = File(context.filesDir, "library").apply { mkdirs() }
        val sourceID = "00000000-0000-0000-0000-000000000111"
        val workURL = "https://www.77hh.net/comic-42.html"
        val workKey = "$sourceID|$workURL"
        File(library, "library.json").writeText("""
            {"sources":[{"id":"$sourceID","name":"保留的原来源名","baseUrl":"https://www.77hh.net/","kind":"77-mccms","enabled":true}],
             "shelf":[{"id":"book","title":"离线漫画","works":[{"sourceId":"$sourceID","url":"$workURL","title":"离线漫画"}],"preferredKey":"$workKey"}],
             "history":[{"workKey":"$workKey","chapterUrl":"chapter","chapterTitle":"第一话","page":3,"offset":0.25}],
             "chapters":{"$workKey":[{"workKey":"$workKey","url":"chapter","title":"第一话","ordinal":0}]},
             "downloads":[{"id":"download","work":{"sourceId":"$sourceID","url":"$workURL","title":"离线漫画"},"chapter":{"workKey":"$workKey","url":"chapter","title":"第一话","ordinal":0},"state":"queued"}]}
        """.trimIndent())
        val offlineFile = File(library, "offline/download/preserved.image")
        offlineFile.parentFile!!.mkdirs(); offlineFile.writeBytes(byteArrayOf(1, 2, 3))
        val repository = MangaRepository(context, SourceEngine(context)); repository.awaitReady()
        val tombstone = repository.sources.value.single { it.id == sourceID }
        assertFalse(tombstone.enabled)
        assertTrue(BuiltinSourcePolicy.isRetired(tombstone))
        assertEquals("保留的原来源名", tombstone.name)
        assertEquals(workKey, repository.shelf.value.single().preferredKey)
        assertEquals(3, repository.history.value.single().page)
        assertEquals(1, repository.cachedChapters(repository.shelf.value.single().works.single()).size)
        assertEquals("paused", repository.downloads.value.single().state)
        assertArrayEquals(byteArrayOf(1, 2, 3), offlineFile.readBytes())
        val reloaded = MangaRepository(context, SourceEngine(context)); reloaded.awaitReady()
        assertFalse(reloaded.sources.value.single { it.id == sourceID }.enabled)
        assertEquals(repository.shelf.value, reloaded.shelf.value)
        assertEquals(repository.history.value, reloaded.history.value)
        assertArrayEquals(byteArrayOf(1, 2, 3), offlineFile.readBytes())
    }

    @Test
    fun libraryAssociationsProgressAndSettingsSurviveReload() = runBlocking {
        val context = IsolatedContext(InstrumentationRegistry.getInstrumentation().targetContext)
        val repository = MangaRepository(context, SourceEngine(context))
        repository.awaitReady()
        val source = MangaSource("test", "测试来源", "https://example.test/", "generic", custom = true)
        repository.saveSource(source)
        val work = MangaWork("test", "https://example.test/work/one", "测试漫画")
        val alternate = MangaWork("test", "https://example.test/work/two", "测试漫画别名")
        val shelf = repository.addToShelf(work)
        repository.associate(shelf.id, alternate)
        repository.prefer(shelf.id, alternate.key)
        repository.saveProgress(ReadingProgress(alternate.key, "https://example.test/chapter/2", "第二话", 3, 0.25f))
        repository.setTheme("dark")
        repository.setPreferences(ReaderPreferences("paged", true, "dark"))

        val reloaded = MangaRepository(context, SourceEngine(context))
        reloaded.awaitReady()
        assertEquals(2, reloaded.shelf.value.single().works.size)
        assertEquals(alternate.key, reloaded.shelf.value.single().preferredKey)
        assertEquals(3, reloaded.history.value.single().page)
        assertEquals("dark", reloaded.theme.value)
        assertTrue(reloaded.preferences.value.rtl)
        assertTrue(reloaded.sources.value.any { it.id == "test" })
        reloaded.removeFromShelf(shelf.id)
        assertTrue(reloaded.shelf.value.isEmpty())
        assertEquals(1, reloaded.history.value.size)
    }
}
