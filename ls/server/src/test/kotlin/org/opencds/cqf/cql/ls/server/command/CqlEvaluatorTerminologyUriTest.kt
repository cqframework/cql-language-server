package org.opencds.cqf.cql.ls.server.command

import org.eclipse.lsp4j.WorkspaceFolder
import org.hl7.elm.r1.VersionedIdentifier
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.opencds.cqf.cql.ls.core.ContentService
import org.opencds.cqf.cql.ls.server.manager.IgContextManager
import org.opencds.cqf.cql.ls.server.manager.LibraryResolutionManager
import java.io.File
import java.io.InputStream
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/**
 * Tests for terminologyUri handling in [CqlEvaluator] (issue #162): the explicit terminology
 * folder must be searched, workspace inputs must be a fallback, and a missing terminology
 * source must not surface as a Kotlin null-parameter error. All fixtures are written at runtime.
 */
class CqlEvaluatorTerminologyUriTest {
    private val nullParamError = "Parameter specified as non-null is null"

    // -------------------------------------------------------------------------
    // End-to-end fixtures (written to @TempDir)
    // -------------------------------------------------------------------------

    private val vsUrl = "http://example.org/fhir/ValueSet/example-codes"
    private val csUrl = "http://example.org/fhir/CodeSystem/example"

    private class FileOnlyContentService : ContentService {
        override fun locate(
            root: URI,
            identifier: VersionedIdentifier,
        ): Set<URI> {
            val f = Paths.get(root).resolve("${identifier.id}.cql")
            return if (Files.exists(f)) setOf(f.toUri()) else emptySet()
        }

        override fun read(uri: URI): InputStream? =
            Paths.get(uri).takeIf { Files.exists(it) }?.let { Files.newInputStream(it) }
    }

    private fun write(
        path: Path,
        text: String,
    ) {
        Files.createDirectories(path.parent)
        path.toFile().writeText(text)
    }

    /** Writes the value set under test; [code] is its only member (the observation has code `a`). */
    private fun writeValueSet(
        dir: Path,
        code: String = "a",
    ) = write(
        dir.resolve("example-codes.json"),
        """
        {"resourceType":"ValueSet","id":"example-codes","url":"$vsUrl","status":"active",
         "compose":{"include":[{"system":"$csUrl","concept":[{"code":"$code"}]}]},
         "expansion":{"timestamp":"2024-01-01T00:00:00Z","contains":[{"system":"$csUrl","code":"$code"}]}}
        """.trimIndent(),
    )

    /** Creates a minimal IG project (ig.ini + input/cql) at [ig]. */
    private fun writeIg(ig: Path) {
        Files.createDirectories(ig.resolve("input/cql"))
        write(ig.resolve("ig.ini"), "[IG]\nig = input/ImplementationGuide-x.json\n")
    }

    /**
     * A resolution manager over [igs] (in order) that doesn't need a real ImplementationGuide.
     * Each IG gets its own package id and canonical (the index is keyed by canonical).
     */
    private fun managerFor(vararg igs: Path): LibraryResolutionManager =
        object : LibraryResolutionManager(igs.map { WorkspaceFolder(it.toUri().toString(), it.fileName.toString()) }) {
            override fun readIgContextInfo(igIniFile: File): Pair<String, String>? {
                val name = igIniFile.parentFile.name
                return "example.$name" to "http://example.org/$name"
            }
        }

    private val unableToLocate = "Unable to locate ValueSet"

    private class Fixture(val cqlDir: Path, val dataDir: Path)

