package dev.ujhhgtg.wekit.features.api.core

import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import kotlin.io.path.absolutePathString
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class WeMessageVfsFileIoTest {
    @TempDir lateinit var tempDir: Path

    @Test
    fun `isReadableNonEmptyFile accepts VFS-only ref-counted entries missing on raw disk`() {
        val logicalPath = tempDir.resolve("image2/12/49/sample.png")
        val pointerFile = tempDir.resolve("image2/12/49/sample.png\u2316")
        pointerFile.parent.toFile().mkdirs()
        pointerFile.writeBytes("dd491811-051b-4c94-88ce-add5e72155fb".encodeToByteArray())

        assertFalse(logicalPath.exists())
        assertTrue(
            isReadableNonEmptyFile(
                logicalPath,
                vfsExists = { it == logicalPath.absolutePathString() },
                vfsFileSize = { 20_930L },
            ),
        )
        assertFalse(
            isReadableNonEmptyFile(
                logicalPath,
                vfsExists = { true },
                vfsFileSize = { 0L },
            ),
        )
    }

    @Test
    fun `isReadableNonEmptyFile short-circuits on existing non-empty local files`() {
        val localFile = tempDir.resolve("plain.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        var vfsCalled = false

        assertTrue(
            isReadableNonEmptyFile(
                localFile,
                vfsExists = {
                    vfsCalled = true
                    false
                },
                vfsFileSize = {
                    vfsCalled = true
                    0L
                },
            ),
        )
        assertFalse(vfsCalled)
    }

    @Test
    fun `readMessageFileBytes prefers VFS and falls back to local path when VFS fails`() {
        val logicalPath = tempDir.resolve("image2/ab/cd/ref_only.png")
        val vfsPayload = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)
        assertArrayEquals(
            vfsPayload,
            readMessageFileBytes(logicalPath) { requested ->
                assertEquals(logicalPath.absolutePathString(), requested)
                vfsPayload
            },
        )

        val localOnly =
            tempDir.resolve("local.bin").apply { writeBytes("local".encodeToByteArray()) }
        assertArrayEquals(
            "local".encodeToByteArray(),
            readMessageFileBytes(localOnly) { throw IOException("vfs unavailable") },
        )

        val missing = tempDir.resolve("missing.bin")
        assertThrows(NoSuchFileException::class.java) {
            readMessageFileBytes(missing) { throw NoSuchFileException(it) }
        }
    }

    @Test
    fun `copyMessageFileToLocal copies VFS-only file atomically and replaces existing target`() {
        val logicalSource = tempDir.resolve("attachment/1_report.xlsx").absolutePathString()
        val target = tempDir.resolve("downloads/1_report.xlsx")
        target.parent.toFile().mkdirs()
        target.writeBytes("stale".encodeToByteArray())

        val payload = "PK\u0003\u0004sheet-data".encodeToByteArray()
        val copied =
            copyMessageFileToLocal(logicalSource, target) { requested ->
                assertEquals(logicalSource, requested)
                ByteArrayInputStream(payload)
            }

        assertEquals(target, copied)
        assertArrayEquals(payload, target.readBytes())
        assertEquals(listOf(target), target.parent.listDirectoryEntries())
    }

    @Test
    fun `copyMessageFileToLocal preserves existing target and cleans temp files on failure`() {
        val missingSource = tempDir.resolve("attachment/missing.xlsx").absolutePathString()
        val target = tempDir.resolve("downloads/existing.xlsx")
        target.parent.toFile().mkdirs()
        target.writeBytes("keep-me".encodeToByteArray())

        assertThrows(NoSuchFileException::class.java) {
            copyMessageFileToLocal(missingSource, target) { throw NoSuchFileException(it) }
        }
        assertArrayEquals("keep-me".encodeToByteArray(), target.readBytes())
        assertEquals(listOf(target), target.parent.listDirectoryEntries())

        val failingStream =
            object : InputStream() {
                override fun read(): Int = throw IOException("truncated stream")
            }
        assertThrows(IOException::class.java) {
            copyMessageFileToLocal(missingSource, target) { failingStream }
        }
        assertArrayEquals("keep-me".encodeToByteArray(), target.readBytes())
        assertEquals(listOf(target), target.parent.listDirectoryEntries())
    }

    @Test
    fun `copyMessageFileToLocal falls back to direct file read when VFS rejects local path`() {
        val localSource =
            tempDir.resolve("voice.amr").apply { writeBytes("silk".encodeToByteArray()) }
        val target = tempDir.resolve("out/voice.amr")

        copyMessageFileToLocal(localSource.absolutePathString(), target) {
            throw IOException("not in vfs")
        }

        assertArrayEquals("silk".encodeToByteArray(), target.readBytes())
    }
}
