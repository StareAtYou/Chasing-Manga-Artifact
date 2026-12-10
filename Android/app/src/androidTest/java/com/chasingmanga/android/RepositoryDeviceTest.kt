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
