package org.opencds.cqf.cql.ls.server.repository.ig.standard

import ca.uhn.fhir.context.FhirContext
import ca.uhn.fhir.model.api.IQueryParameterType
import ca.uhn.fhir.rest.param.TokenParam
import ca.uhn.fhir.rest.server.exceptions.ResourceNotFoundException
import ca.uhn.fhir.util.BundleUtil
import com.google.common.collect.ImmutableMultimap
import com.google.common.collect.Multimap
import org.hl7.fhir.instance.model.api.IBaseBundle
import org.hl7.fhir.instance.model.api.IBaseResource
import org.hl7.fhir.r4.model.Bundle
import org.hl7.fhir.r4.model.ValueSet
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.opencds.cqf.cql.ls.server.utility.symlinkOrSkip
import org.opencds.cqf.fhir.utility.Ids
import org.opencds.cqf.fhir.utility.search.Searches
import java.nio.file.Files
import java.nio.file.Path

/**
 * Tests for [FederatedTerminologyRepo].
 *
 * Each test creates minimal `vocabulary/valueset/` directory trees under @TempDir
 * so tests run entirely on the local filesystem without needing classpath fixtures.
 */
class FederatedTerminologyRepoTest {
    private val fhirContext: FhirContext = FhirContext.forR4Cached()

    @TempDir
    lateinit var tempDir: Path

    private lateinit var projectA: Path
    private lateinit var projectB: Path

    @BeforeEach
    fun setup() {
        projectA = tempDir.resolve("projectA").also { Files.createDirectories(it) }
        projectB = tempDir.resolve("projectB").also { Files.createDirectories(it) }
    }

    // -----------------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------------

    /** Creates `{projectRoot}/vocabulary/valueset/{id}.json` with a minimal ValueSet. */
    private fun writeValueSet(
        projectRoot: Path,
        id: String,
        url: String = "http://example.org/$id",
    ) {
        val vsDir = projectRoot.resolve("vocabulary/valueset")
        Files.createDirectories(vsDir)
        vsDir.resolve("$id.json").toFile().writeText(
            """{"resourceType":"ValueSet","id":"$id","url":"$url"}""",
        )
    }

    private fun searchById(
        repo: FederatedTerminologyRepo,
        id: String,
    ): List<ValueSet> {
        val result = repo.search(Bundle::class.java, ValueSet::class.java, Searches.byId(id))
        @Suppress("UNCHECKED_CAST")
        return BundleUtil.toListOfResources(fhirContext, result) as List<ValueSet>
    }

    // -----------------------------------------------------------------------
    // search: first project has the ValueSet
    // -----------------------------------------------------------------------

    @Test
    fun search_primaryProjectHasValueSet_returnsIt() {
        writeValueSet(projectA, "VS1")

        val repo = FederatedTerminologyRepo.fromInputPaths(fhirContext, listOf(projectA, projectB))
        val results = searchById(repo, "VS1")

        assertEquals(1, results.size)
        assertEquals("VS1", results.first().idElement.idPart)
    }

    // -----------------------------------------------------------------------
    // search: only second project has the ValueSet (federation falls through)
    // -----------------------------------------------------------------------

    @Test
    fun search_onlySecondProjectHasValueSet_returnsIt() {
        writeValueSet(projectB, "VS2")

        val repo = FederatedTerminologyRepo.fromInputPaths(fhirContext, listOf(projectA, projectB))
        val results = searchById(repo, "VS2")

        assertEquals(1, results.size)
        assertEquals("VS2", results.first().idElement.idPart)
    }

    // -----------------------------------------------------------------------
    // search: both projects have a ValueSet with the same id (first wins)
    // -----------------------------------------------------------------------

    @Test
    fun search_bothProjectsHaveSameId_firstWins() {
        writeValueSet(projectA, "VSShared", url = "http://example.org/A")
        writeValueSet(projectB, "VSShared", url = "http://example.org/B")

        val repo = FederatedTerminologyRepo.fromInputPaths(fhirContext, listOf(projectA, projectB))
        val results = searchById(repo, "VSShared")

        assertEquals(1, results.size)
        assertEquals("http://example.org/A", results.first().url)
    }

    // -----------------------------------------------------------------------
    // search: no project has the ValueSet → empty bundle, no exception
    // -----------------------------------------------------------------------