    private fun writeCqlAndData(root: Path): Fixture {
        val cqlDir = root.resolve("cql")
        val dataDir = root.resolve("data")
        write(
            cqlDir.resolve("TermTest.cql"),
            """
            library TermTest
            using FHIR version '4.0.1'
            include FHIRHelpers version '4.0.1'
            valueset "Example Codes": '$vsUrl'
            context Patient
            define "Has Coded Observation": exists ([Observation: "Example Codes"])
            """.trimIndent(),
        )
        write(dataDir.resolve("Patient/p1.json"), """{"resourceType":"Patient","id":"p1"}""")
        write(
            dataDir.resolve("Observation/o1.json"),
            """
            {"resourceType":"Observation","id":"o1","status":"final",
             "code":{"coding":[{"system":"$csUrl","code":"a"}]},
             "subject":{"reference":"Patient/p1"}}
            """.trimIndent(),
        )
        return Fixture(cqlDir, dataDir)
    }

    private fun run(
        fixture: Fixture,
        terminologyUri: String?,
        manager: LibraryResolutionManager = LibraryResolutionManager(emptyList()),
    ): String {
        val contentService = FileOnlyContentService()
        val request =
            ExecuteCqlRequest(
                fhirVersion = "R4",
                rootDir = null,
                optionsPath = null,
                libraries =
                    listOf(
                        LibraryRequest(
                            libraryName = "TermTest",
                            libraryUri = fixture.cqlDir.toUri().toString(),
                            libraryVersion = null,
                            terminologyUri = terminologyUri,
                            model = ModelRequest("http://hl7.org/fhir", fixture.dataDir.toUri().toString()),
                            context = ContextRequest("Patient", "p1"),
                            parameters = emptyList(),
                        ),
                    ),
            )
        val response = CqlEvaluator.evaluate(request, contentService, IgContextManager(contentService), manager)
        return response.results.single().expressions.joinToString("\n") { "${it.name}=${it.value}" }
    }

    @Test
    fun `plain folder with terminologyUri finds the value set`(
        @TempDir tempDir: Path,
    ) {
        val fixture = writeCqlAndData(tempDir)
        val terminology = tempDir.resolve("terminology")
        writeValueSet(terminology)

        val out = run(fixture, terminology.toUri().toString())

        assertTrue(out.contains("Has Coded Observation=true"), out)
    }

    @Test
    fun `plain folder without terminology reports the missing value set`(
        @TempDir tempDir: Path,
    ) {
        val fixture = writeCqlAndData(tempDir)

        val out = run(fixture, null)

        assertTrue(out.contains(unableToLocate), out)
        assertFalse(out.contains(nullParamError), out)
        assertFalse(out.contains("NoOpRepository"), out)
    }

    @Test
    fun `invalid terminologyUri is ignored and reports the missing value set`(
        @TempDir tempDir: Path,
    ) {
        val fixture = writeCqlAndData(tempDir)

        val out = run(fixture, "not a valid uri \\ ::")

        assertTrue(out.contains(unableToLocate), out)
        assertFalse(out.contains(nullParamError), out)
    }

    @Test
    fun `terminologyUri pointing at a folder that does not exist reports the missing value set`(
        @TempDir tempDir: Path,
    ) {
        val fixture = writeCqlAndData(tempDir)

        val out = run(fixture, tempDir.resolve("does-not-exist").toUri().toString())

        assertTrue(out.contains(unableToLocate), out)
        assertFalse(out.contains(nullParamError), out)
    }

    @Test
    fun `IG workspace with terminologyUri elsewhere finds the explicit value set`(
        @TempDir tempDir: Path,
    ) {
        val fixture = writeCqlAndData(tempDir)
        val ig = tempDir.resolve("ig")
        Files.createDirectories(ig.resolve("input/cql"))
        write(ig.resolve("ig.ini"), "[IG]\nig = input/ImplementationGuide-x.json\n")
        // The workspace IG has a vocabulary folder, but not the value set under test.
        write(
            ig.resolve("input/vocabulary/valueset/other.json"),
            """{"resourceType":"ValueSet","id":"other","url":"http://example.org/fhir/ValueSet/other"}""",
        )
        val terminology = tempDir.resolve("elsewhere")
        writeValueSet(terminology)

        val manager =
            object : LibraryResolutionManager(listOf(WorkspaceFolder(ig.toUri().toString(), "ig"))) {
                override fun readIgContextInfo(igIniFile: File): Pair<String, String>? =
                    "example.ig" to "http://example.org/fhir"
            }
        assertEquals(1, manager.getInputDirectories().size)

        val out = run(fixture, terminology.toUri().toString(), manager)

        assertTrue(out.contains("Has Coded Observation=true"), out)
    }

