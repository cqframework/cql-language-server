package org.opencds.cqf.cql.ls.server.command

import ca.uhn.fhir.context.FhirContext
import ca.uhn.fhir.repository.IRepository
import ca.uhn.fhir.util.BundleUtil
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.hl7.fhir.r4.model.Bundle
import org.hl7.fhir.r4.model.ValueSet
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.abort
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.opencds.cqf.cql.ls.server.repository.ig.standard.FederatedTerminologyRepo
import org.opencds.cqf.cql.ls.server.repository.ig.standard.IgStandardCqlContent
import org.opencds.cqf.cql.ls.server.repository.ig.standard.IgStandardRepository
import org.opencds.cqf.fhir.utility.search.Searches
import org.slf4j.LoggerFactory
import java.io.IOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path

/**
 * Unit tests for the repository [CqlEvaluator] builds for an explicit `terminologyUri`. The
 * folder is arbitrary (not an IG), so it is read with flat conventions and no auto-detection.
 * All fixtures are written to @TempDir at runtime.
 */
class CqlEvaluatorExplicitTerminologyRepoTest {
    private val fhirContext: FhirContext = FhirContext.forR4Cached()

    @TempDir
    lateinit var tempDir: Path

    private fun write(
        path: Path,
        text: String,
    ) {
        Files.createDirectories(path.parent)
        path.toFile().writeText(text)
    }

    private fun writeValueSet(
        file: Path,
        id: String,
    ) = write(file, """{"resourceType":"ValueSet","id":"$id","url":"http://example.org/ValueSet/$id"}""")

    private fun repoFor(dir: Path): IRepository = requireNotNull(CqlEvaluator.createExplicitRepo(fhirContext, dir.toUri().toString())) { "no repository for $dir" }

    private fun allValueSetIds(repo: IRepository): Set<String> {
        val bundle = repo.search(Bundle::class.java, ValueSet::class.java, Searches.builder().build())
        return BundleUtil.toListOfResources(fhirContext, bundle).map { it.idElement.idPart }.toSet()
    }

    private fun findByUrl(
        repo: IRepository,
        id: String,
    ): Int {
        val bundle = repo.search(Bundle::class.java, ValueSet::class.java, Searches.byUrl("http://example.org/ValueSet/$id"))
        return BundleUtil.toListOfResources(fhirContext, bundle).size
    }

    @Test
    fun `non-FHIR package json next to a valid value set does not hide it`() {
        write(tempDir.resolve("package.json"), """{"name":"my-package","version":"1.0.0"}""")
        writeValueSet(tempDir.resolve("vs1.json"), "vs1")

        assertEquals(1, findByUrl(repoFor(tempDir), "vs1"))
    }

    @Test
    fun `mixed filename styles are all read`() {
        // With auto-detection, valueset-a.json (id a) would switch to TYPE_AND_ID and hide b.json.
        writeValueSet(tempDir.resolve("valueset-a.json"), "a")
        writeValueSet(tempDir.resolve("b.json"), "b")

        assertEquals(setOf("a", "b"), allValueSetIds(repoFor(tempDir)))
    }

    @Test
    fun `a FHIR-type subfolder does not limit the search and subfolders are scanned`() {
        // With auto-detection, measure/ would switch to DIRECTORY_PER_TYPE (only valueset/ read).
        write(tempDir.resolve("measure/m1.json"), """{"resourceType":"Measure","id":"m1"}""")
        writeValueSet(tempDir.resolve("top.json"), "top")
        writeValueSet(tempDir.resolve("nested/deeper/inner.json"), "inner")
        writeValueSet(tempDir.resolve("measure/vs-in-measure.json"), "vs-in-measure")

        assertEquals(setOf("top", "inner", "vs-in-measure"), allValueSetIds(repoFor(tempDir)))
    }

    @Test
    fun `a folder named like a json file is skipped without an exception`() {
        Files.createDirectories(tempDir.resolve("weird.json"))
        writeValueSet(tempDir.resolve("vs1.json"), "vs1")

        assertEquals(setOf("vs1"), allValueSetIds(repoFor(tempDir)))
    }

    @Test
    fun `a malformed value set file is skipped and the good ones are still found`() {
        write(tempDir.resolve("broken.json"), """{"resourceType":"ValueSet","id":""")
        writeValueSet(tempDir.resolve("vs1.json"), "vs1")

        assertEquals(setOf("vs1"), allValueSetIds(repoFor(tempDir)))
    }

    /** Creates a symlink at [link] to [target], or aborts (skips) the test where symlinks aren't allowed (e.g. Windows CI). */
    private fun symlinkOrSkip(
        link: Path,
        target: Path,
    ): Path =
        try {
            Files.createSymbolicLink(link, target)
        } catch (e: UnsupportedOperationException) {
            abort("symbolic links are not supported here: ${e.message}")
        } catch (e: IOException) {
            // Includes FileSystemException ("A required privilege is not held by the client" on Windows).
            abort("cannot create a symbolic link here: ${e.message}")
        } catch (e: SecurityException) {
            abort("cannot create a symbolic link here: ${e.message}")
        }

