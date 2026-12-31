package org.opencds.cqf.cql.ls.server.repository.ig.standard

import ca.uhn.fhir.context.FhirContext
import ca.uhn.fhir.model.api.IQueryParameterType
import ca.uhn.fhir.parser.DataFormatException
import ca.uhn.fhir.parser.IParser
import ca.uhn.fhir.repository.IRepository
import ca.uhn.fhir.rest.api.EncodingEnum
import ca.uhn.fhir.rest.api.MethodOutcome
import ca.uhn.fhir.rest.param.TokenParam
import ca.uhn.fhir.rest.server.exceptions.ForbiddenOperationException
import ca.uhn.fhir.rest.server.exceptions.ResourceNotFoundException
import ca.uhn.fhir.rest.server.exceptions.UnclassifiedServerFailureException
import ca.uhn.fhir.util.BundleBuilder
import com.google.common.cache.CacheBuilder
import com.google.common.collect.ArrayListMultimap
import com.google.common.collect.BiMap
import com.google.common.collect.ImmutableBiMap
import com.google.common.collect.ImmutableMap
import com.google.common.collect.Multimap
import org.hl7.fhir.instance.model.api.IBaseBundle
import org.hl7.fhir.instance.model.api.IBaseParameters
import org.hl7.fhir.instance.model.api.IBaseResource
import org.hl7.fhir.instance.model.api.IIdType
import org.opencds.cqf.fhir.utility.Ids
import org.opencds.cqf.fhir.utility.matcher.ResourceMatcher
import org.opencds.cqf.fhir.utility.repository.IRepositoryOperationProvider
import org.opencds.cqf.fhir.utility.repository.Repositories
import org.slf4j.LoggerFactory
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.ConcurrentHashMap

open class IgStandardRepository : IRepository {
    companion object {
        private val log = LoggerFactory.getLogger(IgStandardRepository::class.java)

        const val SOURCE_PATH_TAG = "sourcePath"
        const val EXTERNAL_DIRECTORY = "external"
        const val FHIR_COMPARTMENT_HEADER = "X-FHIR-Compartment"

        val CATEGORY_DIRECTORIES: Map<IgStandardResourceCategory, String> =
            ImmutableMap.builder<IgStandardResourceCategory, String>()
                .put(IgStandardResourceCategory.CONTENT, "resources")
                .put(IgStandardResourceCategory.DATA, "tests")
                .put(IgStandardResourceCategory.TERMINOLOGY, "vocabulary")
                .build()

        val FILE_EXTENSIONS: BiMap<EncodingEnum, String> =
            ImmutableBiMap.builder<EncodingEnum, String>()
                .put(EncodingEnum.JSON, "json")
                .put(EncodingEnum.XML, "xml")
                .put(EncodingEnum.RDF, "rdf")
                .build()

        private fun parserForEncoding(
            fhirContext: FhirContext,
            encodingEnum: EncodingEnum,
        ): IParser {
            return when (encodingEnum) {
                EncodingEnum.JSON -> fhirContext.newJsonParser()
                EncodingEnum.XML -> fhirContext.newXmlParser()
                EncodingEnum.RDF -> fhirContext.newRDFParser()
                else -> throw IllegalArgumentException("NDJSON is not supported")
            }
        }
    }

    private val fhirContext: FhirContext
    private val root: Path
    private val conventions: IgStandardConventions
    private val encodingBehavior: IgStandardEncodingBehavior
    private val resourceMatcher: ResourceMatcher
    private var operationProvider: IRepositoryOperationProvider?

    /**
     * When true, a directory scan logs and skips a file it can't read instead of failing (see
     * [readForScan]). Off by default, so a scan is strict: skipping a bad patient data file could
     * change a clinical answer (a patient whose only Observation is malformed would get
     * `exists([Observation])` = false instead of an error). Turn it on only for terminology
     * repositories, where one bad file in a value set folder shouldn't hide the others.
     */
    val skipUnreadableFiles: Boolean

    private val resourceCache =
        CacheBuilder.newBuilder()
            .concurrencyLevel(10)
            .maximumSize(500)
            .build<Path, IBaseResource>()