    @Test
    fun search_noProjectHasValueSet_returnsEmptyBundle() {
        val repo = FederatedTerminologyRepo.fromInputPaths(fhirContext, listOf(projectA, projectB))
        val results = searchById(repo, "DoesNotExist")

        assertTrue(results.isEmpty())
    }

    // -----------------------------------------------------------------------
    // search: empty delegate list → empty bundle via fallback constructor
    // -----------------------------------------------------------------------

    @Test
    fun search_emptyDelegateList_returnsEmptyBundle() {
        val repo = FederatedTerminologyRepo.fromInputPaths(fhirContext, emptyList())
        val result = repo.search(Bundle::class.java, ValueSet::class.java, Searches.byId("Any"))

        assertNotNull(result)
        assertTrue(BundleUtil.toListOfResources(fhirContext, result).isEmpty())
    }

    // -----------------------------------------------------------------------
    // read: second project has the resource
    // -----------------------------------------------------------------------

    @Test
    fun read_secondProjectHasValueSet_returnsIt() {
        writeValueSet(projectB, "VS-READ")

        val repo = FederatedTerminologyRepo.fromInputPaths(fhirContext, listOf(projectA, projectB))
        val vs = repo.read(ValueSet::class.java, Ids.newId(ValueSet::class.java, "VS-READ"), null)

        assertNotNull(vs)
        assertEquals("VS-READ", vs.idElement.idPart)
    }

    // -----------------------------------------------------------------------
    // read: resource not in any project → ResourceNotFoundException
    // -----------------------------------------------------------------------

    @Test
    fun read_resourceNotInAnyProject_throwsResourceNotFoundException() {
        val repo = FederatedTerminologyRepo.fromInputPaths(fhirContext, listOf(projectA, projectB))

        assertThrows(ResourceNotFoundException::class.java) {
            repo.read(ValueSet::class.java, Ids.newId(ValueSet::class.java, "DoesNotExist"), null)
        }
    }

    // -----------------------------------------------------------------------
    // delegates list matches inputPaths (construction sanity check)
    // -----------------------------------------------------------------------

    @Test
    fun constructor_createsDelegateForEachValidPath() {
        writeValueSet(projectA, "dummy") // ensure vocabulary dir exists for convention detection
        writeValueSet(projectB, "dummy")

        val repo = FederatedTerminologyRepo.fromInputPaths(fhirContext, listOf(projectA, projectB))
        assertEquals(2, repo.delegates.size)
    }

    // -----------------------------------------------------------------------
    // delegates constructor: explicit delegate is searched before workspace delegates
    // -----------------------------------------------------------------------

    @Test
    fun delegates_explicitDelegateSearchedBeforeWorkspaceDelegates() {
        writeValueSet(projectA, "VS-SHARED", "http://example.org/explicit")
        writeValueSet(projectB, "VS-SHARED", "http://example.org/workspace")
        val explicit = IgStandardRepository(fhirContext, projectA)
        val workspace = FederatedTerminologyRepo.createDelegates(fhirContext, listOf(projectB))

        val repo = FederatedTerminologyRepo(fhirContext, listOf(explicit) + workspace)
        val results = searchById(repo, "VS-SHARED")

        assertEquals(1, results.size)
        assertEquals("http://example.org/explicit", results.first().url)
    }

    @Test
    fun delegates_fallsBackToWorkspaceWhenExplicitHasNoMatch() {
        writeValueSet(projectA, "OTHER")
        writeValueSet(projectB, "ONLY-IN-WORKSPACE")
        val explicit = IgStandardRepository(fhirContext, projectA)
        val workspace = FederatedTerminologyRepo.createDelegates(fhirContext, listOf(projectB))

        val repo = FederatedTerminologyRepo(fhirContext, listOf(explicit) + workspace)

        assertEquals(1, searchById(repo, "ONLY-IN-WORKSPACE").size)
    }

    // -----------------------------------------------------------------------
    // IgStandardRepository rooted directly at a plain folder of ValueSet JSON
    // -----------------------------------------------------------------------

