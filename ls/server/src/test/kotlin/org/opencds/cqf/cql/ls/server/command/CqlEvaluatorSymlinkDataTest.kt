package org.opencds.cqf.cql.ls.server.command

import org.hl7.elm.r1.VersionedIdentifier
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.opencds.cqf.cql.ls.core.ContentService
import org.opencds.cqf.cql.ls.server.manager.IgContextManager
import org.opencds.cqf.cql.ls.server.manager.LibraryResolutionManager
import org.opencds.cqf.cql.ls.server.utility.symlinkOrSkip
import java.io.InputStream
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/**
 * End-to-end: a patient data (test-case) folder, or a per-type folder in it, that is a symbolic
 * link must be read. Before the fix, the scan silently returned nothing, so `exists([Observation])`
 * was false: a wrong clinical answer. Tests skip where symbolic links can't be created. All
 * fixtures are written at runtime.
 */
class CqlEvaluatorSymlinkDataTest {
    private class FileOnlyContentService : ContentService {
        override fun locate(
            root: URI,
            identifier: VersionedIdentifier,
        ): Set<URI> {
            val f = Paths.get(root).resolve("${identifier.id}.cql")
            return if (Files.exists(f)) setOf(f.toUri()) else emptySet()
        }

        override fun read(uri: URI): InputStream? = Paths.get(uri).takeIf { Files.exists(it) }?.let { Files.newInputStream(it) }
    }

    private fun write(
        path: Path,
        text: String,
    ) {
        Files.createDirectories(path.parent)
        path.toFile().writeText(text)
    }

    private val patientJson = """{"resourceType":"Patient","id":"p1"}"""
    private val observationJson = """{"resourceType":"Observation","id":"o1","status":"final","subject":{"reference":"Patient/p1"}}"""

    private fun writeCql(root: Path): Path {
        val cqlDir = root.resolve("cql")
        write(
            cqlDir.resolve("DataTest.cql"),
            """
            library DataTest
            using FHIR version '4.0.1'
            include FHIRHelpers version '4.0.1'
            context Patient
            define "Has Observation": exists ([Observation])
            """.trimIndent(),
        )
        return cqlDir
    }

    private fun run(
        cqlDir: Path,
        dataDir: Path,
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
                            libraryName = "DataTest",
                            libraryUri = cqlDir.toUri().toString(),
                            libraryVersion = null,
                            terminologyUri = null,
                            // Path.toUri on the link: the URI names the link, not its target.
                            model = ModelRequest("http://hl7.org/fhir", dataDir.toUri().toString()),
                            context = ContextRequest("Patient", "p1"),
                            parameters = emptyList(),
                        ),
                    ),
            )
        val response =
            CqlEvaluator.evaluate(request, contentService, IgContextManager(contentService), LibraryResolutionManager(emptyList()))
        return response.results.single().expressions.joinToString("\n") { "${it.name}=${it.value}" }
    }

    @Test
    fun `a flat test-case folder that is a symlink finds the Observation`(
        @TempDir tempDir: Path,
    ) {
        val cqlDir = writeCql(tempDir)
        val real = tempDir.resolve("real-case")
        write(real.resolve("p1.json"), patientJson)
        write(real.resolve("o1.json"), observationJson)
        val link = symlinkOrSkip(tempDir.resolve("case"), real)

        val out = run(cqlDir, link)

        assertTrue(out.contains("Has Observation=true"), out)
    }

    @Test
    fun `a per-type test-case folder that is a symlink finds the Observation`(
        @TempDir tempDir: Path,
    ) {
        val cqlDir = writeCql(tempDir)
        val real = tempDir.resolve("real-case")
        write(real.resolve("patient/p1.json"), patientJson)
        write(real.resolve("observation/o1.json"), observationJson)
        val link = symlinkOrSkip(tempDir.resolve("case"), real)

        val out = run(cqlDir, link)

        assertTrue(out.contains("Has Observation=true"), out)
    }

    @Test
    fun `a symlinked observation folder in the test case finds the Observation`(
        @TempDir tempDir: Path,
    ) {
        val cqlDir = writeCql(tempDir)
        val dataDir = tempDir.resolve("case")
        write(dataDir.resolve("patient/p1.json"), patientJson)
        val shared = tempDir.resolve("shared-observations")
        write(shared.resolve("o1.json"), observationJson)
        symlinkOrSkip(dataDir.resolve("observation"), shared)

        val out = run(cqlDir, dataDir)

        assertTrue(out.contains("Has Observation=true"), out)
    }
}