    /**
     * Caches the full result of a [readDirectoryForResourceType] scan, keyed by
     * (resource type, compartment). Prevents repeated [Files.walk] calls when
     * [search] is invoked multiple times for the same type (e.g. ValueSet lookups
     * during terminology expansion across many patients). Invalidated by [clearCache].
     */
    private val typeResourceCache =
        ConcurrentHashMap<Pair<Class<*>, IgStandardRepositoryCompartment>, Map<IIdType, IBaseResource>>()

    /**
     * Creates a new IgRepository with auto-detected conventions and default encoding behavior.
     * See [skipUnreadableFiles] (default false: scans are strict). [JvmOverloads] keeps the
     * two-argument JVM constructor for code compiled against earlier versions.
     */
    @JvmOverloads
    constructor(fhirContext: FhirContext, root: Path, skipUnreadableFiles: Boolean = false) :
        this(
            fhirContext,
            root,
            IgStandardConventions.autoDetect(root),
            IgStandardEncodingBehavior.DEFAULT,
            null,
            skipUnreadableFiles,
        )

    /** See [skipUnreadableFiles] (default false: scans are strict). [JvmOverloads]: as above. */
    @JvmOverloads
    constructor(
        fhirContext: FhirContext,
        root: Path,
        conventions: IgStandardConventions,
        encodingBehavior: IgStandardEncodingBehavior,
        operationProvider: IRepositoryOperationProvider?,
        skipUnreadableFiles: Boolean = false,
    ) {
        this.fhirContext = requireNotNull(fhirContext) { "fhirContext cannot be null" }
        this.root = requireNotNull(root) { "root cannot be null" }
        this.conventions = requireNotNull(conventions) { "conventions is required" }
        this.encodingBehavior = requireNotNull(encodingBehavior) { "encodingBehavior is required" }
        this.resourceMatcher = Repositories.getResourceMatcher(this.fhirContext)
        this.operationProvider = operationProvider
        this.skipUnreadableFiles = skipUnreadableFiles
    }

    fun setOperationProvider(operationProvider: IRepositoryOperationProvider) {
        this.operationProvider = operationProvider
    }

    fun clearCache() {
        resourceCache.invalidateAll()
        typeResourceCache.clear()
    }

    private fun isExternalPath(path: Path): Boolean = path.parent != null && path.parent.toString().lowercase().endsWith(EXTERNAL_DIRECTORY)

    protected open fun <T : IBaseResource, I : IIdType> preferredPathForResource(
        resourceType: Class<T>,
        id: I,
        igRepositoryCompartment: IgStandardRepositoryCompartment,
    ): Path {
        val directory = directoryForResource(resourceType, igRepositoryCompartment)
        val fileName = fileNameForResource(resourceType.simpleName, id.idPart, encodingBehavior.preferredEncoding)
        return directory.resolve(fileName)
    }

    protected open fun <T : IBaseResource, I : IIdType> potentialPathsForResource(
        resourceType: Class<T>,
        id: I,
        igRepositoryCompartment: IgStandardRepositoryCompartment,
    ): List<Path> {
        val directory = directoryForResource(resourceType, igRepositoryCompartment)
        val potentialDirectories =
            buildList {
                add(directory)
                if (IgStandardResourceCategory.forType(resourceType.simpleName) == IgStandardResourceCategory.TERMINOLOGY) {
                    add(directory.resolve(EXTERNAL_DIRECTORY))
                }
            }
        return potentialDirectories.flatMap { dir ->
            FILE_EXTENSIONS.keys.map { encoding ->
                dir.resolve(fileNameForResource(resourceType.simpleName, id.idPart, encoding))
            }
        }
    }

    protected open fun fileNameForResource(
        resourceType: String,
        resourceId: String,
        encoding: EncodingEnum,
    ): String {
        val name = "$resourceId.${FILE_EXTENSIONS[encoding]}"
        return if (IgStandardConventions.FilenameMode.ID_ONLY == conventions.filenameMode) {
            name
        } else {
            "$resourceType-$name"
        }
    }

