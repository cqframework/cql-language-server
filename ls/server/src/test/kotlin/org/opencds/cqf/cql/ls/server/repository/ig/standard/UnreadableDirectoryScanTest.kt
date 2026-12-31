package org.opencds.cqf.cql.ls.server.repository.ig.standard

import ca.uhn.fhir.context.FhirContext
import ca.uhn.fhir.rest.server.exceptions.UnclassifiedServerFailureException
import ca.uhn.fhir.util.BundleUtil
import org.hl7.fhir.r4.model.Bundle
import org.hl7.fhir.r4.model.ValueSet
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.opencds.cqf.fhir.utility.search.Searches
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

/**
 * Directory scans when a subfolder cannot be read (e.g. missing POSIX read/execute bits).
 *
 * With `skipUnreadableFiles = true` (terminology repositories), traversal logs a warning and
 * continues so readable value sets elsewhere in the folder are still returned. With
 * `skipUnreadableFiles = false`, traversal fails with [UnclassifiedServerFailureException].
 */
@DisabledOnOs(OS.WINDOWS)
class UnreadableDirectoryScanTest {
    @TempDir
    lateinit var tempDir: Path

    private val fhirContext: FhirContext = FhirContext.forR4Cached()
    private val restrictedDirs = mutableListOf<Path>()

    @AfterEach
    fun restorePermissions() {
        val rwx = PosixFilePermissions.fromString("rwxr-xr-x")
        restrictedDirs.forEach { dir ->
            runCatching { Files.setPosixFilePermissions(dir, rwx) }
        }
        restrictedDirs.clear()
    }

    private fun write(
        path: Path,
        text: String,
    ) {
        Files.createDirectories(path.parent)
        path.toFile().writeText(text)
    }

    private fun valueSet(id: String) = """{"resourceType":"ValueSet","id":"$id","url":"http://example.org/$id"}"""

    private fun setupFolderWithUnreadableSubdir(): Path {
        val root = tempDir.resolve("valuesets")
        write(root.resolve("readable.json"), valueSet("readable"))
        val blocked = root.resolve("blocked")
        write(blocked.resolve("hidden.json"), valueSet("hidden"))
        Files.setPosixFilePermissions(blocked, PosixFilePermissions.fromString("---------"))
        restrictedDirs.add(blocked)
        // Running as root (e.g. some Docker CI images) bypasses POSIX mode bits.
        assumeFalse(Files.isReadable(blocked), "Process can still read chmod 000 directory (likely running as root)")
        return root
    }

    @Test
    fun `unreadable subfolder is skipped when skipUnreadableFiles is true`() {
        val root = setupFolderWithUnreadableSubdir()
        val repo = IgStandardRepository(fhirContext, root, skipUnreadableFiles = true)

        val bundle = repo.search(Bundle::class.java, ValueSet::class.java, Searches.builder().build())
        val ids = BundleUtil.toListOfResources(fhirContext, bundle).map { it.idElement.idPart }.toSet()

        assertEquals(setOf("readable"), ids)
    }

    @Test
    fun `unreadable subfolder fails scan with UnclassifiedServerFailureException when skipUnreadableFiles is false`() {
        val root = setupFolderWithUnreadableSubdir()
        val repo = IgStandardRepository(fhirContext, root, skipUnreadableFiles = false)

        assertThrows(UnclassifiedServerFailureException::class.java) {
            repo.search(Bundle::class.java, ValueSet::class.java, Searches.builder().build())
        }
    }
}
