package com.ai.assistance.operit.terminal.provider.filesystem

import java.io.ByteArrayInputStream
import java.io.FileNotFoundException
import java.nio.file.Files
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalBinaryFileStreamTest {
    @get:Rule val temporary = TemporaryFolder()
    private val files: FileSystemProvider = LocalFileSystemProvider()

    @Test
    fun writesAndPublishesRawBytesWithoutClosingCallerInput() {
        val directory = temporary.newFolder("objects")
        val pending = directory.resolve("pending")
        val final = directory.resolve("object")
        val bytes = ByteArray(16_385) { it.toByte() }
        var closed = false
        val input = object : ByteArrayInputStream(bytes) {
            override fun close() { closed = true }
        }
        files.writeBinaryFrom(pending.path, input)
        assertFalse(closed)
        assertFalse(final.exists())
        files.renameBinaryFile(pending.path, final.path)
        assertFalse(pending.exists())
        val (stream, size) = files.openBinaryInput(final.path, directory.path)
        stream.use { assertArrayEquals(bytes, it.readBytes()) }
        assertEquals(bytes.size.toLong(), size)
    }

    @Test
    fun restrictedReadRequiresARegularFileInsideTheRoot() {
        val workspace = temporary.newFolder("workspace")
        val sibling = temporary.newFolder("workspace-other").resolve("other.txt").apply { writeText("other") }
        val link = workspace.resolve("shortcut.txt")
        Files.createSymbolicLink(link.toPath(), sibling.toPath())
        assertThrows(SecurityException::class.java) { files.openBinaryInput(sibling.path, workspace.path) }
        assertThrows(SecurityException::class.java) { files.openBinaryInput(link.path, workspace.path) }
        assertThrows(FileNotFoundException::class.java) { files.openBinaryInput(workspace.path, workspace.path) }
    }
}