    @Test
    fun `a terminologyUri that is a symlink to a folder finds the value sets in the target`() {
        val real = tempDir.resolve("real-vocab")
        writeValueSet(real.resolve("vs1.json"), "vs1")
        writeValueSet(real.resolve("nested/vs2.json"), "vs2")
        val link = symlinkOrSkip(tempDir.resolve("linked-vocab"), real)

        // The URI names the link, not the target (Path.toUri, never URI.create on a raw path).
        assertEquals(setOf("vs1", "vs2"), allValueSetIds(repoFor(link)))
        assertEquals(1, findByUrl(repoFor(link), "vs1"))
    }

    @Test
    fun `a malformed value set file in a symlinked terminologyUri is skipped and the good one is found`() {
        val real = tempDir.resolve("real-vocab")
        write(real.resolve("broken.json"), """{"resourceType":"ValueSet","id":""")
        writeValueSet(real.resolve("vs1.json"), "vs1")
        val link = symlinkOrSkip(tempDir.resolve("linked-vocab"), real)

        assertEquals(setOf("vs1"), allValueSetIds(repoFor(link)))
    }

    @Test
    fun `a dangling symlink gives no repository and logs a warning`() {
        val link = symlinkOrSkip(tempDir.resolve("dangling"), tempDir.resolve("gone"))

        val events =
            captureLogs {
                assertNull(CqlEvaluator.createExplicitRepo(fhirContext, link.toUri().toString()))
            }

        assertEquals(listOf(Level.WARN), events.map { it.level })
    }

    @Test
    fun `a symlinked file inside the terminologyUri folder is read but a symlinked subfolder is not followed`() {
        val vocab = tempDir.resolve("vocab")
        writeValueSet(vocab.resolve("plain.json"), "plain")
        val outside = tempDir.resolve("outside")
        writeValueSet(outside.resolve("linked-file-target.json"), "via-file-link")
        writeValueSet(outside.resolve("dir/in-linked-dir.json"), "via-dir-link")
        symlinkOrSkip(vocab.resolve("linked-file.json"), outside.resolve("linked-file-target.json"))
        symlinkOrSkip(vocab.resolve("linked-dir"), outside.resolve("dir"))

        // Only the top folder is resolved; the scan reads symlinked files but doesn't descend into symlinked folders.
        assertEquals(setOf("plain", "via-file-link"), allValueSetIds(repoFor(vocab)))
    }

    @Test
    fun `two value set files with the same id log a warning naming both paths and the copy nearest the folder wins`() {
        // An active copy at the top and a stale archived copy with the same id and URL.
        val url = "http://example.org/ValueSet/vs"
        write(tempDir.resolve("vs.json"), """{"resourceType":"ValueSet","id":"vs","url":"$url","status":"active"}""")
        write(tempDir.resolve("archive/vs.json"), """{"resourceType":"ValueSet","id":"vs","url":"$url","status":"retired"}""")
        // createExplicitRepo resolves the real path (e.g. /var -> /private/var on macOS), so the log uses it.
        val real = tempDir.toRealPath()

        // The scan is parallel; repeat with fresh repositories so an order-dependent winner shows up.
        repeat(20) { attempt ->
            val events =
                captureLogs(IgStandardRepository::class.java) {
                    val bundle = repoFor(tempDir).search(Bundle::class.java, ValueSet::class.java, Searches.byUrl(url))
                    val found = BundleUtil.toListOfResources(fhirContext, bundle).map { it as ValueSet }
                    assertEquals(listOf("active"), found.map { it.status.toCode() }, "attempt $attempt")
                }
            val warnings = events.filter { it.level == Level.WARN }.map { it.formattedMessage }
            assertTrue(
                warnings.any {
                    it.contains("ValueSet/vs") &&
                        it.contains(real.resolve("vs.json").toString()) &&
                        it.contains(real.resolve("archive").resolve("vs.json").toString())
                },
                "attempt $attempt: expected a duplicate-id warning naming both paths: $warnings",
            )
        }
    }

    /**
     * Runs [block] with a [ListAppender] on the [loggerClass] logger (default [CqlEvaluator]), at
     * INFO (the test root logger is WARN), and returns the events it logged. The logger is
     * restored afterwards.
     */
    private fun captureLogs(
        loggerClass: Class<*> = CqlEvaluator::class.java,
        block: () -> Unit,
    ): List<ILoggingEvent> {
        val logger = LoggerFactory.getLogger(loggerClass) as Logger
        val previousLevel = logger.level
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.level = Level.INFO
        logger.addAppender(appender)
        try {
            block()
        } finally {
            logger.detachAppender(appender)
            logger.level = previousLevel
            appender.stop()
        }
        return appender.list.toList()
    }