    protected open fun <T : IBaseResource> directoryForCategory(
        resourceType: Class<T>,
        igStandardRepositoryCompartment: IgStandardRepositoryCompartment,
    ): Path {
        if (conventions.categoryLayout == IgStandardConventions.CategoryLayout.FLAT) {
            return root
        }

        val category = IgStandardResourceCategory.forType(resourceType.simpleName)
        val directory =
            requireNotNull(CATEGORY_DIRECTORIES[category]) {
                "No directory configured for category: $category"
            }
        val categoryPath = root.resolve(directory)

        if (conventions.compartmentLayout == IgStandardConventions.CompartmentLayout.DIRECTORY_PER_COMPARTMENT &&
            !igStandardRepositoryCompartment.isEmpty()
        ) {
            if (category == IgStandardResourceCategory.DATA) {
                return categoryPath.resolve(pathForCompartment(igStandardRepositoryCompartment))
            }
        }

        return categoryPath
    }

    protected open fun <T : IBaseResource> directoryForResource(
        resourceType: Class<T>,
        igRepositoryCompartment: IgStandardRepositoryCompartment,
    ): Path {
        val directory = directoryForCategory(resourceType, igRepositoryCompartment)
        if (conventions.typeLayout == IgStandardConventions.FhirTypeLayout.FLAT) {
            return directory
        }
        return directory.resolve(resourceType.simpleName.lowercase())
    }

    protected open fun readResource(path: Path): IBaseResource? {
        log.debug("IgStandardRepository.readResource - Attempting to read resource from path: {}", path)
        val file = path.toFile()
        if (!file.exists()) {
            log.debug("IgStandardRepository.readResource - Didn't find file")
            return null
        }

        val extension =
            fileExtension(path) ?: run {
                log.debug("IgStandardRepository.readResource - Extension check failed")
                return null
            }

        val encoding = FILE_EXTENSIONS.inverse()[extension] ?: return null

        return try {
            val s = path.toFile().readText(Charsets.UTF_8)
            val resource = parserForEncoding(fhirContext, encoding).parseResource(s)
            resource.setUserData(SOURCE_PATH_TAG, path)
            IgStandardCqlContent.loadCqlContent(resource, path.parent)
            log.debug("IgStandardRepository.readResource - Returning resource: {}", resource)
            resource
        } catch (e: FileNotFoundException) {
            null
        } catch (e: DataFormatException) {
            throw ResourceNotFoundException("Found empty or invalid content at path $path")
        } catch (e: IOException) {
            throw UnclassifiedServerFailureException(500, "Unable to read resource from path $path")
        }
    }

    protected open fun cachedReadResource(path: Path): IBaseResource? {
        val cached = resourceCache.getIfPresent(path)
        if (cached != null) {
            log.debug("IgStandardRepository.cachedReadResource - Returning cached resource: {}", cached)
            return cached
        }
        val resource = readResource(path)
        if (resource != null) {
            resourceCache.put(path, resource)
        }
        log.debug("IgStandardRepository.cachedReadResource - Returning freshly loaded resource: {}", resource)
        return resource
    }

    protected open fun encodingForPath(path: Path): EncodingEnum? = FILE_EXTENSIONS.inverse()[fileExtension(path)]

    protected open fun <T : IBaseResource> writeResource(
        resource: T,
        path: Path,
    ) {
        try {
            val encoding = encodingForPath(path) ?: return
            path.parent?.toFile()?.mkdirs()
            FileOutputStream(path.toFile()).use { stream ->
                val result =
                    parserForEncoding(fhirContext, encoding)
                        .setPrettyPrint(true)
                        .encodeResourceToString(resource)
                stream.write(result.toByteArray())
                resource.setUserData(SOURCE_PATH_TAG, path)
                resourceCache.put(path, resource)
            }
        } catch (e: Exception) {
            when (e) {
                is IOException, is SecurityException ->
                    throw UnclassifiedServerFailureException(500, "Unable to write resource to path $path")
                else -> throw e
            }
        }
    }

    private fun fileExtension(path: Path): String? {
        val name = path.fileName.toString()
        val lastPeriod = name.lastIndexOf(".")
        if (lastPeriod == -1) return null
        return name.substring(lastPeriod + 1).lowercase()
    }

    private fun acceptByFileExtension(path: Path): Boolean {
        val extension = fileExtension(path) ?: return false
        return FILE_EXTENSIONS.containsValue(extension)
    }

    private fun acceptByFileExtensionAndPrefix(
        path: Path,
        prefix: String,
    ): Boolean {
        if (!acceptByFileExtension(path)) return false
        return path.fileName.toString().lowercase().startsWith(prefix.lowercase() + "-")
    }