    @Test
    fun plainFolderOfValueSets_isFoundByIgStandardRepository() {
        val plain = tempDir.resolve("plain").also { Files.createDirectories(it) }
        plain.resolve("vs1.json").toFile().writeText(
            """{"resourceType":"ValueSet","id":"vs1","url":"http://example.org/ValueSet/vs1"}""",
        )

        val repo = IgStandardRepository(fhirContext, plain)
        val result =
            repo.search(
                Bundle::class.java,
                ValueSet::class.java,
                Searches.byUrl("http://example.org/ValueSet/vs1"),
            )

        assertEquals(1, BundleUtil.toListOfResources(fhirContext, result).size)
    }

    // -----------------------------------------------------------------------
    // _id searches must not change the caller's multimap
    // -----------------------------------------------------------------------

    @Test
    fun igStandardSearch_doesNotRemoveIdFromCallersMultimap() {
        writeValueSet(projectA, "VS1")
        val params = Searches.byId("VS1")!!

        IgStandardRepository(fhirContext, projectA).search(Bundle::class.java, ValueSet::class.java, params)

        assertTrue(params.containsKey("_id"), "caller's multimap lost _id: $params")
    }

    @Test
    fun federatedSearch_doesNotRemoveIdFromCallersMultimap() {
        writeValueSet(projectA, "OTHER")
        writeValueSet(projectB, "VS1")
        val params = Searches.byId("VS1")!!

        FederatedTerminologyRepo.fromInputPaths(fhirContext, listOf(projectA, projectB))
            .search(Bundle::class.java, ValueSet::class.java, params)

        assertTrue(params.containsKey("_id"), "caller's multimap lost _id: $params")
    }

    @Test
    fun search_idMatchesOneOfTwoInSecondProject_returnsExactlyOne() {
        // Before the fix, project A's miss emptied the multimap and B returned both ValueSets.
        writeValueSet(projectA, "OTHER")
        writeValueSet(projectB, "VS-ONE")
        writeValueSet(projectB, "VS-TWO")

        val repo = FederatedTerminologyRepo.fromInputPaths(fhirContext, listOf(projectA, projectB))
        val results = searchById(repo, "VS-ONE")

        assertEquals(listOf("VS-ONE"), results.map { it.idElement.idPart })
    }

    @Test
    fun search_idExistsNowhereWithValueSetsInBothProjects_returnsEmptyBundle() {
        // Before the fix, the fallback re-searched the first delegate with an emptied multimap
        // and returned every ValueSet in it.
        writeValueSet(projectA, "VS-A")
        writeValueSet(projectB, "VS-B")

        val repo = FederatedTerminologyRepo.fromInputPaths(fhirContext, listOf(projectA, projectB))
        val result = repo.search(Bundle::class.java, ValueSet::class.java, Searches.byId("DoesNotExist"))

        assertEquals("searchset", result.type.toCode())
        assertTrue(BundleUtil.toListOfResources(fhirContext, result).isEmpty())
    }

    @Test
    fun search_unmodifiableMultimap_doesNotThrow() {
        writeValueSet(projectA, "OTHER")
        writeValueSet(projectB, "VS1")
        val params = ImmutableMultimap.of<String, List<IQueryParameterType>>("_id", listOf(TokenParam("VS1")))

        val repo = FederatedTerminologyRepo.fromInputPaths(fhirContext, listOf(projectA, projectB))
        val result = repo.search(Bundle::class.java, ValueSet::class.java, params)

        assertEquals(1, BundleUtil.toListOfResources(fhirContext, result).size)
    }

    // -----------------------------------------------------------------------
    // null searchParameters
    // -----------------------------------------------------------------------

    private val noParams: Multimap<String, List<IQueryParameterType>>? = null

    @Test
    fun search_nullSearchParameters_returnsAllWithoutNpe() {
        writeValueSet(projectA, "VS-A")
        writeValueSet(projectB, "VS-B")

        val repo = FederatedTerminologyRepo.fromInputPaths(fhirContext, listOf(projectA, projectB))
        val result = repo.search(Bundle::class.java, ValueSet::class.java, noParams, null)

        // First non-empty delegate wins.
        assertEquals(listOf("VS-A"), BundleUtil.toListOfResources(fhirContext, result).map { it.idElement.idPart })
    }

