package ceui.lisa.helper

import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 用户手写正则的编译容错（[SafePattern]）。
 *
 * 守的是「一条手误的半截正则让整个列表炸成错误态」这个坑：编译失败必须返回 null 而不是抛，
 * 而且同一条坏串只编译一次、只报一次。
 */
class SafePatternTest {

    @Test
    fun `broken regex returns null instead of throwing`() {
        assertNull(SafePattern.of("罗小黑("))
        assertNull(SafePattern.of("["))
        assertNull(SafePattern.of("a{2,1}"))
    }

    @Test
    fun `blank rule never compiles to anything`() {
        assertNull(SafePattern.of(null))
        assertNull(SafePattern.of(""))
    }

    @Test
    fun `broken regex is compiled only once`() {
        SafePattern.clearCache()
        val hits = AtomicInteger()
        repeat(5) {
            assertNull(SafePattern.of("没写完的[", { hits.incrementAndGet() }))
        }
        assertEquals("同一条坏串只该报一次日志", 1, hits.get())
    }

    @Test
    fun `valid regex matches like compiling the same source does`() {
        val pattern = SafePattern.of("users入り")!!
        assertTrue(pattern.matcher("*#原神5000users入り,").find())
        assertFalse(pattern.matcher("*#原神,").find())
    }

    @Test
    fun `compiled regex is cached and reused`() {
        SafePattern.clearCache()
        assertSame(SafePattern.of("原神"), SafePattern.of("原神"))
    }
}
