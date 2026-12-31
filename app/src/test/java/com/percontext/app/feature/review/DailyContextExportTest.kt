package com.percontext.app.feature.review

import com.percontext.app.domain.dailycontext.DailyContextContent
import com.percontext.app.domain.dailycontext.DailyContextRevision
import com.percontext.app.domain.dailycontext.localDayRange
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DailyContextExportTest {
    private val review = DailyContextRevision(
        dayKey = "2026-08-27",
        zoneId = "Asia/Hong_Kong",
        content = DailyContextContent(
            title = "今天的计划",
            summary = "第一段。\n\n第二段。",
            topics = listOf("主题甲", "主题乙"),
            ideas = listOf("思路"),
            questions = listOf("何时完成？"),
            decisions = listOf("决定保留"),
            todos = listOf("整理资料\n附上文件"),
        ),
        generatedAtMillis = localDayRange("2026-08-27", "Asia/Hong_Kong").startMillis + 3_600_000,
        providerId = "custom",
        model = "sample-model",
    )

    @Test
    fun `markdown contains the entire review with generation time in its original zone`() = runTest {
        val output = ByteArrayOutputStream()
        review.writeMarkdown { output }

        assertEquals(
            """
            # 今天的计划

            2026-08-27 · 生成于 2026-08-27 01:00:00 · Asia/Hong_Kong · custom · sample-model

            ## 摘要

            第一段。

            第二段。

            ## 主题

            - 主题甲
            - 主题乙

            ## 想法

            - 思路

            ## 问题

            - 何时完成？

            ## 决定

            - 决定保留

            ## 待办

            - 整理资料
              附上文件
            """.trimIndent() + "\n",
            output.toByteArray().toString(Charsets.UTF_8),
        )
    }

    @Test
    fun `copy includes every section and does not truncate long lists`() {
        val longReview = review.copy(content = review.content.copy(topics = (1..100).map { "主题 $it" }))
        val text = longReview.exportText(markdown = false)

        assertFalse(text.startsWith("#"))
        assertTrue(text.contains("今天的计划"))
        assertTrue(text.contains("第一段。\n\n第二段。"))
        assertTrue(text.contains("主题 100"))
        listOf("思路", "何时完成？", "决定保留", "整理资料", "附上文件").forEach {
            assertTrue(text.contains(it))
        }
    }

    @Test
    fun `empty sections and absent metadata are omitted`() {
        val text = review.copy(
            content = review.content.copy(questions = emptyList()),
            generatedAtMillis = null,
            providerId = null,
            model = null,
        ).exportText(markdown = true)

        assertFalse(text.contains("## 问题"))
        assertFalse(text.contains("null"))
        assertTrue(text.contains("## 待办"))
    }

    @Test
    fun `missing output and failed writes are errors and streams close even on failure`() = runTest {
        val unavailable = runCatching { review.writeMarkdown { null } }
        assertTrue(unavailable.exceptionOrNull() is IOException)

        var closed = false
        val failing = object : OutputStream() {
            override fun write(b: Int) = throw IOException("write failed")

            override fun close() {
                closed = true
            }
        }
        val failure = runCatching { review.writeMarkdown { failing } }
        assertTrue(failure.exceptionOrNull() is IOException)
        assertTrue(closed)
    }
}
