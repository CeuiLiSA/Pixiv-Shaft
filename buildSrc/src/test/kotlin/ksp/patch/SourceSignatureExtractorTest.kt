package ksp.patch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class SourceSignatureExtractorTest {

    @Test
    fun `comment and whitespace changes keep stripped and decl hashes identical`() {
        val a = """
            package foo.bar
            import baz.Qux
            class Sample {
                fun hello(x: Int): Int {
                    return x + 1
                }
            }
        """.trimIndent()
        val b = """
            // top comment
            package foo.bar
            /* block /* nested */ comment */
            import baz.Qux

            class Sample {
                fun hello(x: Int): Int { // inline
                    return x + 1
                }
            }
        """.trimIndent()
        val sigA = SourceSignatureExtractor.computeFromText(a, isKotlin = true)
        val sigB = SourceSignatureExtractor.computeFromText(b, isKotlin = true)
        assertEquals(sigA.strippedHash, sigB.strippedHash)
        assertEquals(sigA.declHash, sigB.declHash)
    }

    @Test
    fun `function body edit keeps declHash identical`() {
        val a = """
            package foo.bar
            class Sample(val y: Int) {
                fun hello(x: Int): Int {
                    return x + y
                }
            }
        """.trimIndent()
        val b = """
            package foo.bar
            class Sample(val y: Int) {
                fun hello(x: Int): Int {
                    val temp = x * 2
                    if (temp > 10) return temp
                    return temp + y
                }
            }
        """.trimIndent()
        val sigA = SourceSignatureExtractor.computeFromText(a, isKotlin = true)
        val sigB = SourceSignatureExtractor.computeFromText(b, isKotlin = true)
        assertNotEquals(sigA.strippedHash, sigB.strippedHash)
        assertEquals(sigA.declHash, sigB.declHash)
    }

    @Test
    fun `signature, annotation, class body, and expression body changes alter declHash`() {
        val base = """
            package foo.bar
            class Sample(val y: Int) {
                fun hello(x: Int): Int {
                    return x + y
                }
                fun expr(x: Int) = x + 1
            }
        """.trimIndent()
        val sigChanged = base.replace("x: Int", "x: Long")
        val propAdded = base.replace("val y: Int", "val y: Int, val z: String")
        val exprChanged = base.replace("x + 1", "x + 2L")
        val annotated = base.replace("class Sample", "@Deprecated(\"x\") class Sample")

        val baseHash = SourceSignatureExtractor.computeFromText(base, isKotlin = true).declHash
        assertNotEquals(baseHash, SourceSignatureExtractor.computeFromText(sigChanged, isKotlin = true).declHash)
        assertNotEquals(baseHash, SourceSignatureExtractor.computeFromText(propAdded, isKotlin = true).declHash)
        assertNotEquals(baseHash, SourceSignatureExtractor.computeFromText(exprChanged, isKotlin = true).declHash)
        assertNotEquals(baseHash, SourceSignatureExtractor.computeFromText(annotated, isKotlin = true).declHash)
    }

    @Test
    fun `java method body edit keeps declHash identical while signature change alters it`() {
        val a = """
            package foo.bar;
            public class Sample {
                public int hello(int x) {
                    return x + 1;
                }
            }
        """.trimIndent()
        val b = """
            package foo.bar;
            public class Sample {
                public int hello(int x) {
                    int z = x * 3;
                    return z - 1;
                }
            }
        """.trimIndent()
        val c = """
            package foo.bar;
            public class Sample {
                public long hello(int x) {
                    return x + 1;
                }
            }
        """.trimIndent()
        val hA = SourceSignatureExtractor.computeFromText(a, isKotlin = false).declHash
        val hB = SourceSignatureExtractor.computeFromText(b, isKotlin = false).declHash
        val hC = SourceSignatureExtractor.computeFromText(c, isKotlin = false).declHash
        assertEquals(hA, hB)
        assertNotEquals(hA, hC)
    }

    @Test
    fun `isAndroidResourceClass matches R classes and leaves normal classes untouched`() {
        org.junit.Assert.assertTrue(ShaftKspIncrementalHook.isAndroidResourceClass("ceui.lisa.R"))
        org.junit.Assert.assertTrue(ShaftKspIncrementalHook.isAndroidResourceClass("ceui.lisa.R.string"))
        org.junit.Assert.assertTrue(ShaftKspIncrementalHook.isAndroidResourceClass("ceui/lisa/R\$string"))
        org.junit.Assert.assertTrue(ShaftKspIncrementalHook.isAndroidResourceClass("ceui.lisa.R\$id"))
        org.junit.Assert.assertFalse(ShaftKspIncrementalHook.isAndroidResourceClass("ceui.pixiv.cache.ObjectPool"))
        org.junit.Assert.assertFalse(ShaftKspIncrementalHook.isAndroidResourceClass("ceui.lisa.R.CustomHelper"))
    }

    @Test
    fun `unannotated private fun addition keeps declHash identical while annotated private fun alters it`() {
        val base = """
            package foo.bar
            class Sample {
                fun publicApi(): Int {
                    return 1
                }
            }
        """.trimIndent()
        val withPrivateHelper = """
            package foo.bar
            class Sample {
                fun publicApi(): Int {
                    return helper(1)
                }
                private fun helper(x: Int): Int {
                    return x + 1
                }
            }
        """.trimIndent()
        val withAnnotatedPrivateFun = """
            package foo.bar
            class Sample {
                fun publicApi(): Int {
                    return 1
                }
                @Inject
                private fun helper(x: Int): Int {
                    return x + 1
                }
            }
        """.trimIndent()
        val hBase = SourceSignatureExtractor.computeFromText(base, isKotlin = true).declHash
        val hHelper = SourceSignatureExtractor.computeFromText(withPrivateHelper, isKotlin = true).declHash
        val hAnnotated = SourceSignatureExtractor.computeFromText(withAnnotatedPrivateFun, isKotlin = true).declHash
        assertEquals(hBase, hHelper)
        assertNotEquals(hBase, hAnnotated)
    }
}
