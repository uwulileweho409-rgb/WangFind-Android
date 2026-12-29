package com.wangfind.android.index

import com.wangfind.android.index.QueryField.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Test UI tokens against their SQL meaning, including combinations and manual shortcuts. */
class QueryComposerTest {
    private val composer = QueryComposer
    private fun put(text: String, field: QueryField, value: String, index: Int? = null) =
        requireNotNull(composer.put(text, field, value, index)) { "$text + $field $value" }
    private fun fields(text: String) = composer.parts(text).map { it.field }

    @Test fun valuesCompleteTheTypedPortionWithoutDroppingEarlierChoicesOrComparison() {
        assertEquals("微信 报告", put("微信 报告", KEYWORD, "微信", 0))
        assertEquals("png,pdf,docx", composer.completeValue(EXT, "png,pdf,do", "docx"))
        assertEquals("pdf；zip", composer.completeValue(EXT, "pdf；", "zip"))
        assertEquals(">=今天", composer.completeValue(MODIFIED, ">=", "今天"))
        assertEquals("<昨天", composer.completeValue(DATE, "<", "昨天"))
        assertEquals("今天", composer.completeValue(DATE, "=", "今天"))
    }

    @Test fun catalogueCoversAllKeysIncludingLocalizedAndFullWidthColons() {
        val aliases = mapOf(
            NAME to listOf("name", "名称"), PATH to listOf("path", "路径"),
            EXT to listOf("ext", "后缀"), SOURCE to listOf("source", "来源"),
            TYPE to listOf("type", "类型"), SIZE to listOf("size", "大小"),
            DATE to listOf("date", "added", "日期"), MODIFIED to listOf("dm", "modified", "修改")
        )
        for ((field, keys) in aliases) {
            assertEquals(keys, field.aliases)
            for (key in keys) {
                val prefix = "文件 " + key.uppercase() + "："
                assertEquals(field, composer.prefix(prefix)?.field)
                assertEquals(listOf(field), composer.suggestions(prefix))
                assertEquals(listOf(KEYWORD, field), fields(prefix + field.example.substringAfter(':')))
                assertTrue(composer.suggestions(key.take(1)).contains(field))
            }
        }
        for (field in QueryField.entries) {
            assertTrue(field.title.isNotBlank() && field.description.isNotBlank())
            assertTrue(field.example, field in fields(field.example))
        }
        assertEquals(listOf(PATH), composer.suggestions("我的 Pa"))
        assertNull(composer.prefix("我的 pa"))
        assertEquals(QueryPart(TYPE, "图", "类型:图", 1), composer.prefix("学校 类型:图"))
        assertEquals(QueryPart(FUZZY, "毕", "~毕", 0), composer.prefix("~毕"))
        assertEquals(QueryPart(FUZZY, "毕计", "名称:~毕计", 0), composer.prefix("名称:~毕计"))
        assertEquals(QueryPart(FUZZY, "毕 计", "name:\"~毕 计\"", 0), composer.prefix("name:\"~毕 计\""))
        assertEquals(STATUS, composer.prefix("状态：待")?.field)
        assertNull(composer.prefix("type:图 "))
        assertTrue(composer.suggestions("\"type:图\"").isEmpty())
        assertTrue(composer.suggestions("path:\"/my files/pa\" ").isEmpty())
        assertEquals("type:文档", put("ty", TYPE, "文档", 0))
    }

