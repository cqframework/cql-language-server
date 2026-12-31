package org.opencds.cqf.cql.ls.server.repository.ig.standard

import ca.uhn.fhir.context.FhirContext
import ca.uhn.fhir.util.BundleUtil
import org.hl7.fhir.instance.model.api.IBaseResource
import org.hl7.fhir.r4.model.Bundle
import org.hl7.fhir.r4.model.Observation
import org.hl7.fhir.r4.model.Patient
import org.hl7.fhir.r4.model.ValueSet
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockito.Mockito.mock
import org.opencds.cqf.cql.ls.server.utility.symlinkOrSkip
import org.opencds.cqf.fhir.utility.search.Searches
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.nio.file.FileSystem
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.spi.FileSystemProvider

/**
 * Directory scans when a folder is a symbolic link. `Files.walkFileTree` (without FOLLOW_LINKS)
 * yields only the link itself when the folder it starts at is a link, so the scan found nothing.
 * A link higher up the path (a parent of the start folder) was always fine, because the OS
 * resolves it.
 *
 * The scan's start folder is now resolved; folders reached by the walk are still not followed when
 * they are links. All fixtures are written to @TempDir at runtime.
 */
class SymlinkScanTest {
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

    private fun patient(id: String) = """{"resourceType":"Patient","id":"$id"}"""

    private fun observation(id: String) = """{"resourceType":"Observation","id":"$id","status":"final","subject":{"reference":"Patient/p1"}}"""

    private fun <T : IBaseResource> searchAll(
        repo: IgStandardRepository,
        type: Class<T>,
    ): List<IBaseResource> {
        val bundle = repo.search(Bundle::class.java, type, Searches.builder().build())
        return BundleUtil.toListOfResources(fhirContext, bundle)
    }

    private fun <T : IBaseResource> idsOf(
        repo: IgStandardRepository,
        type: Class<T>,
    ): Set<String> = searchAll(repo, type).map { it.idElement.idPart }.toSet()

    @Test
    fun `a flat-layout root that is a symlink is scanned`() {
        val real = tempDir.resolve("real")
        write(real.resolve("p1.json"), patient("p1"))
        write(real.resolve("o1.json"), observation("o1"))
        val link = symlinkOrSkip(tempDir.resolve("link"), real)

        val repo = IgStandardRepository(fhirContext, link)

        assertEquals(setOf("o1"), idsOf(repo, Observation::class.java))
        assertEquals(setOf("p1"), idsOf(repo, Patient::class.java))
    }

    @Test
    fun `a per-type folder that is a symlink is scanned`() {
        val root = tempDir.resolve("data")
        write(root.resolve("patient/p1.json"), patient("p1"))
        val outside = tempDir.resolve("outside-observations")
        write(outside.resolve("o1.json"), observation("o1"))
        symlinkOrSkip(root.resolve("observation"), outside)

        val repo = IgStandardRepository(fhirContext, root)

        assertEquals(setOf("o1"), idsOf(repo, Observation::class.java))
        assertEquals(setOf("p1"), idsOf(repo, Patient::class.java))
    }

    @Test
    fun `a per-type root that is a symlink is scanned`() {
        // The walk starts at link/observation, whose last part is not a link: this always worked.
        val real = tempDir.resolve("real")
        write(real.resolve("patient/p1.json"), patient("p1"))
        write(real.resolve("observation/o1.json"), observation("o1"))
        val link = symlinkOrSkip(tempDir.resolve("link"), real)

        assertEquals(setOf("o1"), idsOf(IgStandardRepository(fhirContext, link), Observation::class.java))
    }

    @Test
    fun `source paths of scanned resources stay under the folder as given, not the link target`() {
        val real = tempDir.resolve("real")
        write(real.resolve("nested/o1.json"), observation("o1"))
        val link = symlinkOrSkip(tempDir.resolve("link"), real)

        val found = searchAll(IgStandardRepository(fhirContext, link), Observation::class.java).single()

        // The tag must match paths built from the root (read, update and the resource cache use those).
        assertEquals(link.resolve("nested").resolve("o1.json"), found.getUserData(IgStandardRepository.SOURCE_PATH_TAG))
    }

    @Test
    fun `a symlinked subfolder inside a symlinked root is still not followed`() {
        val real = tempDir.resolve("real")
        write(real.resolve("p1.json"), patient("p1"))
        val outside = tempDir.resolve("outside")
        write(outside.resolve("p2.json"), patient("p2"))
        symlinkOrSkip(real.resolve("more"), outside)
        val link = symlinkOrSkip(tempDir.resolve("link"), real)

        assertEquals(setOf("p1"), idsOf(IgStandardRepository(fhirContext, link), Patient::class.java))
    }

