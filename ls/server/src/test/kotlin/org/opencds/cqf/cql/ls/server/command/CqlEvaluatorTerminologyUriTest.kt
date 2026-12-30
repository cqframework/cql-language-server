package org.opencds.cqf.cql.ls.server.command

import org.eclipse.lsp4j.WorkspaceFolder
import org.hl7.elm.r1.VersionedIdentifier
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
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
    // isCoveredByWorkspace: covered iff equal to a workspace input dir, or inside <input>/vocabulary
    //
    // Expected behavior per platform:
    // | Platform    | terminologyPath          | workspace input | result |
    // |-------------|--------------------------|-----------------|--------|
    // | macOS/Linux | /a/input                 | /a/input        | true   |
    // | macOS/Linux | /a/input/vocabulary/vs   | /a/input        | true   |
    // | macOS/Linux | /a/input/tests/vs        | /a/input        | false  |
    // | macOS/Linux | /a/input2                | /a/input        | false  |
    // | macOS/Linux | /b/other                 | /a/input        | false  |
    // | Windows \   | C:\a\input\vocabulary\vs | C:\a\input    | true   |
    // | Windows /   | C:/a/input/vocabulary/vs | C:/a/input      | true   |
    // | Windows \   | C:\a\input\tests         | C:\a\input     | false  |
    // | Windows \   | C:\a\input2              | C:\a\input     | false  |
    // -------------------------------------------------------------------------

    private fun covered(
        path: String,
        vararg workspace: String,
    ) = CqlEvaluator.isCoveredByWorkspace(Paths.get(path), workspace.map { Paths.get(it) })

    @Test
    fun `path inside workspace input is covered`() {
        assertTrue(covered("/a/input/vocabulary/valueset", "/a/input"))
    }

    @Test
    fun `path under input but outside vocabulary is not covered`() {
        assertFalse(covered("/a/input/tests/vs", "/a/input"))
        assertFalse(covered("/a/input/other", "/a/input"))
        assertFalse(covered("/a/input/vocabularyx", "/a/input"))
    }

    @Test
    fun `path equal to workspace input is covered`() {
        assertTrue(covered("/a/input", "/a/input"))
    }

    @Test
    fun `non-normalized path inside workspace input is covered`() {
        assertTrue(covered("/a/input/vocabulary/../vocabulary/valueset", "/a/input"))
    }

    @Test
    fun `sibling sharing a name prefix is not covered`() {
        assertFalse(covered("/a/input2", "/a/input"))
    }

    @Test
    fun `unrelated path is not covered`() {
        assertFalse(covered("/b/other", "/a/input"))
    }

    @Test
    fun `no workspace inputs means not covered`() {
        assertFalse(covered("/a/input"))
    }

    @Test
    fun `covered when any of several workspace inputs contains the path`() {
        assertTrue(covered("/c/input/vocabulary/vs", "/a/input", "/c/input"))
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `windows backslash path inside workspace input is covered`() {
        assertTrue(covered("C:\\a\\input\\vocabulary\\vs", "C:\\a\\input"))
        assertFalse(covered("C:\\a\\input\\tests", "C:\\a\\input"))
        assertFalse(covered("C:\\a\\input2", "C:\\a\\input"))
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `windows forward slash path inside workspace input is covered`() {
        assertTrue(covered("C:/a/input/vocabulary/vs", "C:/a/input"))
        assertTrue(covered("C:/a/input/vocabulary/vs", "C:\\a\\input"))
        assertFalse(covered("C:/a/input2", "C:/a/input"))
    }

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

    private fun writeValueSet(dir: Path) =
        write(
            dir.resolve("example-codes.json"),
            """
            {"resourceType":"ValueSet","id":"example-codes","url":"$vsUrl","status":"active",
             "compose":{"include":[{"system":"$csUrl","concept":[{"code":"a"}]}]},
             "expansion":{"timestamp":"2024-01-01T00:00:00Z","contains":[{"system":"$csUrl","code":"a"}]}}
            """.trimIndent(),
        )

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
    fun `plain folder without terminology does not raise the NoOpRepository null-parameter error`(
        @TempDir tempDir: Path,
    ) {
        val fixture = writeCqlAndData(tempDir)

        val out = run(fixture, null)

        assertFalse(out.contains(nullParamError), out)
        assertFalse(out.contains("NoOpRepository"), out)
    }

    @Test
    fun `invalid terminologyUri is ignored rather than crashing`(
        @TempDir tempDir: Path,
    ) {
        val fixture = writeCqlAndData(tempDir)

        val out = run(fixture, "not a valid uri \\ ::")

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
}
