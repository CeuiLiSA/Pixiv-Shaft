package ceui.pixiv.download

import ceui.pixiv.download.backend.StorageBackend
import ceui.pixiv.download.config.BucketConfig
import ceui.pixiv.download.config.BucketDefaults
import ceui.pixiv.download.config.DownloadConfig
import ceui.pixiv.download.config.OverwritePolicy
import ceui.pixiv.download.config.StorageChoice
import ceui.pixiv.download.model.Author
import ceui.pixiv.download.model.Bucket
import ceui.pixiv.download.model.DownloadItem
import ceui.pixiv.download.model.ItemMeta
import ceui.pixiv.download.model.RelativePath
import ceui.pixiv.download.sanitize.FsSanitizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class DownloadsFacadeTest {

    private val meta = ItemMeta(
        id = 1L,
        title = "a",
        author = Author(2L, "b"),
        createdAt = Instant.parse("2024-01-01T00:00:00Z"),
        totalPages = 1,
    )

    private val item = DownloadItem(
        bucket = Bucket.Illust,
        ext = "png",
        mime = "image/png",
        sourceUrl = "",
        meta = meta,
    )

    private val storageKey = StorageChoice.MediaStore(StorageChoice.MediaStore.Collection.Images)

    private fun configWith(
        template: String = "d/{title} {id}.{ext}",
        overwrite: OverwritePolicy = OverwritePolicy.Rename,
    ) = DownloadConfig(
        defaults = BucketDefaults(template = template, storage = storageKey, overwrite = overwrite),
    )

    /**
     * Unit-test backend that records calls without producing a real WriteHandle.
     * [open] throws — tests that exercise the open path should use an androidTest
     * or a Robolectric environment where `android.net.Uri` is real.
     */
    private class FakeBackend(private val existing: MutableSet<String> = mutableSetOf()) : StorageBackend {
        val deleted = mutableListOf<RelativePath>()
        var existsCalls = 0
        var skipProbeCalls = 0
        override fun open(relPath: RelativePath, mime: String): StorageBackend.WriteHandle =
            error("FakeBackend.open not supported in pure unit tests — see kdoc")
        override fun exists(relPath: RelativePath): Boolean {
            existsCalls++
            return relPath.joinTo() in existing
        }
        override fun skipIfExists(relPath: RelativePath, mime: String): Boolean {
            skipProbeCalls++
            return exists(relPath)
        }
        override fun delete(relPath: RelativePath): Boolean {
            deleted += relPath
            return existing.remove(relPath.joinTo())
        }
        fun seed(path: String) { existing += path }
    }

    @Test fun `plan renders sanitized path`() {
        val dirtyItem = item.copy(meta = meta.copy(title = "a/../b:c"))
        val facade = Downloads(configWith(), { FakeBackend() })
        val plan = facade.plan(dirtyItem)
        assertEquals(listOf("d", "a_.._b_c 1.png"), plan.path.segments)
    }

    @Test fun `derived image keeps custom illust path and suffixes the rendered filename`() {
        val facade = Downloads(
            configWith(template = "Custom/{author}/{id}_{title}.{ext}"),
            { FakeBackend() },
        )
        val poster = item.copy(ext = "jpg", mime = "image/jpeg")
        val plan = facade.planDerived(poster, "_share")
        assertEquals(listOf("Custom", "b", "1_a_share.jpg"), plan.path.segments)
    }

    @Test fun `derived suffix survives filename byte cap and cannot collapse onto original`() {
        val facade = Downloads(
            configWith(template = "Custom/{title}.{ext}", overwrite = OverwritePolicy.Replace),
            { FakeBackend() },
        )
        val longTitleItem = item.copy(
            ext = "jpg",
            mime = "image/jpeg",
            meta = meta.copy(title = "x".repeat(260)),
        )
        val original = facade.plan(longTitleItem).path.filename
        val derived = facade.planDerived(longTitleItem, "_share").path.filename

        assertTrue(derived.endsWith("_share.jpg"))
        assertTrue(derived.toByteArray(Charsets.UTF_8).size <= FsSanitizer.MAX_SEGMENT_BYTES)
        assertTrue(derived != original)
    }

    @Test fun `rename policy picks next free name`() {
        val backend = FakeBackend()
        backend.seed("d/a 1.png")
        backend.seed("d/a 1 (1).png")
        val facade = Downloads(configWith(overwrite = OverwritePolicy.Rename), { backend })
        val plan = facade.plan(item)
        assertEquals(listOf("d", "a 1 (2).png"), plan.path.segments)
    }

    @Test fun `replace policy does not delete during plan — deferred to backend replace`() {
        val backend = FakeBackend()
        backend.seed("d/a 1.png")
        val facade = Downloads(configWith(overwrite = OverwritePolicy.Replace), { backend })
        val plan = facade.plan(item)
        assertEquals(listOf("d", "a 1.png"), plan.path.segments)
        assertFalse("plan should not skip for Replace", plan.skip)
        assertTrue("nothing deleted during plan", backend.deleted.isEmpty())
    }

    /**
     * `openRaw(overwrite = Replace)` 必须真的走 backend.replace()，不能因为用户的全局
     * 覆盖策略不是 Replace 就退回 open() —— 那样同名文件会被后端自动改名成 "xxx (1)"，
     * 「强制覆盖」失效（文件日志就是靠这个参数保证每次写的是模板指定的那个名字）。
     *
     * 判据用 deleted：默认的 replace() 实现是 exists → delete → open，而直接 open() 不删。
     * FakeBackend.open 照例抛错（纯 JVM 测试造不出 android.net.Uri），所以只断言到 delete 为止。
     */
    @Test fun `openRaw honours the explicit overwrite argument over the configured policy`() {
        val backend = FakeBackend()
        backend.seed("d/x.txt")
        val facade = Downloads(configWith(overwrite = OverwritePolicy.Rename), { backend })
        runCatching {
            facade.openRaw(
                Bucket.Novel,
                RelativePath.parse("d/x.txt"),
                "text/plain",
                OverwritePolicy.Replace,
            )
        }
        assertEquals(listOf(listOf("d", "x.txt")), backend.deleted.map { it.segments })
    }

    @Test fun `skip policy marks plan and returns untouched path when file exists`() {
        val backend = FakeBackend()
        backend.seed("d/a 1.png")
        val facade = Downloads(configWith(overwrite = OverwritePolicy.Skip), { backend })
        val plan = facade.plan(item)
        assertEquals(listOf("d", "a 1.png"), plan.path.segments)
        assertTrue("skip detected", plan.skip)
        assertTrue("nothing deleted on skip", backend.deleted.isEmpty())
    }

    @Test fun `skip policy allows write when file does not exist`() {
        val backend = FakeBackend()
        val facade = Downloads(configWith(overwrite = OverwritePolicy.Skip), { backend })
        val plan = facade.plan(item)
        assertFalse("should not skip", plan.skip)
    }

    @Test fun `resolvePath never touches the backend even under Skip policy`() {
        // 名字计算路径（DownloadItem 构造函数、scanLocalDownloads）在主线程高频调用，
        // 绝不能触发 Skip 的 createFile 碰撞探测或任何后端 IO。
        val facade = Downloads(configWith(overwrite = OverwritePolicy.Skip)) {
            error("resolvePath must not resolve a backend")
        }
        assertEquals(listOf("d", "a 1.png"), facade.resolvePath(item).segments)
    }

    @Test fun `unrecorded pages are only looked up when the path distinguishes work and page`() {
        val multiPage = item.copy(meta = meta.copy(id = 123L, page = 0, totalPages = 2))
        for (template in listOf("{title}_{page}.{ext}", "{id}.{ext}", "{id}{page}.{ext}", "{title}_{id}_{page}.{ext}")) {
            val candidate = if (template.startsWith("{title}_{id}")) {
                multiPage.copy(meta = multiPage.meta.copy(title = "x".repeat(260)))
            } else {
                multiPage
            }
            val facade = Downloads(configWith(template)) {
                error("Ambiguous path must not reach the storage backend: $template")
            }
            assertNull(facade.findUnrecordedIllustPage(candidate))
        }
    }

    @Test fun `skip decision in plan goes through skipIfExists so SAF can probe cheaply`() {
        val backend = FakeBackend()
        backend.seed("d/a 1.png")
        val facade = Downloads(configWith(overwrite = OverwritePolicy.Skip), { backend })
        assertTrue(facade.plan(item).skip)
        assertEquals(1, backend.skipProbeCalls)
    }

    @Test fun `existsAt probes existence without createFile-style side effects`() {
        val backend = FakeBackend()
        backend.seed("d/a 1.png")
        val facade = Downloads(configWith(overwrite = OverwritePolicy.Skip), { backend })
        assertTrue(facade.existsAt(item))
        assertEquals(1, backend.existsCalls)
        assertEquals("existsAt must not use the Skip probe", 0, backend.skipProbeCalls)
    }

    @Test fun `open returns null when plan is skip`() {
        val backend = FakeBackend()
        backend.seed("d/a 1.png")
        val facade = Downloads(configWith(overwrite = OverwritePolicy.Skip), { backend })
        assertEquals(null, facade.open(item))
    }

    @Test fun `per bucket override takes effect via facade`() {
        val cfg = configWith().withBucket(
            Bucket.Novel,
            BucketConfig(template = "novels/{id}.txt"),
        )
        val novelItem = item.copy(bucket = Bucket.Novel, ext = "txt", mime = "text/plain")
        val facade = Downloads(cfg, { FakeBackend() })
        val plan = facade.plan(novelItem)
        assertEquals(listOf("novels", "1.txt"), plan.path.segments)
    }

    @Test fun `TempCache bypasses user config and always uses AppCache`() {
        val userBackend = FakeBackend()
        val cacheBackend = FakeBackend()
        val facade = Downloads(configWith()) { choice ->
            if (choice == StorageChoice.AppCache) cacheBackend else userBackend
        }
        val tmp = item.copy(bucket = Bucket.TempCache, ext = "zip", mime = "application/zip")
        val plan = facade.plan(tmp)
        // The facade should have resolved TempCache to the AppCache backend —
        // we check identity rather than calling open() (which would need Android).
        assertTrue("temp plan uses cache backend", plan.backend === cacheBackend)
    }

    @Test fun `plan for TempCache throws via DownloadConfig directly`() {
        // TempCache must go through Downloads, not DownloadConfig.resolve.
        val cfg = configWith()
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            cfg.resolve(Bucket.TempCache)
        }
    }

    @Test fun `plan, resolvePath and existsAt each read the config provider once`() {
        var configCalls = 0
        val config = configWith()
        val facade = Downloads(
            {
                configCalls++
                config
            },
            { FakeBackend() },
        )

        assertEquals(listOf("d", "a 1.png"), facade.resolvePath(item).segments)
        assertEquals(1, configCalls)

        configCalls = 0
        facade.plan(item)
        assertEquals(1, configCalls)

        configCalls = 0
        facade.existsAt(item)
        assertEquals(1, configCalls)
    }
}
