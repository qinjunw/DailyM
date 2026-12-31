package com.percontext.app.data.db

import android.content.Context
import androidx.room3.Database
import androidx.room3.AutoMigration
import androidx.room3.Room
import androidx.room3.RoomDatabase
import androidx.room3.migration.AutoMigrationSpec
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.AndroidSQLiteDriver
import com.percontext.app.domain.asr.hasValidTranscriptText

@Database(
    entities = [
        RecordEntity::class,
        TranscriptEntity::class,
        TranscriptSegmentEntity::class,
        DailyContextEntity::class,
        PreviousDailyContextEntity::class,
        DailyContextSourceEntity::class,
    ],
    version = 6,
    exportSchema = true,
    autoMigrations = [
        AutoMigration(from = 1, to = 2),
        AutoMigration(from = 2, to = 3),
        AutoMigration(from = 3, to = 4),
        AutoMigration(from = 4, to = 5, spec = RepairTranscriptStatus::class),
        AutoMigration(from = 5, to = 6, spec = RequireReviewConfirmation::class),
    ],
)
abstract class PerContextDatabase : RoomDatabase() {
    abstract fun recordDao(): RecordDao
    abstract fun transcriptDao(): TranscriptDao
    abstract fun dailyContextDao(): DailyContextDao
    abstract fun dailyContextSourceDao(): DailyContextSourceDao

    companion object {
        fun create(context: Context): PerContextDatabase =
            Room.databaseBuilder<PerContextDatabase>(
                context = context.applicationContext,
                name = "percontext.db",
            )
                .setDriver(AndroidSQLiteDriver())
                .build()
    }
}

internal class RepairTranscriptStatus : AutoMigrationSpec {
    override suspend fun onPostMigrate(connection: SQLiteConnection) {
        val successes = """
            SELECT records.id, transcripts.rawText
            FROM records LEFT JOIN transcripts ON records.id = transcripts.recordId
            WHERE records.transcriptStatus = 'SUCCEEDED'
        """
        val retryable = mutableListOf<String>()
        connection.prepare(successes).use { rows ->
            while (rows.step()) {
                if (rows.isNull(1) || !hasValidTranscriptText(rows.getText(1))) {
                    retryable += rows.getText(0)
                }
            }
        }
        connection.prepare("UPDATE records SET transcriptStatus = 'NO_SPEECH' WHERE id = ?").use { update ->
            retryable.forEach { id ->
                update.bindText(1, id)
                update.step()
                update.reset()
            }
        }
    }
}

internal class RequireReviewConfirmation : AutoMigrationSpec {
    override suspend fun onPostMigrate(connection: SQLiteConnection) {
        connection.prepare(
            """
            UPDATE daily_contexts
            SET status = 'FAILED', failureCode = 'UNCONFIRMED'
            WHERE status IN ('QUEUED', 'PROCESSING') AND requestId IS NULL
            """,
        ).use { it.step() }
    }
}