    @Test
    fun `a dangling symlinked per-type folder gives no resources and no exception`() {
        val root = tempDir.resolve("data")
        write(root.resolve("patient/p1.json"), patient("p1"))
        symlinkOrSkip(root.resolve("observation"), tempDir.resolve("gone"))

        val repo = IgStandardRepository(fhirContext, root)

        assertTrue(idsOf(repo, Observation::class.java).isEmpty())
    }

    @Test
    fun `a category folder that is a symlink is scanned`() {
        // vocabulary -> elsewhere; the walk starts at root/vocabulary/valueset, so this always worked.
        val root = tempDir.resolve("input")
        val elsewhere = tempDir.resolve("elsewhere")
        write(elsewhere.resolve("valueset/vs1.json"), """{"resourceType":"ValueSet","id":"vs1","url":"http://example.org/vs1"}""")
        symlinkOrSkip(root.resolve("vocabulary"), elsewhere)

        assertEquals(setOf("vs1"), idsOf(IgStandardRepository(fhirContext, root), ValueSet::class.java))
    }

    @Test
    fun `a non-symlink directory is scanned without calling toRealPath`() {
        val real = tempDir.resolve("normal")
        write(real.resolve("p1.json"), patient("p1"))
        val proxyPath = pathRejectingToRealPath(real)

        val repo =
            object : IgStandardRepository(fhirContext, real) {
                override fun <T : IBaseResource> directoryForResource(
                    resourceType: Class<T>,
                    igRepositoryCompartment: IgStandardRepositoryCompartment,
                ): Path = proxyPath
            }

        assertEquals(setOf("p1"), idsOf(repo, Patient::class.java))
    }

    private fun pathRejectingToRealPath(delegate: Path): Path {
        val realFs = delegate.fileSystem
        val realProvider = realFs.provider()
        lateinit var proxyPath: Path

        fun unwrap(arg: Any?): Any? = if (arg === proxyPath) delegate else arg

        fun invokeUnwrapping(
            target: Any,
            method: java.lang.reflect.Method,
            args: Array<out Any?>?,
        ): Any? {
            val unwrapped = args?.map(::unwrap)?.toTypedArray() ?: emptyArray()
            return try {
                method.invoke(target, *unwrapped)
            } catch (e: InvocationTargetException) {
                throw e.cause ?: e
            }
        }

        val provider =
            mock(FileSystemProvider::class.java) { invocation ->
                invokeUnwrapping(realProvider, invocation.method, invocation.rawArguments)
            }
        val fs =
            mock(FileSystem::class.java) { invocation ->
                if (invocation.method.name == "provider") {
                    provider
                } else {
                    invokeUnwrapping(realFs, invocation.method, invocation.rawArguments)
                }
            }
        proxyPath =
            Proxy.newProxyInstance(
                Path::class.java.classLoader,
                arrayOf(Path::class.java),
            ) { _, method, args ->
                when (method.name) {
                    "toRealPath" -> throw UnsupportedOperationException("toRealPath() must not be called for a non-symlink directory")
                    "getFileSystem" -> fs
                    "equals" -> args?.get(0) === proxyPath || delegate == args?.get(0)
                    "hashCode" -> delegate.hashCode()
                    "toString" -> delegate.toString()
                    else -> invokeUnwrapping(delegate, method, args)
                }
            } as Path
        return proxyPath
    }

    // -----------------------------------------------------------------------
    // autoDetect follows links (Files.exists / Files.list / Files.isDirectory follow by default)
    // -----------------------------------------------------------------------

    @Test
    fun `autoDetect gives the same conventions through a symlinked root`() {
        val real = tempDir.resolve("real")
        write(real.resolve("tests/patient/p1.json"), patient("p1"))
        write(real.resolve("vocabulary/valueset/valueset-vs1.json"), """{"resourceType":"ValueSet","id":"x"}""")
        val link = symlinkOrSkip(tempDir.resolve("link"), real)

        val expected = IgStandardConventions.autoDetect(real)
        assertEquals(IgStandardConventions.CategoryLayout.DIRECTORY_PER_CATEGORY, expected.categoryLayout)
        assertEquals(IgStandardConventions.FhirTypeLayout.DIRECTORY_PER_TYPE, expected.typeLayout)
        assertEquals(expected, IgStandardConventions.autoDetect(link))
    }

    @Test
    fun `autoDetect gives the same conventions through symlinked category and type folders`() {
        val real = tempDir.resolve("real")
        write(real.resolve("tests/patient/p1.json"), patient("p1"))
        val expected = IgStandardConventions.autoDetect(real)

        val root = tempDir.resolve("root")
        val testsElsewhere = tempDir.resolve("tests-elsewhere")
        write(testsElsewhere.resolve("observation/o1.json"), observation("o1"))
        symlinkOrSkip(testsElsewhere.resolve("patient"), real.resolve("tests/patient"))
        symlinkOrSkip(root.resolve("tests"), testsElsewhere)

        assertEquals(expected, IgStandardConventions.autoDetect(root))
    }
}
