package com.percontext.app.feature.review

import com.percontext.app.domain.dailycontext.DailyContextContent
import com.percontext.app.domain.dailycontext.DailyContextRevision
import java.io.IOException
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal fun dailyContextSections(content: DailyContextContent) = listOf(
    "主题" to content.topics,
    "想法" to content.ideas,
    "问题" to content.questions,
    "决定" to content.decisions,
    "待办" to content.todos,
).filter { it.second.isNotEmpty() }

private fun DailyContextRevision.generatedAt(pattern: String) = generatedAtMillis?.let {
    SimpleDateFormat(pattern, Locale.US).apply {
        timeZone = TimeZone.getTimeZone(zoneId)
    }.format(Date(it))
}

internal fun DailyContextRevision.fileName(): String {
    val stamp = generatedAt("yyyyMMdd-HHmmss")?.let { "-$it" }.orEmpty()
    return "DailyM-$dayKey$stamp.md"
}

internal fun DailyContextRevision.metadata(): String = listOfNotNull(
    generatedAt("yyyy-MM-dd HH:mm:ss")?.let { "生成于 $it" },
    zoneId,
    providerId,
    model,
).joinToString(" · ")

internal fun DailyContextRevision.exportText(markdown: Boolean): String = buildString {
    val heading = if (markdown) "## " else ""
    val marker = if (markdown) "- " else "• "
    if (markdown) append("# ")
    appendLine(content.title)
    appendLine()
    appendLine("$dayKey · ${metadata()}")
    appendLine()
    appendLine("${heading}摘要")
    appendLine()
    appendLine(content.summary)
    dailyContextSections(content).forEach { (title, items) ->
        appendLine()
        appendLine("$heading$title")
        appendLine()
        for (item in items) {
            append(marker)
            appendLine(item.replace("\n", "\n  "))
        }
    }
}

internal suspend fun DailyContextRevision.writeMarkdown(openOutput: () -> OutputStream?) {
    withContext(Dispatchers.IO) {
        val output = openOutput() ?: throw IOException("无法打开选定的文档")
        output.bufferedWriter(Charsets.UTF_8).use { it.write(exportText(markdown = true)) }
    }
}