    /**
     * Reads one file during a directory scan.
     *
     * By default ([skipUnreadableFiles] false) the scan is strict: an exception while reading
     * the file propagates and fails the whole scan, as it did before #184 (except that
     * directories are now skipped). This is what the patient data repository uses.
     *
     * With [skipUnreadableFiles] true (terminology repositories only), any [Exception] while
     * reading the file is logged and the file is skipped, so one bad file doesn't fail the whole
     * scan. Examples: a `package.json` or a half-edited resource, or a Library whose CQL
     * attachment path is invalid (`InvalidPathException` from `IgStandardCqlContent.loadCqlContent`).
     * [Error]s are not caught, on purpose: for example a `.rdf` file throws
     * `NoClassDefFoundError` because Jena isn't on the classpath (#187), and that still fails
     * the scan.
     *
     * In both modes, directories are filtered out before this is called, and reading a single
     * resource with [read] still throws. Unreadable subfolders encountered during traversal are
     * handled the same way in [collectResourceFiles]: skipped with a warning when
     * [skipUnreadableFiles] is true, or propagated otherwise.
     */
    private fun readForScan(path: Path): IBaseResource? {
        if (!skipUnreadableFiles) return cachedReadResource(path)
        return try {
            cachedReadResource(path)
        } catch (e: Exception) {
            log.warn("Skipping unreadable file during directory scan: {} ({})", path, e.message)
            null
        }
    }

    /**
     * Order used to pick the copy kept when two files in one scan have the same resource id:
     * the file nearest the scan folder (fewest path segments) first, then the first path in
     * string order. This makes the winner independent of the parallel scan order.
     */
    private val duplicateIdOrder: Comparator<IBaseResource> =
        compareBy<IBaseResource>(
            { (it.getUserData(SOURCE_PATH_TAG) as? Path)?.nameCount ?: Int.MAX_VALUE },
            { (it.getUserData(SOURCE_PATH_TAG) as? Path)?.toString() ?: "" },
        )

    /**
     * Scans the folder for [resourceClass] and returns its resources keyed by id.
     *
     * Two files with the same resource id (e.g. `vs.json` and an old copy in `archive/vs.json`)
     * can't both be kept. The scan logs a warning naming the id and both paths, and keeps the
     * file chosen by [duplicateIdOrder] (the one nearest the scan folder). This applies in both
     * modes; it is a warning, not an error.
     *
     * Symbolic links: the folder the scan starts at (the root, a category folder or a per-type
     * folder, depending on the layout) may be a link; if [Files.isSymbolicLink] is true it is
     * resolved with [Path.toRealPath] before walking, because `Files.walkFileTree` without
     * FOLLOW_LINKS yields only the link itself for a linked start folder. Each file found is
     * mapped back under the folder as given, so [SOURCE_PATH_TAG], log messages and the resource
     * cache use the same paths as [read] and [update]. Links to files inside the folder are read;
     * links to folders inside it are not followed (no FOLLOW_LINKS, so no loops). A dangling link
     * behaves like a missing folder.
     *
     * Unreadable subfolders: with [skipUnreadableFiles] true, traversal logs a warning and
     * continues past unreadable entries; otherwise the [IOException] fails the scan as a 500 error.
     */
    @Suppress("UNCHECKED_CAST")
    protected open fun <T : IBaseResource> readDirectoryForResourceType(
        resourceClass: Class<T>,
        igRepositoryCompartment: IgStandardRepositoryCompartment,
    ): Map<IIdType, T> {
        val cacheKey = Pair(resourceClass, igRepositoryCompartment)
        typeResourceCache[cacheKey]?.let { return it as Map<IIdType, T> }

        val path = directoryForResource(resourceClass, igRepositoryCompartment)
        // exists() follows links, so a dangling link is treated like a missing folder.
        if (!path.toFile().exists()) return emptyMap()

        val resources = ConcurrentHashMap<IIdType, T>()
        val resourceFileFilter: (Path) -> Boolean =
            when (conventions.filenameMode) {
                IgStandardConventions.FilenameMode.ID_ONLY -> ::acceptByFileExtension
                else -> { p -> acceptByFileExtensionAndPrefix(p, resourceClass.simpleName) }
            }

        try {
            val realPath =
                try {
                    if (Files.isSymbolicLink(path)) path.toRealPath() else path
                } catch (e: NoSuchFileException) {
                    // Removed (or the link target removed) since the exists() check: same as missing.
                    return emptyMap()
                }
            val files = collectResourceFiles(path, realPath, resourceFileFilter) ?: return emptyMap()
            files.parallelStream()
                .map { readForScan(it) }
                .filter { it != null }
                .map { it!! }
                .forEach { r ->
                    if (r.fhirType() != resourceClass.simpleName) return@forEach
                    if (!r.idElement.hasIdPart()) {
                        log.warn(
                            "Skipping {} resource with no id at path: {}",
                            r.fhirType(),
                            r.getUserData(SOURCE_PATH_TAG),
                        )
                        return@forEach
                    }
                    val id = r.idElement.toUnqualifiedVersionless()
                    val candidate = resourceClass.cast(r)
                    // compute is atomic per key, so concurrent duplicates are always seen.
                    var kept: T? = null
                    var ignored: T? = null
                    resources.compute(id) { _, existing ->
                        if (existing == null) {
                            candidate
                        } else {
                            val keepExisting = duplicateIdOrder.compare(existing, candidate) <= 0
                            kept = if (keepExisting) existing else candidate
                            ignored = if (keepExisting) candidate else existing
                            kept
                        }
                    }
                    ignored?.let { loser ->
                        log.warn(
                            "Duplicate resource id {} in directory scan: keeping {}, ignoring {}",
                            id.value,
                            kept?.getUserData(SOURCE_PATH_TAG),
                            loser.getUserData(SOURCE_PATH_TAG),
                        )
                    }
                }
        } catch (e: IOException) {
            throw UnclassifiedServerFailureException(500, "Unable to read resources from path: $path")
        }

        typeResourceCache[cacheKey] = resources
        return resources
    }

