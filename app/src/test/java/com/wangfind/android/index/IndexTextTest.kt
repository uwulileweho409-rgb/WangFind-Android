package com.wangfind.android.index

import java.io.File
import java.util.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class IndexTextTest {
    private val asset = listOf(
        File("src/main/assets/pinyin.txt"), File("app/src/main/assets/pinyin.txt")
    ).first { it.isFile }
    private val dictionary by lazy { Pinyin(asset.bufferedReader()) }

    @Test fun unicodeDataIsComplete() {
        val rows = asset.readLines()
        assertEquals(419, rows.size)
        val points = rows.flatMap { line ->
            val s = line.substringAfter(' ')
            s.codePoints().toArray().asList()
        }
        assertEquals(41692, points.size)
        assertEquals(points.size, points.toSet().size)
        assertTrue(points.any { it > 65535 })
    }

    @Test fun recognizesMixedNamesAndPhrases() {
        fun aliases(name: String) = dictionary.key(name).split('\u001f')
        assertEquals(listOf("毕业设计.pdf", "biyeshejipdf", "bysjpdf"), aliases("毕业设计.PDF"))
        assertEquals(listOf("重庆银行", "chongqingyinhang", "cqyh"), aliases("重庆银行"))
        assertEquals("chongfuyinyue", aliases("重复音乐")[1])
        assertEquals("zhongliang", aliases("重量")[1])
        assertEquals("changjiangdaxue", aliases("长江大学")[1])
        assertEquals("lvse", aliases("绿色")[1])
        assertEquals("2026bysj", aliases("２０２６-毕业 设计")[2])
        assertEquals("word", dictionary.key("ＷＯＲＤ"))
        assertTrue(dictionary.key("概率论与数理统计").contains("概率"))
    }

    @Test fun literalCandidatesCoverEverySubstring() {
        val random = Random(9924L)
        val alphabet = "AbＣ01_!~-.#%今天设计概率文档我的长江银行音乐"
        repeat(80) {
            val name = buildString {
                repeat(16) { append(alphabet[random.nextInt(alphabet.length)]) }
            }
            val key = dictionary.key(name)
            val grams = Grams.index(key).split(' ').toSet()
            for (value in key.split('\u001f')) {
                for (i in value.indices) {
                    val word = value.substring(i, (i + 4).coerceAtMost(value.length))
                    for (fuzzy in listOf(false, true)) {
                        val query = Grams.query(word, fuzzy).map { it.removeSurrounding("\"") }
                        assertTrue("candidate missing for $word", grams.containsAll(query))
                    }
                }
            }
        }
    }

    @Test fun longNumericLiteralsKeepSelectiveSuffixWithoutDroppingNecessaryGrams() {
        val name = "researchreportfinalarchive-014288.pdf"
        val needle = name.removeSuffix(".pdf")
        val selected = Grams.query(needle, false).map { it.removeSurrounding("\"") }
        assertEquals(8, selected.size)
        assertTrue(selected.containsAll(listOf("14", "42", "28", "88")))
        assertTrue(Grams.index(name).split(' ').containsAll(selected))
        // A repeated digit serial may have only one distinct digit-pair.
        assertTrue(Grams.query("researchreportfinalarchive-999999", false).contains("\"99\""))
        val han = fold("复合金属氧化物电极实验记录（终稿）００１２３４")
        val hanPlan = Grams.plan(han, false)
        assertTrue(hanPlan.numericSelection)
        assertTrue(hanPlan.terms.containsAll(listOf("\"01\"", "\"12\"", "\"23\"", "\"34\"")))
        assertTrue(Grams.index(han).split(' ').containsAll(hanPlan.terms.map { it.removeSurrounding("\"") }))
        val separated = Grams.query("researchreportfinalarchive-00_12.34", false)
        assertTrue(separated.containsAll(listOf("\"00\"", "\"12\"", "\"34\"")))
        assertFalse(separated.contains("\"01\""))
        assertFalse(separated.contains("\"23\""))
        assertFalse(Grams.plan(needle, true).numericSelection)
        assertEquals(listOf("\"ch\"", "\"ho\"", "\"on\"", "\"ng\"", "\"gq\"", "\"qi\"", "\"in\"", "\"gy\""),
            Grams.query("chongqingyinhang", false))
        assertEquals(listOf("\"r\"", "\"e\"", "\"s\"", "\"a\"", "\"c\"", "\"h\"", "\"p\"", "\"o\""),
            Grams.query(needle, true))
    }

    @Test fun middleOfAsciiWordAndNonBmpBoundaries() {
        val index = Grams.index("document2026").split(' ')
        assertTrue(index.containsAll(listOf("cu", "um", "me", "en", "nt", "t2")))
        assertEquals(listOf("\"概\""), Grams.query("概", false))
        assertTrue(Grams.query("%_''", false).isEmpty())
        assertFalse(Grams.index("ab%_cd").contains("bc"))
        val pair = "𠀀文"
        assertTrue(Grams.index(pair).split(' ').contains(pair))
        assertTrue(Grams.query("abcdef123456789".repeat(100), false).size <= 8)
    }
}
