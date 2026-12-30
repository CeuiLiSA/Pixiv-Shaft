package ceui.pixiv.imageloader

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ImageLoadTaskTest {

    private val mainDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(mainDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `registry reuses the same task for the same url`() {
        val url = "https://i.pximg.net/img-original/img/test-registry.jpg"
        ImageTaskRegistry.remove(url)
        try {
            val first = ImageLoaderV3.obtain(url, autoStart = false)
            val second = ImageLoaderV3.obtain(url, autoStart = false)

            assertSame(first, second)
        } finally {
            ImageTaskRegistry.remove(url)
        }
    }

    @Test
    fun `start is idempotent while fetch is running`() = runTest {
        val release = CompletableDeferred<File>()
        var calls = 0
        val task = ImageLoadTask(
            request = ImageRequest("https://i.pximg.net/img-original/img/running.jpg"),
            scope = this,
            fetcher = object : ImageFetcher {
                override suspend fun fetch(url: String, onProgress: (Int) -> Unit): File {
                    calls += 1
                    onProgress(12)
                    return release.await()
                }
            },
            elapsedRealtime = { 0L },
        )

        task.start()
        task.start()
        runCurrent()

        assertEquals(1, calls)
        assertEquals(ImageLoadState.Loading(12), task.state.value)

        val file = tempImageFile("running")
        release.complete(file)
        advanceUntilIdle()

        assertEquals(ImageLoadState.Success(file), task.state.value)
    }

    @Test
    fun `original pauses without consumers and gives the same transfer thirty seconds to resume`() = runTest {
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry.createUnsafe(this)
        }
        var attempts = 0
        var cancellations = 0
        lateinit var pause: ImageReadPause
        val task = ImageLoadTask(
            request = ImageRequest("https://i.pximg.net/img-original/img/pause.jpg", isOriginal = true),
            scope = this,
            fetcher = object : ImageFetcher {
                override suspend fun fetch(url: String, onProgress: (Int) -> Unit): File = error("Expected original fetch")

                override suspend fun fetchWithProgress(
                    url: String,
                    readPause: ImageReadPause?,
                    onProgress: (ImageFetcher.Progress) -> Unit,
                ): File {
                    pause = requireNotNull(readPause)
                    attempts++
                    try {
                        awaitCancellation()
                    } finally {
                        cancellations++
                    }
                }
            },
            elapsedRealtime = { 0L },
        )

        owner.lifecycle.currentState = Lifecycle.State.CREATED
        task.retainForView(owner)
        task.start()
        runCurrent()
        assertEquals(0, attempts)
        owner.lifecycle.currentState = Lifecycle.State.STARTED
        runCurrent()
        owner.lifecycle.currentState = Lifecycle.State.CREATED
        assertTrue(pause.isPaused)
        advanceTimeBy(29_999)
        assertEquals(0, cancellations)

        owner.lifecycle.currentState = Lifecycle.State.STARTED
        assertTrue(!pause.isPaused)
        runCurrent()
        assertEquals(1, attempts)

        owner.lifecycle.currentState = Lifecycle.State.DESTROYED
        advanceTimeBy(30_000)
        runCurrent()
        assertEquals(1, cancellations)
        assertEquals(ImageLoadState.Idle, task.state.value)
    }

    @Test
    fun `retry is required after error and then fetches again`() = runTest {
        val success = tempImageFile("retry")
        var calls = 0
        val task = ImageLoadTask(
            request = ImageRequest("https://i.pximg.net/img-original/img/retry.jpg"),
            scope = this,
            fetcher = object : ImageFetcher {
                override suspend fun fetch(url: String, onProgress: (Int) -> Unit): File {
                    calls += 1
                    if (calls == 1) throw IllegalStateException("boom")
                    return success
                }
            },
            elapsedRealtime = { 0L },
        )

        task.start()
        advanceUntilIdle()
        assertTrue(task.state.value is ImageLoadState.Error)

        task.start()
        advanceUntilIdle()
        assertEquals("plain start must not retry errors", 1, calls)

        task.retry()
        advanceUntilIdle()

        assertEquals(2, calls)
        assertEquals(ImageLoadState.Success(success), task.state.value)
    }

    @Test
    fun `awaitFile ignores stale success whose file was removed`() = runTest {
        val firstFile = tempImageFile("stale-first")
        val secondFile = tempImageFile("stale-second")
        val files = ArrayDeque(listOf(firstFile, secondFile))
        var calls = 0
        val task = ImageLoadTask(
            request = ImageRequest("https://i.pximg.net/img-original/img/stale.jpg"),
            scope = this,
            fetcher = object : ImageFetcher {
                override suspend fun fetch(url: String, onProgress: (Int) -> Unit): File {
                    calls += 1
                    return files.removeFirst()
                }
            },
            elapsedRealtime = { 0L },
        )

        assertEquals(firstFile, task.awaitFile())
        assertTrue(firstFile.delete())
        assertNull(task.currentFile)

        assertEquals(secondFile, task.awaitFile())
        assertEquals(2, calls)
        assertEquals(ImageLoadState.Success(secondFile), task.state.value)
    }

    @Test
    fun `empty fetched file becomes error instead of hanging awaitFile`() = runTest {
        val empty = File.createTempFile("imageloadtask-empty-", ".jpg").apply { deleteOnExit() }
        val task = ImageLoadTask(
            request = ImageRequest("https://i.pximg.net/img-original/img/empty.jpg"),
            scope = this,
            fetcher = object : ImageFetcher {
                override suspend fun fetch(url: String, onProgress: (Int) -> Unit): File = empty
            },
            elapsedRealtime = { 0L },
        )

        task.start()
        advanceUntilIdle()
        assertTrue(task.state.value is ImageLoadState.Error)
        assertNull(task.currentFile)

        val thrown = runCatching { task.awaitFile() }.exceptionOrNull()
        assertTrue(thrown is IOException)
    }

    @Test
    fun `late progress cannot overwrite success`() = runTest {
        val file = tempImageFile("late-progress")
        lateinit var progress: (Int) -> Unit
        val task = ImageLoadTask(
            request = ImageRequest("https://i.pximg.net/img-original/img/late-progress.jpg"),
            scope = this,
            fetcher = object : ImageFetcher {
                override suspend fun fetch(url: String, onProgress: (Int) -> Unit): File {
                    progress = onProgress
                    onProgress(30)
                    return file
                }
            },
            elapsedRealtime = { 0L },
        )

        task.start()
        advanceUntilIdle()
        assertEquals(ImageLoadState.Success(file), task.state.value)

        progress(80)

        assertEquals(ImageLoadState.Success(file), task.state.value)
    }

    /** 断流（读超时）静默重试一次：不落 Error，进度从 0 重走，第二次拿到文件即 Success。 */
    @Test
    fun `stall retry silently refetches once`() = runTest {
        val success = tempImageFile("stall-retry")
        var calls = 0
        val task = ImageLoadTask(
            request = ImageRequest("https://i.pximg.net/img-original/img/stall-retry.jpg"),
            scope = this,
            fetcher = object : ImageFetcher {
                override suspend fun fetch(url: String, onProgress: (Int) -> Unit): File {
                    calls += 1
                    onProgress(40)
                    if (calls == 1) throw SocketTimeoutException("timeout")
                    return success
                }
            },
            elapsedRealtime = { 0L },
            shouldRetryStall = { true },
        )

        task.start()
        advanceUntilIdle()

        assertEquals(2, calls)
        assertEquals(ImageLoadState.Success(success), task.state.value)
    }

    /** 额度只有一次：连着两次断流，第二次必须如实落 Error，不能无限重下。 */
    @Test
    fun `stall retry budget is spent after one attempt`() = runTest {
        var calls = 0
        val task = ImageLoadTask(
            request = ImageRequest("https://i.pximg.net/img-original/img/stall-twice.jpg"),
            scope = this,
            fetcher = object : ImageFetcher {
                override suspend fun fetch(url: String, onProgress: (Int) -> Unit): File {
                    calls += 1
                    throw SocketTimeoutException("timeout")
                }
            },
            elapsedRealtime = { 0L },
            shouldRetryStall = { true },
        )

        task.start()
        advanceUntilIdle()

        assertEquals("one silent retry only", 2, calls)
        assertTrue(task.state.value is ImageLoadState.Error)
    }

    /** 判定说不重试（读超时之外的错，或开关没开）时，一次都不能多下。 */
    @Test
    fun `non-stall errors are not silently retried`() = runTest {
        var calls = 0
        val task = ImageLoadTask(
            request = ImageRequest("https://i.pximg.net/img-original/img/no-stall-retry.jpg"),
            scope = this,
            fetcher = object : ImageFetcher {
                override suspend fun fetch(url: String, onProgress: (Int) -> Unit): File {
                    calls += 1
                    throw IllegalStateException("boom")
                }
            },
            elapsedRealtime = { 0L },
            shouldRetryStall = { false },
        )

        task.start()
        advanceUntilIdle()

        assertEquals(1, calls)
        assertTrue(task.state.value is ImageLoadState.Error)
    }

    @Test
    fun `prefetch skips errored task and pauses unviewed original when cancelled`() = runTest {
        var errorCalls = 0
        val errored = ImageLoadTask(
            request = ImageRequest("https://i.pximg.net/img-original/img/prefetch-error.jpg", isOriginal = true),
            scope = this,
            fetcher = object : ImageFetcher {
                override suspend fun fetch(url: String, onProgress: (Int) -> Unit): File = error("unused")

                override suspend fun fetchWithProgress(
                    url: String,
                    readPause: ImageReadPause?,
                    onProgress: (ImageFetcher.Progress) -> Unit,
                ): File {
                    errorCalls++
                    throw IOException("HTTP 404 Not Found")
                }
            },
            elapsedRealtime = { 0L },
        )
        errored.start()
        advanceUntilIdle()
        assertEquals(1, errorCalls)
        assertNull("prefetch must not retry previously failed task", errored.prefetch())
        assertEquals(1, errorCalls)

        lateinit var pause: ImageReadPause
        val started = CompletableDeferred<Unit>()
        val original = ImageLoadTask(
            request = ImageRequest("https://i.pximg.net/img-original/img/prefetch-cancel.jpg", isOriginal = true),
            scope = this,
            fetcher = object : ImageFetcher {
                override suspend fun fetch(url: String, onProgress: (Int) -> Unit): File = error("unused")

                override suspend fun fetchWithProgress(
                    url: String,
                    readPause: ImageReadPause?,
                    onProgress: (ImageFetcher.Progress) -> Unit,
                ): File {
                    pause = requireNotNull(readPause)
                    started.complete(Unit)
                    awaitCancellation()
                }
            },
            elapsedRealtime = { 0L },
        )

        val job = launch { original.prefetch() }
        runCurrent()
        assertTrue(started.isCompleted)
        assertTrue(!pause.isPaused)

        job.cancel()
        runCurrent()
        assertTrue("cancelling prefetch with no view consumer must pause original transfer", pause.isPaused)

        advanceTimeBy(30_000L)
        runCurrent()
        assertEquals(ImageLoadState.Idle, original.state.value)
    }

    private fun tempImageFile(name: String): File = File.createTempFile("imageloadtask-$name-", ".jpg").apply {
        writeBytes(byteArrayOf(1, 2, 3))
        deleteOnExit()
    }
}
