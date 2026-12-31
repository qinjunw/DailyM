package com.percontext.app.data.file

import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AudioFileStoreTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `creates m4a output inside recordings directory`() {
        val recordingsDirectory = temporaryFolder.newFolder("recordings")
        val store = FileAudioFileStore(recordingsDirectory)

        val output = store.createPendingRecording("record_123")

        assertTrue(
            File(output.audioLocation).parentFile?.canonicalFile ==
                recordingsDirectory.canonicalFile,
        )
        assertTrue(File(output.audioLocation).name == "record_123.m4a")
        output.discard()
    }

    @Test
    fun `retry uses only the original nonempty file without truncating or recreating it`() {
        val directory = temporaryFolder.newFolder("recordings")
        val store = FileAudioFileStore(directory)
        val file = File(directory, "record_123.m4a")
        val bytes = byteArrayOf(3, 1, 4)
        val outside = temporaryFolder.newFile("record_123.m4a").apply { writeBytes(bytes) }

        assertFalse(store.publishOwnedRecording("record_123", file.absolutePath))
        assertNull(store.openOwnedRecording("record_123", file.absolutePath))
        assertFalse(file.exists())
        file.createNewFile()
        assertNull(store.openOwnedRecording("record_123", file.absolutePath))
        assertFalse(store.publishOwnedRecording("record_123", file.absolutePath))
        file.writeBytes(bytes)
        assertFalse(store.publishOwnedRecording("record_123", outside.absolutePath))
        assertFalse(store.publishOwnedRecording("record_other", file.absolutePath))
        assertFalse(store.publishOwnedRecording("../record_123", file.absolutePath))
        assertNull(store.openOwnedRecording("record_123", outside.absolutePath))
        assertNull(store.openOwnedRecording("record_other", file.absolutePath))
        assertArrayEquals(bytes, store.openOwnedRecording("record_123", file.absolutePath)!!.use { it.readBytes() })
        assertTrue(store.publishOwnedRecording("record_123", file.absolutePath))
        assertTrue(store.publishOwnedRecording("record_123", file.absolutePath))
        assertThrows(IllegalStateException::class.java) { store.createPendingRecording("record_123") }
        assertArrayEquals(bytes, file.readBytes())
        assertArrayEquals(bytes, outside.readBytes())
    }

    @Test
    fun `deletes file owned by recordings directory`() {
        val recordingsDirectory = temporaryFolder.newFolder("recordings")
        val store = FileAudioFileStore(recordingsDirectory)
        val output = store.createPendingRecording("record_123")
        File(output.audioLocation).writeBytes(byteArrayOf(1))
        output.publish()

        val deleted = store.deleteOwnedFile(output.audioLocation)

        assertTrue(deleted)
        assertFalse(File(output.audioLocation).exists())
    }

    @Test
    fun `refuses to delete file outside recordings directory`() {
        val recordingsDirectory = temporaryFolder.newFolder("recordings")
        val outside = temporaryFolder.newFile("outside.m4a").apply { writeBytes(byteArrayOf(1)) }
        val store = FileAudioFileStore(recordingsDirectory)

        val deleted = store.deleteOwnedFile(outside.absolutePath)

        assertFalse(deleted)
        assertTrue(outside.exists())
    }

    @Test
    fun `reads size only for an owned audio file`() {
        val recordingsDirectory = temporaryFolder.newFolder("recordings")
        val store = FileAudioFileStore(recordingsDirectory)
        val owned = store.createPendingRecording("record_123")
        File(owned.audioLocation).writeBytes(byteArrayOf(1, 2, 3))
        owned.publish()
        val outside = temporaryFolder.newFile("outside.m4a")

        assertEquals(3L, store.sizeOfOwnedFile(owned.audioLocation))
        assertNull(store.sizeOfOwnedFile(outside.absolutePath))
    }

}