    @Test
    fun search_nullSearchParametersAndNoMatch_returnsEmptyBundle() {
        val repo = FederatedTerminologyRepo.fromInputPaths(fhirContext, listOf(projectA, projectB))
        val result = repo.search(Bundle::class.java, ValueSet::class.java, noParams, null)

        assertTrue(BundleUtil.toListOfResources(fhirContext, result).isEmpty())
    }

    // -----------------------------------------------------------------------
    // A bad file in one delegate's folder doesn't stop the federation
    // -----------------------------------------------------------------------

    @Test
    fun search_unparseableFileInFirstProject_stillFindsValueSets() {
        writeValueSet(projectA, "VS-A")
        projectA.resolve("vocabulary/valueset/package.json").toFile().writeText("""{"name":"x","version":"1.0.0"}""")
        projectA.resolve("vocabulary/valueset/broken.json").toFile().writeText("""{"resourceType":"ValueSet",""")
        writeValueSet(projectB, "VS-B")

        val repo = FederatedTerminologyRepo.fromInputPaths(fhirContext, listOf(projectA, projectB))

        assertEquals(1, searchById(repo, "VS-A").size)
        assertEquals(1, searchById(repo, "VS-B").size)
    }

    // -----------------------------------------------------------------------
    // search: a delegate that throws is skipped, as read() does
    // -----------------------------------------------------------------------

    /** An [IgStandardRepository] whose search always throws, e.g. a scan that hits an unexpected error. */
    private class ThrowingSearchRepo(
        fhirContext: FhirContext,
        root: Path,
    ) : IgStandardRepository(fhirContext, root) {
        var searchCalls = 0

        override fun <B : IBaseBundle, T : IBaseResource> search(
            bundleType: Class<B>,
            resourceType: Class<T>,
            searchParameters: Multimap<String, List<IQueryParameterType>>?,
            headers: Map<String, String>?,
        ): B {
            searchCalls++
            throw IllegalStateException("simulated search failure")
        }
    }

    @Test
    fun search_firstDelegateThrows_returnsSecondDelegatesMatch() {
        writeValueSet(projectA, "VS1")
        writeValueSet(projectB, "VS1")
        val throwing = ThrowingSearchRepo(fhirContext, projectA)

        val repo = FederatedTerminologyRepo(fhirContext, listOf(throwing, IgStandardRepository(fhirContext, projectB)))
        val results = searchById(repo, "VS1")

        assertEquals(1, throwing.searchCalls)
        assertEquals(listOf("VS1"), results.map { it.idElement.idPart })
    }

    @Test
    fun search_allDelegatesThrow_returnsEmptySearchsetBundle() {
        writeValueSet(projectA, "VS1")
        writeValueSet(projectB, "VS1")
        val first = ThrowingSearchRepo(fhirContext, projectA)
        val second = ThrowingSearchRepo(fhirContext, projectB)

        val repo = FederatedTerminologyRepo(fhirContext, listOf(first, second))
        val result = repo.search(Bundle::class.java, ValueSet::class.java, Searches.byId("VS1"))

        assertEquals(1, first.searchCalls)
        assertEquals(1, second.searchCalls)
        assertEquals(Bundle.BundleType.SEARCHSET, result.type)
        assertTrue(result.entry.isEmpty())
    }

    // -----------------------------------------------------------------------
    // A workspace project whose value set folder is a symbolic link
    // -----------------------------------------------------------------------

    @Test
    fun search_valueSetFolderIsSymlink_findsValueSet() {
        val shared = tempDir.resolve("shared-valuesets")
        Files.createDirectories(shared)
        shared.resolve("VS-LINKED.json").toFile().writeText(
            """{"resourceType":"ValueSet","id":"VS-LINKED","url":"http://example.org/VS-LINKED"}""",
        )
        symlinkOrSkip(projectA.resolve("vocabulary/valueset"), shared)

        val repo = FederatedTerminologyRepo.fromInputPaths(fhirContext, listOf(projectA))

        assertEquals(listOf("VS-LINKED"), searchById(repo, "VS-LINKED").map { it.idElement.idPart })
        val byUrl = repo.search(Bundle::class.java, ValueSet::class.java, Searches.byUrl("http://example.org/VS-LINKED"))
        assertEquals(1, BundleUtil.toListOfResources(fhirContext, byUrl).size)
    }
}
