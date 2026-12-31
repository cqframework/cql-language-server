package org.opencds.cqf.cql.ls.server.command

import org.hl7.elm.r1.VersionedIdentifier
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.opencds.cqf.cql.ls.core.ContentService
import org.opencds.cqf.cql.ls.server.manager.IgContextManager
import org.opencds.cqf.cql.ls.server.manager.LibraryResolutionManager
import java.io.InputStream
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/**
 * The patient data repository must stay strict: a data file that can't be read fails the
 * evaluation instead of being skipped. Skipping it could give a wrong clinical answer (PR #184
 * review). Only terminology repositories skip unreadable files. All fixtures are written at runtime.
 */
class CqlEvaluatorUnreadableDataTest {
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
    fun `a malformed Observation in the data folder reports an error instead of exists false`(
        @TempDir tempDir: Path,
    ) {
        val cqlDir = tempDir.resolve("cql")
        val dataDir = tempDir.resolve("data")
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
        write(dataDir.resolve("patient/p1.json"), """{"resourceType":"Patient","id":"p1"}""")
        // Lowercase type folders, so autoDetect picks the same per-type layout on every OS.
        // The patient's only Observation has a JSON syntax error (missing closing brace).
        write(
            dataDir.resolve("observation/o1.json"),
            """{"resourceType":"Observation","id":"o1","status":"final","subject":{"reference":"Patient/p1"}""",
        )

        val out = run(cqlDir, dataDir)

        assertFalse(out.contains("Has Observation=false"), out)
        assertTrue(out.contains("Found empty or invalid content"), out)
        assertTrue(out.contains("o1.json"), out)
    }
}