    @Test fun typeAndSourceOptionsDriveRealSqlIncludingFileAndFolder() {
        assertEquals(setOf("文档", "图片", "音频", "视频", "压缩包", "应用", "其他", "文件夹", "文件"),
            composer.typeOptions.keys)
        for ((title, aliases) in composer.typeOptions) {
            for (choice in aliases + title) {
                val q = SearchQuery.parse(put("", TYPE, choice))
                when (title) {
                    "文件" -> assertEquals(listOf("dir=0"), q.clauses)
                    "文件夹" -> assertEquals(listOf("dir=1"), q.clauses)
                    else -> {
                        assertEquals(listOf("kind=?"), q.clauses)
                        assertEquals(listOf(title), q.values)
                    }
                }
            }
        }
        for ((label, aliases) in composer.sourceAliases) {
            for (choice in aliases + label) {
                assertEquals(listOf(label), SearchQuery.parse(put("", SOURCE, choice)).values)
            }
        }
        val custom = "My \"Photos\" 应用"
        val source = put("目录", SOURCE, custom)
        assertEquals(custom, composer.parts(source).last().value)
        assertTrue(custom in SearchQuery.parse(source).values)
        val ext = put("", EXT, ".PDF，zip；DOC;pdf")
        assertEquals(listOf("pdf", "zip", "doc"), SearchQuery.parse(ext).values)
        assertEquals(listOf("pdf", "docx"), SearchQuery.parse(put("", EXT, ".pdf, .docx")).values)
    }

    @Test fun allByteUnitsAndComparisonsSupportDefaultEqualityAndClosedRanges() {
        assertEquals(setOf("=", ">", ">=", "<", "<="), composer.comparisons.toSet())
        assertEquals(listOf("B", "KB", "MB", "GB", "TB"), composer.sizeUnits)
        for ((i, unit) in composer.sizeUnits.withIndex()) {
            for (name in composer.sizeAliases.getValue(unit) + unit) {
                for (op in composer.comparisons + "") {
                    val q = SearchQuery.parse(put("", SIZE, op + "1" + name))
                    assertEquals(listOf((1L shl (10 * i)).toString()), q.values)
                    val comparison = op.ifEmpty { "=" }
                    assertEquals("(dir=0 AND size$comparison?)", q.clauses.single())
                }
            }
        }
        assertEquals(listOf("0"), SearchQuery.parse(put("", SIZE, "0")).values)
        assertEquals("size:>=1KB size:<=1MB", composer.putRange("", SIZE, "1KB", "1MB"))
        assertEquals("size:>=1KB size:<=1024", composer.putRange("size:", SIZE, "1KB", "1024", 0))
        assertNull(composer.putRange("", SIZE, "100.1KB", "102400B"))
        assertNull(composer.putRange("", SIZE, "<=1", "10"))
    }

    @Test fun removingContextKeepsTheRemainingMeaningAndAddingContextPreservesLiteralNames() {
        val zip = requireNotNull(composer.remove("微信 zip", 0))
        val wechat = requireNotNull(composer.remove("微信 zip", 1))
        assertEquals(SearchQuery.parse("ext:zip"), SearchQuery.parse(zip))
        assertEquals(SearchQuery.parse("source:微信"), SearchQuery.parse(wechat))
        assertEquals(SearchQuery.parse("ext:pdf"), SearchQuery.parse(requireNotNull(composer.remove("今天 pdf", 0))))
        assertEquals(listOf(DATE), fields(requireNotNull(composer.remove("今天 pdf", 1))))
        assertEquals(listOf(KEYWORD, DATE), fields(put("pdf", DATE, "今天")))
        assertEquals(listOf(KEYWORD, SOURCE), fields(put("zip", SOURCE, "微信")))
        assertEquals(listOf(KEYWORD, EXT), fields(put("微信", EXT, "zip")))
        assertTrue(SearchQuery.parse(put("微信", EXT, "zip")).clauses.first().contains(" OR "))
        assertEquals(listOf(DATE, EXT), fields(put("微信 zip", DATE, "今天", 0)))
        assertEquals(listOf(KEYWORD, KEYWORD), fields(put("\"微信\"", KEYWORD, "zip")))
        assertEquals(listOf(TYPE, EXT, TYPE), fields(put("今天 pdf type:文档", TYPE, "文档", 0)))
    }