    private fun collectResourceFiles(
        path: Path,
        realPath: Path,
        resourceFileFilter: (Path) -> Boolean,
    ): List<Path>? {
        val collected = mutableListOf<Path>()
        var rootMissing = false

        fun mapBack(file: Path): Path = if (realPath == path) file else path.resolve(realPath.relativize(file))

        fun handleScanError(
            file: Path,
            exc: IOException,
        ): FileVisitResult {
            // Removed (or the link target removed) since the exists() check: same as missing.
            if (exc is NoSuchFileException && file == realPath) {
                rootMissing = true
                return FileVisitResult.TERMINATE
            }
            if (!skipUnreadableFiles) throw exc
            log.warn("Skipping unreadable path during directory scan: {} ({})", mapBack(file), exc.message)
            return FileVisitResult.CONTINUE
        }

        Files.walkFileTree(
            realPath,
            object : SimpleFileVisitor<Path>() {
                override fun visitFile(
                    file: Path,
                    attrs: BasicFileAttributes,
                ): FileVisitResult {
                    val mapped = mapBack(file)
                    // Check isRegularFile(mapped) rather than attrs.isRegularFile so symlinked
                    // files are still read while symlinked subfolders remain unfollowed.
                    if (Files.isRegularFile(mapped) && resourceFileFilter(mapped)) {
                        collected.add(mapped)
                    }
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(
                    file: Path,
                    exc: IOException,
                ): FileVisitResult = handleScanError(file, exc)

                override fun postVisitDirectory(
                    dir: Path,
                    exc: IOException?,
                ): FileVisitResult = if (exc != null) handleScanError(dir, exc) else FileVisitResult.CONTINUE
            },
        )
        return if (rootMissing) null else collected
    }

    override fun fhirContext(): FhirContext = fhirContext

    override fun <T : IBaseResource, I : IIdType> read(
        resourceType: Class<T>,
        id: I,
        headers: Map<String, String>?,
    ): T {
        requireNotNull(resourceType) { "resourceType cannot be null" }
        requireNotNull(id) { "id cannot be null" }
        log.debug("IgStandardRepository.read - Attempting to read resource [{}].", id)
        log.debug("IgStandardRepository.read - headers: {}", headers)

        val compartment = compartmentFrom(headers)
        val paths = potentialPathsForResource(resourceType, id, compartment)
        for (path in paths) {
            log.debug("IgStandardRepository.read - potentialPathsForResource path: {}", path)
            if (!Files.exists(path)) {
                log.debug("IgStandardRepository.read - File doesn't exist at [{}]. Continuing loop.", path)
                continue
            }

            val resource = cachedReadResource(path)
            if (resource != null) {
                log.debug("IgStandardRepository.read - Found resource [{}].", id)
                return validateResource(resourceType, resource, id)
            }
        }

        log.debug("IgStandardRepository.read - Unable to find resource [{}]. Throwing Exception", id)
        throw ResourceNotFoundException(id)
    }

    override fun <T : IBaseResource> create(
        resource: T,
        headers: Map<String, String>?,
    ): MethodOutcome {
        requireNotNull(resource) { "resource cannot be null" }
        requireNotNull(resource.idElement.idPart) { "resource id cannot be null" }

        val compartment = compartmentFrom(headers)
        val path = preferredPathForResource(resource.javaClass, resource.idElement, compartment)
        writeResource(resource, path)

        return MethodOutcome(resource.idElement, true)
    }

    private fun <T : IBaseResource> validateResource(
        resourceType: Class<T>,
        resource: IBaseResource,
        id: IIdType,
    ): T {
        val path = resource.getUserData(SOURCE_PATH_TAG) as? Path

        if (resourceType.simpleName != resource.fhirType()) {
            throw ResourceNotFoundException(
                "Expected to find a resource with type: ${resourceType.simpleName} at path: $path. " +
                    "Found resource with type ${resource.fhirType()} instead.",
            )
        }

        if (!resource.idElement.hasIdPart()) {
            throw ResourceNotFoundException(
                "Expected to find a resource with id: ${id.toUnqualifiedVersionless()} at path: $path. " +
                    "Found resource without an id instead.",
            )
        }

        if (id.idPart != resource.idElement.idPart) {
            throw ResourceNotFoundException(
                "Expected to find a resource with id: ${id.idPart} at path: $path. " +
                    "Found resource with an id ${resource.idElement.idPart} instead.",
            )
        }

        if (id.hasVersionIdPart() && id.versionIdPart != resource.idElement.versionIdPart) {
            throw ResourceNotFoundException(
                "Expected to find a resource with version: ${id.versionIdPart} at path: $path. " +
                    "Found resource with version ${resource.idElement.versionIdPart} instead.",
            )
        }

        return resourceType.cast(resource)
    }

    override fun <T : IBaseResource> update(
        resource: T,
        headers: Map<String, String>?,
    ): MethodOutcome {
        requireNotNull(resource) { "resource cannot be null" }
        requireNotNull(resource.idElement.idPart) { "resource id cannot be null" }

        val compartment = compartmentFrom(headers)
        val preferred = preferredPathForResource(resource.javaClass, resource.idElement, compartment)
        var actual = (resource.getUserData(SOURCE_PATH_TAG) as? Path) ?: preferred

        if (isExternalPath(actual)) {
            throw ForbiddenOperationException(
                "Unable to create or update: ${resource.idElement.toUnqualifiedVersionless()}. " +
                    "Resource is marked as external, and external resources are read-only.",
            )
        }

        if (preferred != actual &&
            encodingBehavior.preserveEncoding == IgStandardEncodingBehavior.PreserveEncoding.OVERWRITE_WITH_PREFERRED_ENCODING
        ) {
            try {
                Files.deleteIfExists(actual)
            } catch (e: IOException) {
                throw UnclassifiedServerFailureException(500, "Couldn't change encoding for $actual")
            }
            actual = preferred
        }

        writeResource(resource, actual)

        return MethodOutcome(resource.idElement, false)
    }

    override fun <T : IBaseResource, I : IIdType> delete(
        resourceType: Class<T>,
        id: I,
        headers: Map<String, String>?,
    ): MethodOutcome {
        requireNotNull(resourceType) { "resourceType cannot be null" }
        requireNotNull(id) { "id cannot be null" }

        val compartment = compartmentFrom(headers)
        val paths = potentialPathsForResource(resourceType, id, compartment)
        var deleted = false
        for (path in paths) {
            try {
                deleted = Files.deleteIfExists(path)
                if (deleted) break
            } catch (e: IOException) {
                throw UnclassifiedServerFailureException(500, "Couldn't delete $path")
            }
        }

        if (!deleted) throw ResourceNotFoundException(id)

        return MethodOutcome(id)
    }

    @Suppress("UNCHECKED_CAST")
    override fun <B : IBaseBundle, T : IBaseResource> search(
        bundleType: Class<B>,
        resourceType: Class<T>,
        searchParameters: Multimap<String, List<IQueryParameterType>>?,
        headers: Map<String, String>?,
    ): B {
        val builder = BundleBuilder(fhirContext)
        builder.setType("searchset")

        val compartment = compartmentFrom(headers)
        val resourceIdMap = readDirectoryForResourceType(resourceType, compartment)

        if (searchParameters == null || searchParameters.isEmpty) {
            resourceIdMap.values.forEach { builder.addCollectionEntry(it) }
            return builder.bundle as B
        }

        // Work on a copy so the caller's multimap is never changed (a federated search passes the
        // same multimap to several repositories, and the caller's may be unmodifiable).
        val remainingParameters = ArrayListMultimap.create(searchParameters)
        val candidates: Collection<T>
        if (remainingParameters.containsKey("_id")) {
            candidates = getIdCandidates(remainingParameters["_id"], resourceIdMap, resourceType)
            remainingParameters.removeAll("_id")
        } else {
            candidates = resourceIdMap.values
        }

        for (resource in candidates) {
            if (allParametersMatch(remainingParameters, resource)) {
                builder.addCollectionEntry(resource)
            }
        }

        return builder.bundle as B
    }

    private fun <T : IBaseResource> getIdCandidates(
        idQueries: Collection<List<IQueryParameterType>>,
        resourceIdMap: Map<IIdType, T>,
        resourceType: Class<T>,
    ): List<T> {
        return idQueries.flatten()
            .filterIsInstance<TokenParam>()
            .mapNotNull { query ->
                val id = Ids.newId<IIdType>(fhirContext, resourceType.simpleName, query.value)
                resourceIdMap[id]
            }
    }

    private fun allParametersMatch(
        searchParameters: Multimap<String, List<IQueryParameterType>>,
        resource: IBaseResource,
    ): Boolean {
        for (nextEntry in searchParameters.entries()) {
            if (!resourceMatcher.matches(nextEntry.key, nextEntry.value.toMutableList<IQueryParameterType?>(), resource)) return false
        }
        return true
    }

    override fun <R : IBaseResource, P : IBaseParameters, T : IBaseResource> invoke(
        resourceType: Class<T>,
        name: String,
        parameters: P,
        returnType: Class<R>,
        headers: Map<String, String>?,
    ): R {
        return invokeOperation(null, resourceType.simpleName, name, parameters)
    }

    override fun <R : IBaseResource, P : IBaseParameters, I : IIdType> invoke(
        id: I,
        name: String,
        parameters: P,
        returnType: Class<R>,
        headers: Map<String, String>?,
    ): R {
        return invokeOperation(id, id.resourceType, name, parameters)
    }

    protected open fun <R : IBaseResource> invokeOperation(
        id: IIdType?,
        resourceType: String,
        operationName: String,
        parameters: IBaseParameters,
    ): R {
        val provider = checkNotNull(operationProvider) { "No operation provider found. Unable to invoke operations." }
        @Suppress("UNCHECKED_CAST")
        return checkNotNull(
            provider.invokeOperation<org.hl7.fhir.instance.model.api.IPrimitiveType<String?>, R>(
                this,
                id,
                resourceType,
                operationName,
                parameters,
            ),
        ) { "Operation \$$operationName returned no result." }
    }

    protected open fun compartmentFrom(headers: Map<String, String>?): IgStandardRepositoryCompartment {
        if (headers == null) return IgStandardRepositoryCompartment()
        val compartmentHeader = headers[FHIR_COMPARTMENT_HEADER]
        return if (compartmentHeader == null) {
            IgStandardRepositoryCompartment()
        } else {
            IgStandardRepositoryCompartment(compartmentHeader)
        }
    }

    protected open fun pathForCompartment(igStandardRepositoryCompartment: IgStandardRepositoryCompartment): String {
        if (igStandardRepositoryCompartment.isEmpty()) return ""
        return "${igStandardRepositoryCompartment.type}/${igStandardRepositoryCompartment.id}"
    }
}