    @Test
    fun `a Library with an invalid CQL attachment path is skipped and the value set is still found`() {
        // A NUL char makes Path.resolve throw InvalidPathException on macOS, Linux and Windows.
        // Assert that here, so the fixture below really reaches resolve on this OS.
        assertThrows(InvalidPathException::class.java) { IgStandardCqlContent.getCqlContent(tempDir, "bad\u0000name.cql") }

        writeValueSet(tempDir.resolve("vs1.json"), "vs1")
        // JSON "\u0000" decodes to a NUL char in the attachment url (the CQL path).
        write(
            tempDir.resolve("lib1.json"),
            """{"resourceType":"Library","id":"lib1","content":[{"contentType":"text/cql","url":"bad\u0000name.cql"}]}""",
        )

        val events = captureLogs(IgStandardRepository::class.java) { assertEquals(setOf("vs1"), allValueSetIds(repoFor(tempDir))) }

        // The Library was read and skipped with a warning, not silently ignored.
        assertTrue(
            events.any { it.level == Level.WARN && it.formattedMessage.contains("lib1.json") },
            "expected a warning for lib1.json: ${events.map { it.formattedMessage }}",
        )
    }

    @Test
    fun `a folder that does not exist gives no repository and logs a warning`() {
        val events =
            captureLogs {
                assertNull(CqlEvaluator.createExplicitRepo(fhirContext, tempDir.resolve("missing").toUri().toString()))
            }

        // Clients check that the folder exists and send null otherwise, so a missing folder is unexpected.
        assertEquals(listOf(Level.WARN), events.map { it.level })
    }

    @Test
    fun `a regular file gives no repository and logs a warning`() {
        val file = tempDir.resolve("vs1.json")
        writeValueSet(file, "vs1")

        val events =
            captureLogs {
                assertNull(CqlEvaluator.createExplicitRepo(fhirContext, file.toUri().toString()))
            }

        assertEquals(listOf(Level.WARN), events.map { it.level })
    }

    @Test
    fun `an existing folder logs nothing`() {
        val events = captureLogs { repoFor(tempDir) }

        assertTrue(events.isEmpty(), "unexpected log events: $events")
    }

    @ParameterizedTest
    @ValueSource(strings = ["", " ", "\t\n"])
    fun `a blank terminologyUri is treated like null`(terminologyUri: String) {
        val explicitRepos = mutableMapOf<String, IRepository?>()
        val events =
            captureLogs {
                val repo = CqlEvaluator.buildTerminologyRepo(fhirContext, terminologyUri, emptyList(), explicitRepos)
                assertTrue(repo is NoOpRepository, "expected NoOpRepository, got $repo")
            }

        assertTrue(events.isEmpty(), "unexpected log events: $events")
        assertTrue(explicitRepos.isEmpty(), "blank URI should not be cached: $explicitRepos")
    }

    @Test
    fun `a blank terminologyUri uses only the workspace delegates`() {
        val workspace = NoOpRepository(fhirContext)
        val events =
            captureLogs {
                val repo = CqlEvaluator.buildTerminologyRepo(fhirContext, " ", listOf(workspace), mutableMapOf())
                assertTrue(repo is FederatedTerminologyRepo, "expected FederatedTerminologyRepo, got $repo")
                val delegates = (repo as FederatedTerminologyRepo).delegates
                assertEquals(1, delegates.size)
                assertSame(workspace, delegates.single())
            }

        assertTrue(events.isEmpty(), "unexpected log events: $events")
    }

    // Raw (non-URI) path strings are not valid terminologyUri values on any platform; clients
    // send file: URIs. Each must be rejected with a warning, never an exception.
    //
    // | Platform      | terminologyUri          | result                                  |
    // |---------------|-------------------------|-----------------------------------------|
    // | Windows `\`   | C:\path\to\vocab        | null (backslash: invalid URI)           |
    // | Windows `/`   | C:/path/to/vocab        | null (parsed as scheme "C", not a file) |
    // | any           | not a valid uri \ ::    | null (invalid URI)                      |
    // | any           | http://example.org/vs   | null (not a file: URI)                  |
    // | any           | file:///…/existing-dir  | repository (see the tests above)        |
    @ParameterizedTest
    @ValueSource(strings = ["C:\\path\\to\\vocab", "C:/path/to/vocab", "not a valid uri \\ ::", "http://example.org/vs"])
    fun `a terminologyUri that is not a file URI gives no repository`(terminologyUri: String) {
        assertNull(CqlEvaluator.createExplicitRepo(fhirContext, terminologyUri))
    }
}
