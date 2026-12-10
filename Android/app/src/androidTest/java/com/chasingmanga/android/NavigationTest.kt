package com.chasingmanga.android

import android.app.Application
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.core.app.ApplicationProvider
import com.chasingmanga.android.ui.MangaApp
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** Exercises real repository state and navigation without depending on live manga sites. */
class NavigationTest {
    @get:Rule val compose = createComposeRule()
    private lateinit var model: MangaViewModel
    private lateinit var originalSources: List<MangaSource>
    private val source =
        MangaSource("ui-test-source", "测试来源", "http://127.0.0.1/", "json-declared-v1", true, true)

    @Before
    fun setUp() {
        model = MangaViewModel(ApplicationProvider.getApplicationContext<Application>())
        runBlocking {
            model.repo.awaitReady()
            originalSources = model.repo.sources.value
            originalSources.forEach { model.repo.saveSource(it.copy(enabled = false)) }
            model.repo.saveSource(source)
        }
        compose.runOnUiThread {
            model.catalogs[source.id] =
                MangaCatalog(
                    listOf(MangaGenre("奇幻测试分类", source.baseUrl + "fantasy")),
                    listOf(
                        MangaSection(
                            "测试人气榜",
                            listOf(MangaWork(source.id, source.baseUrl + "book", "测试漫画")),
                        )
                    ),
                )
        }
        compose.setContent { MangaApp(model) }
    }

    @After
    fun tearDown() {
        runBlocking {
            model.repo.removeSource(source.id)
            originalSources.forEach { model.repo.saveSource(it) }
        }
    }

    @Test
    fun fourTabsAndCollapsedRecommendationGenres() {

        listOf("书架", "推荐", "发现", "更新").forEach {
            compose.onAllNodesWithText(it).onLast().assertExists()
        }
        compose.onAllNodesWithText("推荐").onLast().performClick()
        compose.onNodeWithText("发现下一部好漫画").assertIsDisplayed()

        compose.onNodeWithText("奇幻测试分类").assertDoesNotExist()
        compose.onNodeWithText("按分类发现").performClick()
        compose.onNodeWithText("奇幻测试分类").assertExists()
        compose.onNodeWithText("按分类发现").performClick()
        compose.onNodeWithText("奇幻测试分类").assertDoesNotExist()
    }

    @Test
    fun discoveryScopeSupportsAllSingleAndEmptyCustomSelection() {
        compose.onAllNodesWithText("发现").onLast().performClick()
        compose.onNodeWithText("全部漫画源").performClick()
        compose.onNodeWithText("测试来源").performClick()
        compose.onNodeWithText("测试来源").assertExists()
        compose.onNodeWithText("测试来源").performClick()
        compose.onNodeWithText("自定义多源…").performClick()
        compose.onNodeWithText("清空选择").performClick()
        compose.onNodeWithText("完成").performClick()
        compose.onNodeWithText("当前范围没有可搜索来源").assertIsDisplayed()
    }
}