    @Test
    fun `IG workspace with terminologyUri under input but outside vocabulary finds the value set`(
        @TempDir tempDir: Path,
    ) {
        val fixture = writeCqlAndData(tempDir)
        val ig = tempDir.resolve("ig")
        Files.createDirectories(ig.resolve("input/cql"))
        write(ig.resolve("ig.ini"), "[IG]\nig = input/ImplementationGuide-x.json\n")
        write(
            ig.resolve("input/vocabulary/valueset/other.json"),
            """{"resourceType":"ValueSet","id":"other","url":"http://example.org/fhir/ValueSet/other"}""",
        )
        val terminology = ig.resolve("input/tests/valuesets")
        writeValueSet(terminology)

        val manager =
            object : LibraryResolutionManager(listOf(WorkspaceFolder(ig.toUri().toString(), "ig"))) {
                override fun readIgContextInfo(igIniFile: File): Pair<String, String>? =
                    "example.ig" to "http://example.org/fhir"
            }

        val out = run(fixture, terminology.toUri().toString(), manager)

        assertTrue(out.contains("Has Coded Observation=true"), out)
    }

    @Test
    fun `IG workspace with a type folder still searches a terminologyUri under vocabulary`(
        @TempDir tempDir: Path,
    ) {
        // input/tests/patient makes autoDetect pick DIRECTORY_PER_TYPE, so the workspace
        // repository only reads input/vocabulary/valueset and never sees input/vocabulary/custom.
        val fixture = writeCqlAndData(tempDir)
        val ig = tempDir.resolve("ig")
        writeIg(ig)
        write(ig.resolve("input/tests/patient/p1.json"), """{"resourceType":"Patient","id":"p1"}""")
        val custom = ig.resolve("input/vocabulary/custom")
        writeValueSet(custom)

        val out = run(fixture, custom.toUri().toString(), managerFor(ig))

        assertTrue(out.contains("Has Coded Observation=true"), out)
    }

    @Test
    fun `terminologyUri wins over an earlier workspace project defining the same value set URL`(
        @TempDir tempDir: Path,
    ) {
        val fixture = writeCqlAndData(tempDir)
        val igA = tempDir.resolve("a")
        val igB = tempDir.resolve("b")
        writeIg(igA)
        writeIg(igB)
        // A's copy lacks code `a`; B's has it. A is listed first in the workspace.
        writeValueSet(igA.resolve("input/vocabulary/valueset"), code = "zzz")
        val vocabB = igB.resolve("input/vocabulary/valueset")
        writeValueSet(vocabB)
        val manager = managerFor(igA, igB)
        assertEquals(2, manager.getInputDirectories().size)

        val out = run(fixture, vocabB.toUri().toString(), manager)

        assertTrue(out.contains("Has Coded Observation=true"), out)
    }

    @Test
    fun `two value sets with the same URL under the terminologyUri folder report a duplicate`(
        @TempDir tempDir: Path,
    ) {
        // Every subfolder is read, so an old copy under archive/ with a different id but the same
        // URL is a second match. Value set URLs must be unique within the folder, subfolders included.
        val fixture = writeCqlAndData(tempDir)
        val terminology = tempDir.resolve("terminology")
        writeValueSet(terminology)
        write(
            terminology.resolve("archive/example-codes-old.json"),
            """{"resourceType":"ValueSet","id":"example-codes-old","url":"$vsUrl","status":"retired"}""",
        )

        val out = run(fixture, terminology.toUri().toString())

        assertTrue(out.contains("Multiple ValueSets resolved for"), out)
        assertFalse(out.contains("Has Coded Observation=true"), out)
    }
}
