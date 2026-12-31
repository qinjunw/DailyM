package com.percontext.app.data.db

import androidx.room3.Embedded

data class RecordListRow(
    @Embedded val record: RecordEntity,
    val totalCount: Int,
)

data class RecordSummaryRow(
    val id: String,
    val createdAtMillis: Long,
    val durationMillis: Long,
    val transcriptStatus: String,
)