    @Test fun punctuationInRealPathSourceAndNameNeverInjectsConditionsOrSwallowsAnEdit() {
        val path = "/Download/课程 \"笔记\" ext:zip/张's \\ 资料"
        val name = " ~报告 \"旧\" is:pending "
        val combined = put(put(put("", PATH, path), NAME, name), TYPE, "文档")
        assertEquals(listOf(PATH, NAME, TYPE), fields(combined))
        assertEquals(listOf(path, name, "文档"), composer.parts(combined).map { it.value })
        assertEquals(listOf(path.lowercase(), path, name, "文档"), SearchQuery.parse(combined).values)
        assertFalse(SearchQuery.requestsPending(combined))
        assertEquals(listOf(PATH, TYPE), fields(requireNotNull(composer.remove(combined, 1))))
        val leading = requireNotNull(composer.remove("a /Downloads 校园", 0))
        assertEquals(listOf(PATH, KEYWORD), fields(leading))
        assertEquals(listOf("/downloads", "校园"), SearchQuery.parse(leading).values)
        val unfinished = put("path:\"/Download/毕业 设计", STATUS, "待确认")
        assertTrue(SearchQuery.requestsPending(unfinished))
        assertEquals(listOf("/download/毕业 设计", "/Download/毕业 设计"), SearchQuery.parse(unfinished).values)
        assertEquals(listOf(PATH, TYPE), fields(put("/My Folder/第二章", TYPE, "文档")))
    }

    @Test fun namedLiteralFuzzyAndPendingAreDistinctEvenWhenTheValueLooksLikeACommand() {
        for (literal in listOf("~毕业", "is:pending", "状态:待确认", "type:文档", "微信", "今天", "ext:PDF")) {
            val filename = put("", KEYWORD, literal)
            assertFalse(isPendingQuery(filename))
            assertEquals(listOf(MatchTerm(MatchField.TEXT, literal.lowercase())), SearchQuery.parse(filename).hints)
        }
        val fuzzy = put("", FUZZY, "a\"b c")
        assertEquals(listOf(FUZZY), fields(fuzzy))
        assertEquals(listOf(MatchTerm(MatchField.TEXT, "a\"b c", fuzzy = true)), SearchQuery.parse(fuzzy).hints)
        assertFalse(SearchQuery.parse(put("", NAME, "~今天")).hints.single().fuzzy)
        for (status in listOf("is:pending", "pending", "待确认", "状态:待确认")) {
            val selected = put("", STATUS, status)
            assertEquals("is:pending", selected)
            assertTrue(isPendingQuery(selected))
            assertTrue(SearchQuery.parse(selected).pendingOnly)
            assertEquals("", composer.remove(selected, 0))
        }
    }

    @Test fun editsKeepUnrelatedSpellingsAndRejectBadValuesAndOverflow() {
        val query = """名词 路径："/a b" TYPE:doc 名称:"小""说" 大小:>10兆"""
        assertEquals("""名词 路径："/a b" type:视频 名称:"小""说" 大小:>10兆""", put(query, TYPE, "视频", 2))
        assertEquals("""名词 路径："/a b" 名称:"小""说" 大小:>10兆""", composer.remove(query, 2))
        assertNull(composer.remove(query, -1))
        assertNull(composer.remove(query, 5))
        assertNull(composer.put(query, EXT, "zip", 10))
        assertNull(composer.put(query, STATUS, "complete"))
        assertNull(composer.put(query, SIZE, "1XB"))
        assertNull(composer.put(query, DATE, "2026-02-29"))
        assertNull(composer.put(query, EXT, (1..33).joinToString(",")))
        assertNull(composer.put(query, KEYWORD, "a\u0000b"))
        assertNull(composer.put(query, PATH, "/a/" + "纸".repeat(1024)))
        assertNull(composer.put("a".repeat(1020), EXT, "pdf"))
        val full = List(24) { "词$it" }.joinToString(" ")
        assertNull(composer.put(full, DATE, "今天"))
        assertNull(composer.putRange(full, SIZE, "1", "10", 23))
        assertEquals(24, composer.parts(put(full, DATE, "今天", 23)).size)
    }
}
