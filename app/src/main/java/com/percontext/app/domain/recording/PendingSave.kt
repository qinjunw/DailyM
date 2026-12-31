package com.percontext.app.domain.recording

data class PendingSave(
    val recordId: String,
    val audioLocation: String,
    val startedAtMillis: Long,
    val durationMillis: Long,
)
