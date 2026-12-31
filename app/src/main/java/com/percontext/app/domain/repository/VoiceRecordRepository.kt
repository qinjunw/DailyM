package com.percontext.app.domain.repository

import com.percontext.app.domain.model.VoiceRecord

interface VoiceRecordRepository {
    suspend fun add(record: VoiceRecord)

    suspend fun findById(id: String): VoiceRecord?

    suspend fun delete(id: String): Boolean
}
