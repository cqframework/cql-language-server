package org.opencds.cqf.cql.ls.server.utility

import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.nio.file.AccessDeniedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission

/**
 * [symlinkOrSkip] may skip a test only when symbolic links can't be created on this machine. A
 * fixture mistake must fail the test, not turn into a silent skip that keeps CI green.
 */
class TestSymlinksTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `a link path that already exists fails with FileAlreadyExistsException instead of skipping`() {
        val target = Files.createDirectories(tempDir.resolve("target"))
        val link = tempDir.resolve("link")
        Files.writeString(link, "not a link")

        // A TestAbortedException here would mean the fixture bug was hidden as a skip.
        assertThrows(FileAlreadyExistsException::class.java) { symlinkOrSkip(link, target) }
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    fun `a non-privilege AccessDeniedException fails instead of skipping`() {
        val target = Files.createDirectories(tempDir.resolve("target"))
        val readOnlyParent = Files.createDirectories(tempDir.resolve("readonly"))
        val originalPerms = Files.getPosixFilePermissions(readOnlyParent)
        val link = readOnlyParent.resolve("link")
        Files.setPosixFilePermissions(
            readOnlyParent,
            setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_EXECUTE),
        )
        try {
            assertThrows(AccessDeniedException::class.java) { symlinkOrSkip(link, target) }
        } finally {
            Files.setPosixFilePermissions(readOnlyParent, originalPerms)
        }
    }
}
