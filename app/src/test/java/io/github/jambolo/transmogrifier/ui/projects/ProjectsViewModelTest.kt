package io.github.jambolo.transmogrifier.ui.projects

import io.github.jambolo.transmogrifier.llm.ProviderId
import io.github.jambolo.transmogrifier.project.FileProjectStore
import io.github.jambolo.transmogrifier.project.ProjectId
import io.github.jambolo.transmogrifier.settings.FakeSettingsRepository
import io.github.jambolo.transmogrifier.settings.Settings
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class ProjectsViewModelTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val store by lazy { FileProjectStore(temp.root) }

    @Before
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun tearDown() = Dispatchers.resetMain()

    private val siteZip: ByteArray = ByteArrayOutputStream().also { bytes ->
        ZipOutputStream(bytes).use { zip ->
            zip.putNextEntry(ZipEntry("index.html"))
            zip.write("<p>hi</p>".toByteArray())
            zip.closeEntry()
        }
    }.toByteArray()

    // The archive and store do real IO, so results are awaited off the test scheduler.
    private suspend fun <T> CompletableDeferred<T>.awaitIo(): T =
        withContext(Dispatchers.Default) { await() }

    @Test
    fun siteOnlyZipAsksForTheServiceWhenSeveralAreReady() = runTest {
        val settings = FakeSettingsRepository(
            Settings()
                .withKeyHint("anthropic", "sk-ant-a")
                .withKeyHint("gemini", "AIza-g")
        )
        val viewModel = ProjectsViewModel(store, settings)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.settings.collect {}
        }

        val waiting = CompletableDeferred<Unit>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.pendingServiceChoice.collect { if (it != null) waiting.complete(Unit) }
        }
        viewModel.import({ ByteArrayInputStream(siteZip) }, { "Tips" }) {}
        waiting.awaitIo()
        assertEquals("Tips", viewModel.pendingServiceChoice.value!!.name)
        assertEquals(emptyList<Any>(), store.projects().first())

        val gemini = settings.settings.first().connection("gemini")!!
        val imported = CompletableDeferred<ProjectId>()
        viewModel.confirmService(gemini, "gemini-3.8-flash") { imported.complete(it) }
        val id = imported.awaitIo()

        assertNull(viewModel.pendingServiceChoice.value)
        val project = store.project(id).first()!!
        assertEquals(ProviderId.GEMINI to "gemini-3.8-flash", project.provider to project.model)
        // The next new app starts with the service chosen here.
        assertEquals("gemini", settings.settings.first().newAppConnection.id)
    }

    @Test
    fun siteOnlyZipUsesTheOnlyReadyService() = runTest {
        val settings = FakeSettingsRepository(Settings().withKeyHint("openai", "sk-o"))
        val viewModel = ProjectsViewModel(store, settings)
        val imported = CompletableDeferred<ProjectId>()
        viewModel.import({ ByteArrayInputStream(siteZip) }, { "Tips" }) { imported.complete(it) }
        val id = imported.awaitIo()

        assertNull(viewModel.pendingServiceChoice.value)
        val project = store.project(id).first()!!
        assertEquals(ProviderId.OPENAI to "gpt-6.1-sol", project.provider to project.model)
    }
}
