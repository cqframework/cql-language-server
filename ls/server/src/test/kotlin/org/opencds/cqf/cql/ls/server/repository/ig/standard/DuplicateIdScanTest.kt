package org.opencds.cqf.cql.ls.server.repository.ig.standard

import ca.uhn.fhir.context.FhirContext
import ca.uhn.fhir.util.BundleUtil
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.hl7.fhir.r4.model.Bundle
import org.hl7.fhir.r4.model.Patient
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.opencds.cqf.fhir.utility.search.Searches
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path

/**
 * Two files with the same resource id in one directory scan: the results are keyed by id, so only
 * one can be kept. The scan logs a warning naming both paths and keeps the file nearest the scan
 * folder (then the first path in string order), so the winner doesn't depend on the parallel scan
 * order. This holds in both modes (strict data repositories and terminology repositories that skip
 * unreadable files). All fixtures are written to @TempDir at runtime.
 */
class DuplicateIdScanTest {
    @TempDir
    lateinit var tempDir: Path

    private val fhirContext: FhirContext = FhirContext.forR4Cached()

    private fun write(
        path: Path,
        text: String,
    ) {
        Files.createDirectories(path.parent)
        path.toFile().writeText(text)
    }

    private fun captureWarnings(block: () -> Unit): List<String> {
        val logger = LoggerFactory.getLogger(IgStandardRepository::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            block()
        } finally {
            logger.detachAppender(appender)
            appender.stop()
        }
        return appender.list.filter { it.level == ch.qos.logback.classic.Level.WARN }.map { it.formattedMessage }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `same id in two files logs a warning naming both paths and keeps the file nearest the folder`(skipUnreadableFiles: Boolean) {
        val top = tempDir.resolve("p1.json")
        val nested = tempDir.resolve("old").resolve("p1.json")
        write(top, """{"resourceType":"Patient","id":"p1","gender":"female"}""")
        write(nested, """{"resourceType":"Patient","id":"p1","gender":"male"}""")

        repeat(20) { attempt ->
            val warnings =
                captureWarnings {
                    val repo = IgStandardRepository(fhirContext, tempDir, skipUnreadableFiles)
                    val bundle = repo.search(Bundle::class.java, Patient::class.java, Searches.builder().build())
                    val found = BundleUtil.toListOfResources(fhirContext, bundle).map { it as Patient }
                    assertEquals(listOf("female"), found.map { it.gender.toCode() }, "attempt $attempt")
                }
            assertTrue(
                warnings.any { it.contains("Patient/p1") && it.contains(top.toString()) && it.contains(nested.toString()) },
                "attempt $attempt: expected a duplicate-id warning naming both paths: $warnings",
            )
        }
    }
}
