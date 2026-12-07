package org.opencds.cqf.cql.ls.server.command

import ca.uhn.fhir.context.FhirContext
import ca.uhn.fhir.repository.IRepository
import org.cqframework.fhir.npm.NpmProcessor
import org.hl7.elm.r1.Element
import org.hl7.elm.r1.VersionedIdentifier
import org.hl7.fhir.r4.model.Patient
import org.hl7.fhir.r4.model.StringType
import org.hl7.fhir.r5.context.ILoggingService
import org.hl7.fhir.r5.model.DateTimeType
import org.hl7.fhir.r5.model.DateType
import org.hl7.fhir.r5.model.Quantity
import org.hl7.fhir.r5.model.TimeType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.opencds.cqf.cql.engine.debug.BreakpointAction
import org.opencds.cqf.cql.engine.debug.BreakpointHandler
import org.opencds.cqf.cql.engine.execution.State
import org.opencds.cqf.cql.engine.runtime.ClassInstance
import org.opencds.cqf.cql.ls.core.ContentService
import org.opencds.cqf.cql.ls.server.manager.IgContextManager
import org.opencds.cqf.cql.ls.server.manager.LibraryResolutionManager
import org.opencds.cqf.cql.ls.server.service.TestContentService
import org.opencds.cqf.fhir.cql.CqlOptions
import org.opencds.cqf.fhir.cql.EvaluationSettings
import org.opencds.cqf.fhir.utility.repository.ProxyRepository
import java.io.InputStream
import java.math.BigDecimal
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit

class CqlEvaluatorTest {
    private val contentService = TestContentService()
    private val igContextManager = IgContextManager(contentService)
    private val libraryResolutionManager = LibraryResolutionManager(emptyList())

    // -------------------------------------------------------------------------
    // parseParameterValues (via reflection — it's private)
    // -------------------------------------------------------------------------

    private fun parseParameterValues(
        fhirContext: FhirContext,
        evaluationSettings: EvaluationSettings,
        parameters: List<ParameterRequest>,
    ): MutableMap<String?, Any?>? {
        val method =
            CqlEvaluator::class.java.getDeclaredMethod(
                "parseParameterValues",
                FhirContext::class.java,
                EvaluationSettings::class.java,
                List::class.java,
            )
        method.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        return method.invoke(CqlEvaluator, fhirContext, evaluationSettings, parameters) as MutableMap<String?, Any?>?
    }

    private fun formatValue(value: Any?): String {
        val method = CqlEvaluator::class.java.getDeclaredMethod("formatValue", Any::class.java)
        method.isAccessible = true
        return method.invoke(CqlEvaluator, value) as String
    }

    private fun coerceDateLiterals(
        value: String,
        parameterType: String?,
    ): String {
        val method =
            CqlEvaluator::class.java.getDeclaredMethod("coerceDateLiterals", String::class.java, String::class.java)
        method.isAccessible = true
        return method.invoke(CqlEvaluator, value, parameterType) as String
    }

    private val r4Context: FhirContext = FhirContext.forR4Cached()
    private val defaultSettings: EvaluationSettings = EvaluationSettings.default

    // -------------------------------------------------------------------------
    // formatValue tests
    // -------------------------------------------------------------------------

    @Test
    fun `formatValue returns null string for null input`() {
        assertEquals("null", formatValue(null))
    }

    @Test
    fun `formatValue returns toString for primitive types`() {
        assertEquals("42", formatValue(42))
        assertEquals("true", formatValue(true))
        assertEquals("3.14", formatValue(3.14))
    }

    @Test
    fun `formatValue formats non-empty Iterable as bracket-delimited list`() {
        assertEquals("[1, 2, 3]", formatValue(listOf(1, 2, 3)))
    }

    @Test
    fun `formatValue formats empty Iterable as empty brackets`() {
        assertEquals("[]", formatValue(emptyList<Any>()))
    }

    @Test
    fun `formatValue formats IBaseResource with id`() {
        val patient = Patient()
        patient.id = "abc"
        assertEquals("Patient(id=abc)", formatValue(patient))
    }

    @Test
    fun `formatValue formats IBaseResource without id`() {
        assertEquals("Patient", formatValue(Patient()))
    }

    @Test
    fun `formatValue formats IBaseDatatype via fhirType`() {
        // StringType is IBaseDatatype but NOT IBaseResource — verifies the branch ordering fix
        // (IBaseDatatype must be checked before IBase, otherwise IBase's branch matches first).
        val s = StringType("hello")
        assertEquals("string", formatValue(s))
    }

    // -------------------------------------------------------------------------
    // formatValue — engine v5 value types
    // -------------------------------------------------------------------------

    private fun fhirClassInstance(
        type: String,
        elements: Map<String, Any?>,
    ): ClassInstance {
        val values =
            elements.mapValues { (_, v) ->
                when (v) {
                    is org.opencds.cqf.cql.engine.runtime.Value -> v
                    is String -> org.opencds.cqf.cql.engine.runtime.String(v)
                    else -> org.opencds.cqf.cql.engine.runtime.String(v.toString())
                }
            }
        return ClassInstance(
            javax.xml.namespace.QName("http://hl7.org/fhir", type),
            values.toMutableMap(),
        )
    }

    @Test
    fun `formatValue renders FHIR resource ClassInstance as compact Type with id`() {
        val serviceRequest =
            fhirClassInstance(
                "ServiceRequest",
                mapOf("id" to fhirClassInstance("id", mapOf("value" to "4325fd44-3a33-4d8c"))),
            )
        assertEquals("ServiceRequest(id=4325fd44-3a33-4d8c)", formatValue(serviceRequest))
    }

    @Test
    fun `formatValue renders FHIR datatype ClassInstance as compact Type#code`() {
        val coding =
            fhirClassInstance(
                "Coding",
                mapOf(
                    "code" to fhirClassInstance("code", mapOf("value" to "2054-5")),
                    "system" to fhirClassInstance("uri", mapOf("value" to "2.16.840.1.113883.6.238")),
                ),
            )
        assertEquals("Coding#2054-5", formatValue(coding))
    }

    @Test
    fun `formatValue renders FHIR primitive ClassInstance as compact Type#value`() {
        val str = fhirClassInstance("string", mapOf("value" to "Not Hispanic or Latino"))
        assertEquals("string#Not Hispanic or Latino", formatValue(str))
    }

    @Test
    fun `formatValue renders list of FHIR resources compactly`() {
        val resource =
            fhirClassInstance(
                "Condition",
                mapOf("id" to fhirClassInstance("id", mapOf("value" to "cond-1"))),
            )
        assertEquals("[Condition(id=cond-1)]", formatValue(org.opencds.cqf.cql.engine.runtime.List(listOf(resource))))
    }

    @Test
    fun `formatValue renders Tuple with full recursion and unwraps strings`() {
        val tuple =
            org.opencds.cqf.cql.engine.runtime.Tuple(
                linkedMapOf(
                    "name" to org.opencds.cqf.cql.engine.runtime.String("Annie"),
                    "age" to org.opencds.cqf.cql.engine.runtime.Integer(42),
                ),
            )
        assertEquals("Tuple {\n  name: Annie,\n  age: 42\n}", formatValue(tuple))
    }

    @Test
    fun `formatValue unwraps runtime String without quotes`() {
        assertEquals("hello", formatValue(org.opencds.cqf.cql.engine.runtime.String("hello")))
    }

    @Test
    fun `formatValue strips at-prefix from DateTime`() {
        val dt = org.opencds.cqf.cql.engine.runtime.DateTime("2026-09-01T08:00:00.000", java.time.ZoneOffset.UTC)
        val rendered = formatValue(dt)
        assertFalse(rendered.startsWith("@"), "DateTime must not render with @ prefix, got: $rendered")
        assertTrue(rendered.contains("2026-09-01T08"), "Expected 2026-09-01T08 in render, got: $rendered")
    }

    @Test
    fun `formatValue renders Interval boundaries without at-prefix`() {
        val low = org.opencds.cqf.cql.engine.runtime.DateTime("2026-09-01T08:00:00.000", java.time.ZoneOffset.UTC)
        val high = org.opencds.cqf.cql.engine.runtime.DateTime("2026-09-30T08:00:00.000", java.time.ZoneOffset.UTC)
        val interval = org.opencds.cqf.cql.engine.runtime.Interval(low, true, high, false)
        val rendered = formatValue(interval)
        assertFalse(rendered.contains("@"), "Interval boundaries must not render with @ prefix, got: $rendered")
        assertTrue(rendered.startsWith("[") && rendered.endsWith(")"), "Unexpected interval brackets, got: $rendered")
        assertTrue(rendered.contains("2026-09-01T08"), "Expected low boundary in render, got: $rendered")
    }

    @Test
    fun `formatValue renders runtime Quantity via its toString`() {
        val q = org.opencds.cqf.cql.engine.runtime.Quantity(java.math.BigDecimal("5.4"), "mg")
        assertEquals("5.4 'mg'", formatValue(q))
    }

    @Test
    fun `evaluate renders tuple define value compactly end-to-end`() {
        val request =
            ExecuteCqlRequest(
                fhirVersion = "R4",
                rootDir = null,
                optionsPath = null,
                libraries =
                    listOf(
                        LibraryRequest(
                            libraryName = "TupleResult",
                            libraryUri = "file:///any/path",
                            libraryVersion = null,
                            terminologyUri = null,
                            model = null,
                            context = null,
                            parameters = emptyList(),
                        ),
                    ),
            )
        val response = CqlEvaluator.evaluate(request, contentService, igContextManager, libraryResolutionManager)
        val expressions = response.results[0].expressions.associateBy { it.name }
        val tuple = expressions["LongTuple"]?.value
        assertNotNull(tuple, "Expected LongTuple expression result")
        assertEquals(
            "Tuple {\n  A: 1,\n  B: hello,\n  C: true,\n  D: 1.0\n}",
            tuple,
            "Tuple must render compact (no @, no quotes). Got: $tuple",
        )
    }

    // -------------------------------------------------------------------------
    // coerceDateLiterals tests
    // -------------------------------------------------------------------------

    @Test
    fun `coerceDateLiterals leaves non-DateTime types unchanged`() {
        val input = "Interval[@2024-01-01, @2024-12-31)"
        assertEquals(input, coerceDateLiterals(input, "Interval<Date>"))
        assertEquals(input, coerceDateLiterals(input, "Integer"))
        assertEquals(input, coerceDateLiterals(input, "String"))
        assertEquals(input, coerceDateLiterals(input, null))
    }

    @Test
    fun `coerceDateLiterals matches DateTime case-insensitively`() {
        assertEquals(
            "Interval[@2024-01-01T, @2024-12-31T)",
            coerceDateLiterals("Interval[@2024-01-01, @2024-12-31)", "interval<datetime>"),
        )
    }

    @Test
    fun `coerceDateLiterals appends T to bare date literals for DateTime type`() {
        assertEquals(
            "Interval[@2024-01-01T, @2024-12-31T)",
            coerceDateLiterals("Interval[@2024-01-01, @2024-12-31)", "Interval<DateTime>"),
        )
    }

    @Test
    fun `coerceDateLiterals does not double-append T to already-DateTime literals`() {
        assertEquals(
            "Interval[@2024-01-01T, @2024-12-31T)",
            coerceDateLiterals("Interval[@2024-01-01T, @2024-12-31T)", "Interval<DateTime>"),
        )
    }

    @Test
    fun `coerceDateLiterals coerces standalone DateTime parameter`() {
        assertEquals("@2024-06-15T", coerceDateLiterals("@2024-06-15", "DateTime"))
    }

    @Test
    fun `coerceDateLiterals preserves full DateTime literals with time`() {
        val full = "@2024-01-01T00:00:00.0"
        assertEquals(full, coerceDateLiterals(full, "Interval<DateTime>"))
    }

    // -------------------------------------------------------------------------
    // parseParameterValues tests
    // -------------------------------------------------------------------------

    @Test
    fun `parseParameterValues returns null for empty list`() {
        val result = parseParameterValues(r4Context, defaultSettings, emptyList())
        assertNull(result)
    }

    @Test
    fun `parseParameterValues evaluates integer literal`() {
        val params =
            listOf(
                ParameterRequest(parameterName = "MyInt", parameterType = "Integer", parameterValue = "42"),
            )
        val result = parseParameterValues(r4Context, defaultSettings, params)
        assertNotNull(result)
        assertEquals("42", result!!["MyInt"].toString())
    }

    @Test
    fun `parseParameterValues evaluates string literal`() {
        val params =
            listOf(
                ParameterRequest(parameterName = "Plan", parameterType = "String", parameterValue = "'HMO'"),
            )
        val result = parseParameterValues(r4Context, defaultSettings, params)
        assertNotNull(result)
        assertEquals("HMO", (result!!["Plan"] as? org.opencds.cqf.cql.engine.runtime.String)?.value)
    }

    @Test
    fun `parseParameterValues evaluates boolean literal`() {
        val params =
            listOf(
                ParameterRequest(parameterName = "Flag", parameterType = "Boolean", parameterValue = "true"),
            )
        val result = parseParameterValues(r4Context, defaultSettings, params)
        assertNotNull(result)
        assertEquals("true", result!!["Flag"].toString())
    }

    @Test
    fun `parseParameterValues evaluates decimal literal`() {
        val params =
            listOf(
                ParameterRequest(parameterName = "Rate", parameterType = "Decimal", parameterValue = "3.14"),
            )
        val result = parseParameterValues(r4Context, defaultSettings, params)
        assertNotNull(result)
        assertEquals("3.14", result!!["Rate"].toString())
    }

    @Test
    fun `parseParameterValues evaluates multiple parameters`() {
        val params =
            listOf(
                ParameterRequest(parameterName = "A", parameterType = "Integer", parameterValue = "1"),
                ParameterRequest(parameterName = "B", parameterType = "String", parameterValue = "'hello'"),
                ParameterRequest(parameterName = "C", parameterType = "Boolean", parameterValue = "false"),
            )
        val result = parseParameterValues(r4Context, defaultSettings, params)
        assertNotNull(result)
        assertEquals("1", (result!!["A"] as? org.opencds.cqf.cql.engine.runtime.Integer)?.value?.toString())
        assertEquals("hello", (result["B"] as? org.opencds.cqf.cql.engine.runtime.String)?.value)
        assertEquals("false", (result["C"] as? org.opencds.cqf.cql.engine.runtime.Boolean)?.value?.toString())
    }

    @Test
    fun `parseParameterValues returns null on invalid CQL expression`() {
        val params =
            listOf(
                ParameterRequest(parameterName = "Bad", parameterType = "Integer", parameterValue = "not valid cql !!"),
            )
        val result = parseParameterValues(r4Context, defaultSettings, params)
        assertNull(result)
    }

    // -------------------------------------------------------------------------
    // End-to-end evaluate tests with parameters
    // -------------------------------------------------------------------------

    /**
     * Verifies that bare date literals (@YYYY-MM-DD) in an Interval<DateTime> parameter override
     * are automatically coerced to DateTime literals before evaluation, preventing the
     * "Expected date from(DateTime), Found date from(Date)" runtime error.
     */
    @Test
    fun `evaluate returns version info structure in response`() {
        val request =
            ExecuteCqlRequest(
                fhirVersion = "R4",
                rootDir = null,
                optionsPath = null,
                libraries =
                    listOf(
                        LibraryRequest(
                            libraryName = "One",
                            libraryUri = "file:///any/path",
                            libraryVersion = null,
                            terminologyUri = null,
                            model = null,
                            context = null,
                            parameters = emptyList(),
                        ),
                    ),
            )

        val response = CqlEvaluator.evaluate(request, contentService, igContextManager, libraryResolutionManager)

        assertNotNull(response.versions, "Expected versions in response")
        // Package.implementationVersion may be null when running outside a JAR (e.g. tests).
        // Verify the VersionInfo instance is present with the correct type.
        assertInstanceOf(VersionInfo::class.java, response.versions)
        // Ensure all four fields are present on the data class (even if values are null)
        val versionFields = response.versions!!::class.java.declaredFields.map { it.name }.toSet()
        assertTrue("translator" in versionFields)
        assertTrue("engine" in versionFields)
        assertTrue("clinicalReasoning" in versionFields)
        assertTrue("languageServer" in versionFields)
    }

    @Test
    fun `evaluate coerces bare date literals to DateTime for Interval-DateTime parameter`() {
        val request =
            ExecuteCqlRequest(
                fhirVersion = "R4",
                rootDir = null,
                optionsPath = null,
                libraries =
                    listOf(
                        LibraryRequest(
                            libraryName = "WithDateTimeParam",
                            libraryUri = "file:///any/path",
                            libraryVersion = "1",
                            terminologyUri = null,
                            model = null,
                            context = null,
                            parameters =
                                listOf(
                                    // Bare date literals (no T suffix) — must not cause a type mismatch
                                    ParameterRequest(
                                        parameterName = "Measurement Period",
                                        parameterType = "Interval<DateTime>",
                                        parameterValue = "Interval[@2024-01-01, @2024-12-31)",
                                    ),
                                ),
                        ),
                    ),
            )

        val response = CqlEvaluator.evaluate(request, contentService, igContextManager, libraryResolutionManager)

        assertEquals(1, response.results.size)
        val libraryResult = response.results[0]
        // Must not produce an error expression
        assertTrue(
            libraryResult.expressions.none { it.name == "Error" },
            "Expected no errors but got: ${libraryResult.expressions.filter { it.name == "Error" }}",
        )
    }

    @Test
    fun `evaluate passes parameter override to library`() {
        val request =
            ExecuteCqlRequest(
                fhirVersion = "R4",
                rootDir = null,
                optionsPath = null,
                libraries =
                    listOf(
                        LibraryRequest(
                            libraryName = "WithParam",
                            libraryUri = "file:///any/path",
                            libraryVersion = "1",
                            terminologyUri = null,
                            model = null,
                            context = null,
                            parameters =
                                listOf(
                                    ParameterRequest(
                                        parameterName = "Rate",
                                        parameterType = "Decimal",
                                        parameterValue = "2.5",
                                    ),
                                ),
                        ),
                    ),
            )

        val response = CqlEvaluator.evaluate(request, contentService, igContextManager, libraryResolutionManager)

        assertEquals(1, response.results.size)
        val expressions = response.results[0].expressions.associateBy { it.name }
        // The parameter override (2.5) should be used instead of the default (1.0)
        assertTrue(
            expressions["Using Rate"]?.value?.contains("2.5") == true,
            "Expected 'Using Rate' to reflect overridden value 2.5, got: ${expressions["Using Rate"]?.value}",
        )
    }

    @Test
    fun `evaluate passes date parameter override to library`() {
        val request =
            ExecuteCqlRequest(
                fhirVersion = "R4",
                rootDir = null,
                optionsPath = null,
                libraries =
                    listOf(
                        LibraryRequest(
                            libraryName = "WithDateParam",
                            libraryUri = "file:///any/path",
                            libraryVersion = null,
                            terminologyUri = null,
                            model = null,
                            context = null,
                            parameters =
                                listOf(
                                    ParameterRequest(
                                        parameterName = "Date Range",
                                        parameterType = "Interval<Date>",
                                        parameterValue = "Interval[@2020-01-01, @2021-01-01)",
                                    ),
                                ),
                        ),
                    ),
            )

        val response = CqlEvaluator.evaluate(request, contentService, igContextManager, libraryResolutionManager)

        assertEquals(1, response.results.size)
        val expressions = response.results[0].expressions.associateBy { it.name }
        assertTrue(
            expressions["Range Start"]?.value?.contains("2020") == true,
            "Expected 'Range Start' to reflect overridden value, got: ${expressions["Range Start"]?.value}",
        )
    }

    @Test
    fun `evaluate uses CQL default when no parameter override provided`() {
        val request =
            ExecuteCqlRequest(
                fhirVersion = "R4",
                rootDir = null,
                optionsPath = null,
                libraries =
                    listOf(
                        LibraryRequest(
                            libraryName = "WithParam",
                            libraryUri = "file:///any/path",
                            libraryVersion = "1",
                            terminologyUri = null,
                            model = null,
                            context = null,
                            parameters = emptyList(),
                        ),
                    ),
            )

        val response = CqlEvaluator.evaluate(request, contentService, igContextManager, libraryResolutionManager)

        assertEquals(1, response.results.size)
        val libraryResult = response.results[0]
        val expressions = libraryResult.expressions.associateBy { it.name }
        // No override — engine uses the CQL default (1.0)
        assertTrue(
            expressions["Using Rate"]?.value?.contains("1.0") == true ||
                expressions["Using Rate"]?.value?.contains("1") == true,
            "Expected 'Using Rate' to reflect default value 1.0, got: ${expressions["Using Rate"]?.value}",
        )
        // Both declared parameters had defaults and were not overridden → both in usedDefaultParameters
        val defaultParamNames = libraryResult.usedDefaultParameters.map { it.name }.toSet()
        assertTrue("Rate" in defaultParamNames, "Expected 'Rate' in usedDefaultParameters, got: $defaultParamNames")
        assertTrue(
            "Measurement Period" in defaultParamNames,
            "Expected 'Measurement Period' in usedDefaultParameters, got: $defaultParamNames",
        )
    }

    @Test
    fun `evaluate excludes overridden parameter from usedDefaultParameters`() {
        val request =
            ExecuteCqlRequest(
                fhirVersion = "R4",
                rootDir = null,
                optionsPath = null,
                libraries =
                    listOf(
                        LibraryRequest(
                            libraryName = "WithParam",
                            libraryUri = "file:///any/path",
                            libraryVersion = "1",
                            terminologyUri = null,
                            model = null,
                            context = null,
                            parameters =
                                listOf(
                                    ParameterRequest(
                                        parameterName = "Rate",
                                        parameterType = "Decimal",
                                        parameterValue = "2.5",
                                    ),
                                ),
                        ),
                    ),
            )

        val response = CqlEvaluator.evaluate(request, contentService, igContextManager, libraryResolutionManager)
        val libraryResult = response.results[0]
        val defaultParamNames = libraryResult.usedDefaultParameters.map { it.name }.toSet()

        assertTrue("Rate" !in defaultParamNames, "Overridden 'Rate' must not be in usedDefaultParameters")
        assertTrue(
            "Measurement Period" in defaultParamNames,
            "Expected 'Measurement Period' in usedDefaultParameters, got: $defaultParamNames",
        )
    }

    // -------------------------------------------------------------------------
    // Reflection helpers for untested private methods
    // -------------------------------------------------------------------------

    private fun coerceParameters(parameters: List<ParameterRequest>): MutableMap<String, Any?> {
        val method = CqlEvaluator::class.java.getDeclaredMethod("coerceParameters", List::class.java)
        method.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        return method.invoke(CqlEvaluator, parameters) as MutableMap<String, Any?>
    }

    private fun parseCqlDateTimeValue(value: String): DateTimeType {
        val method = CqlEvaluator::class.java.getDeclaredMethod("parseCqlDateTimeValue", String::class.java)
        method.isAccessible = true
        return method.invoke(CqlEvaluator, value) as DateTimeType
    }

    private fun parseCqlDateValue(value: String): DateType {
        val method = CqlEvaluator::class.java.getDeclaredMethod("parseCqlDateValue", String::class.java)
        method.isAccessible = true
        return method.invoke(CqlEvaluator, value) as DateType
    }

    private fun parseCqlTimeValue(value: String): TimeType {
        val method = CqlEvaluator::class.java.getDeclaredMethod("parseCqlTimeValue", String::class.java)
        method.isAccessible = true
        return method.invoke(CqlEvaluator, value) as TimeType
    }

    private fun parseCqlQuantityValue(value: String): Quantity {
        val method = CqlEvaluator::class.java.getDeclaredMethod("parseCqlQuantityValue", String::class.java)
        method.isAccessible = true
        return method.invoke(CqlEvaluator, value) as Quantity
    }

    @Suppress("UnstableApiUsage")
    private fun createRepository(
        fhirContext: FhirContext,
        terminologyRepo: IRepository,
        modelPath: Path?,
    ): IRepository {
        val method = CqlEvaluator::class.java.getDeclaredMethod("createRepository", FhirContext::class.java, IRepository::class.java, Path::class.java)
        method.isAccessible = true
        return method.invoke(CqlEvaluator, fhirContext, terminologyRepo, modelPath) as IRepository
    }

    private fun buildCqlOptions(optionsPath: String?): CqlOptions {
        val method = CqlEvaluator::class.java.getDeclaredMethod("buildCqlOptions", String::class.java)
        method.isAccessible = true
        return method.invoke(CqlEvaluator, optionsPath) as CqlOptions
    }

    private fun buildEvaluationSettings(
        cqlOptions: CqlOptions,
        npmProcessor: NpmProcessor?,
    ): EvaluationSettings {
        val method =
            CqlEvaluator::class.java.getDeclaredMethod("buildEvaluationSettings", CqlOptions::class.java, NpmProcessor::class.java)
        method.isAccessible = true
        return method.invoke(CqlEvaluator, cqlOptions, npmProcessor) as EvaluationSettings
    }

    // -------------------------------------------------------------------------
    // coerceParameters tests
    // -------------------------------------------------------------------------

    @Test
    fun `coerceParameters coerces Integer`() {
        val result = coerceParameters(listOf(ParameterRequest("MyInt", "Integer", "42")))
        assertEquals(42, result["MyInt"])
    }

    @Test
    fun `coerceParameters returns raw string on invalid Integer`() {
        val result = coerceParameters(listOf(ParameterRequest("MyInt", "Integer", "not-a-number")))
        assertEquals("not-a-number", result["MyInt"])
    }

    @Test
    fun `coerceParameters coerces Decimal`() {
        val result = coerceParameters(listOf(ParameterRequest("MyDec", "Decimal", "3.14")))
        assertEquals(BigDecimal("3.14"), result["MyDec"])
    }

    @Test
    fun `coerceParameters returns raw string on invalid Decimal`() {
        val result = coerceParameters(listOf(ParameterRequest("MyDec", "Decimal", "bad")))
        assertEquals("bad", result["MyDec"])
    }

    @Test
    fun `coerceParameters coerces Boolean true`() {
        val result = coerceParameters(listOf(ParameterRequest("Flag", "Boolean", "true")))
        assertEquals(true, result["Flag"])
    }

    @Test
    fun `coerceParameters coerces Boolean false`() {
        val result = coerceParameters(listOf(ParameterRequest("Flag", "Boolean", "false")))
        assertEquals(false, result["Flag"])
    }

    @Test
    fun `coerceParameters returns raw string on invalid Boolean`() {
        val result = coerceParameters(listOf(ParameterRequest("Flag", "Boolean", "notbool")))
        assertEquals("notbool", result["Flag"])
    }

    @Test
    fun `coerceParameters coerces DateTime`() {
        val result = coerceParameters(listOf(ParameterRequest("Dt", "DateTime", "@2024-06-15T00:00:00.000Z")))
        assertInstanceOf(DateTimeType::class.java, result["Dt"])
    }

    @Test
    fun `coerceParameters returns raw string on invalid DateTime`() {
        val result = coerceParameters(listOf(ParameterRequest("Dt", "DateTime", "bad-date")))
        assertEquals("bad-date", result["Dt"])
    }

    @Test
    fun `coerceParameters coerces Date`() {
        val result = coerceParameters(listOf(ParameterRequest("Dt", "Date", "@2024-06-15")))
        assertInstanceOf(DateType::class.java, result["Dt"])
    }

    @Test
    fun `coerceParameters returns raw string on invalid Date`() {
        val result = coerceParameters(listOf(ParameterRequest("Dt", "Date", "bad-date")))
        assertEquals("bad-date", result["Dt"])
    }

    @Test
    fun `coerceParameters coerces Time`() {
        val result = coerceParameters(listOf(ParameterRequest("T", "Time", "@T12:00:00")))
        assertInstanceOf(TimeType::class.java, result["T"])
    }

    @Test
    fun `coerceParameters returns TimeType on unparseable Time string`() {
        val result = coerceParameters(listOf(ParameterRequest("T", "Time", "bad-time")))
        assertInstanceOf(TimeType::class.java, result["T"])
    }

    @Test
    fun `coerceParameters coerces Quantity with unit`() {
        val result = coerceParameters(listOf(ParameterRequest("Q", "Quantity", "5.4'mg'")))
        assertInstanceOf(Quantity::class.java, result["Q"])
        val q = result["Q"] as Quantity
        assertEquals(BigDecimal("5.4"), q.value)
        assertEquals("mg", q.unit)
    }

    @Test
    fun `coerceParameters coerces Quantity without unit`() {
        val result = coerceParameters(listOf(ParameterRequest("Q", "Quantity", "42")))
        assertInstanceOf(Quantity::class.java, result["Q"])
        val q = result["Q"] as Quantity
        assertEquals(BigDecimal("42"), q.value)
    }

    @Test
    fun `coerceParameters passes through Interval DateTime raw value`() {
        val result = coerceParameters(listOf(ParameterRequest("P", "Interval<DateTime>", "Interval[@2024-01-01, @2024-12-31)")))
        assertEquals("Interval[@2024-01-01, @2024-12-31)", result["P"])
    }

    @Test
    fun `coerceParameters passes through Interval Date raw value`() {
        val result = coerceParameters(listOf(ParameterRequest("P", "Interval<Date>", "Interval[@2024-01-01, @2024-12-31)")))
        assertEquals("Interval[@2024-01-01, @2024-12-31)", result["P"])
    }

    @Test
    fun `coerceParameters passes through String type`() {
        val result = coerceParameters(listOf(ParameterRequest("S", "String", "hello")))
        assertEquals("hello", result["S"])
    }

    @Test
    fun `coerceParameters passes through null parameterType as String`() {
        val result = coerceParameters(listOf(ParameterRequest("S", null, "hello")))
        assertEquals("hello", result["S"])
    }

    @Test
    fun `coerceParameters handles ParameterRequest deserialized via Gson without parameterType`() {
        val json = """{"parameterName":"S","parameterValue":"hello"}"""
        val param = com.google.gson.Gson().fromJson(json, ParameterRequest::class.java)
        assertNull(param.parameterType)
        val result = coerceParameters(listOf(param))
        assertEquals("hello", result["S"])
    }

    @Test
    fun `coerceParameters passes through unknown type`() {
        val result = coerceParameters(listOf(ParameterRequest("S", "SomeCustomType", "hello")))
        assertEquals("hello", result["S"])
    }

    @Test
    fun `coerceParameters coerces multiple parameters of different types`() {
        val result =
            coerceParameters(
                listOf(
                    ParameterRequest("A", "Integer", "1"),
                    ParameterRequest("B", "String", "hi"),
                    ParameterRequest("C", "Boolean", "true"),
                    ParameterRequest("D", "Decimal", "2.5"),
                ),
            )
        assertEquals(1, result["A"])
        assertEquals("hi", result["B"])
        assertEquals(true, result["C"])
        assertEquals(BigDecimal("2.5"), result["D"])
    }

    // -------------------------------------------------------------------------
    // parseCqlDateTimeValue tests
    // -------------------------------------------------------------------------

    @Test
    fun `parseCqlDateTimeValue parses with at-prefix`() {
        val dt = parseCqlDateTimeValue("@2024-06-15T00:00:00.000Z")
        assertEquals("2024-06-15T00:00:00.000Z", dt.valueAsString)
    }

    @Test
    fun `parseCqlDateTimeValue parses without at-prefix`() {
        val dt = parseCqlDateTimeValue("2024-06-15T00:00:00.000Z")
        assertEquals("2024-06-15T00:00:00.000Z", dt.valueAsString)
    }

    // -------------------------------------------------------------------------
    // parseCqlDateValue tests
    // -------------------------------------------------------------------------

    @Test
    fun `parseCqlDateValue parses with at-prefix`() {
        val d = parseCqlDateValue("@2024-06-15")
        assertEquals("2024-06-15", d.valueAsString)
    }

    @Test
    fun `parseCqlDateValue parses without at-prefix`() {
        val d = parseCqlDateValue("2024-06-15")
        assertEquals("2024-06-15", d.valueAsString)
    }

    // -------------------------------------------------------------------------
    // parseCqlTimeValue tests
    // -------------------------------------------------------------------------

    @Test
    fun `parseCqlTimeValue parses with at-prefix`() {
        val t = parseCqlTimeValue("@T12:00:00")
        assertEquals("T12:00:00", t.valueAsString)
    }

    @Test
    fun `parseCqlTimeValue parses without at-prefix`() {
        val t = parseCqlTimeValue("T12:00:00")
        assertEquals("T12:00:00", t.valueAsString)
    }

    // -------------------------------------------------------------------------
    // parseCqlQuantityValue tests
    // -------------------------------------------------------------------------

    @Test
    fun `parseCqlQuantityValue parses with unit`() {
        val q = parseCqlQuantityValue("5.4'mg'")
        assertEquals(BigDecimal("5.4"), q.value)
        assertEquals("mg", q.unit)
    }

    @Test
    fun `parseCqlQuantityValue parses without unit`() {
        val q = parseCqlQuantityValue("42")
        assertEquals(BigDecimal("42"), q.value)
    }

    @Test
    fun `parseCqlQuantityValue handles invalid numeric part with unit`() {
        val q = parseCqlQuantityValue("not-a-number'mg'")
        assertEquals(BigDecimal.ZERO, q.value)
    }

    // -------------------------------------------------------------------------
    // createRepository tests
    // -------------------------------------------------------------------------

    @Test
    fun `createRepository with null modelPath returns ProxyRepository wrapping NoOpRepository`() {
        val repo = createRepository(r4Context, createNoOpRepo(), null)
        assertInstanceOf(ProxyRepository::class.java, repo)
    }

    @Test
    fun `createRepository with modelPath returns ProxyRepository`(
        @TempDir tempDir: Path,
    ) {
        val dataDir = tempDir.resolve("data")
        Files.createDirectories(dataDir)
        val repo = createRepository(r4Context, createNoOpRepo(), dataDir)
        assertFalse(repo is NoOpRepository, "Model-path repository should not be NoOpRepository")
    }

    // -------------------------------------------------------------------------
    // buildCqlOptions tests
    // -------------------------------------------------------------------------

    @Test
    fun `buildCqlOptions with null path returns defaults`() {
        val opts = buildCqlOptions(null)
        assertNotNull(opts)
    }

    @Test
    fun `buildCqlOptions with options path loads from file`(
        @TempDir tempDir: Path,
    ) {
        val optsFile = tempDir.resolve("cql-options.json")
        optsFile.toFile().writeText("""{"cqlCompilerOptions": {"compatibilityLevel": "2.0"}}""")
        assertDoesNotThrow { buildCqlOptions(optsFile.toUri().toString()) }
    }

    // -------------------------------------------------------------------------
    // buildEvaluationSettings tests
    // -------------------------------------------------------------------------

    @Test
    fun `buildEvaluationSettings returns non-null EvaluationSettings`() {
        val result = buildEvaluationSettings(CqlOptions.defaultOptions(), null)
        assertNotNull(result)
    }

    @Test
    fun `buildEvaluationSettings preserves passed cqlOptions`() {
        val opts = CqlOptions.defaultOptions()
        val result = buildEvaluationSettings(opts, null)
        assertSame(opts, result.cqlOptions)
    }

    @Test
    fun `buildEvaluationSettings sets terminology settings`() {
        val result = buildEvaluationSettings(CqlOptions.defaultOptions(), null)
        assertNotNull(result.terminologySettings)
    }

    @Test
    fun `buildEvaluationSettings sets retrieve settings`() {
        val result = buildEvaluationSettings(CqlOptions.defaultOptions(), null)
        assertNotNull(result.retrieveSettings)
    }

    @Test
    fun `buildEvaluationSettings accepts null npmProcessor`() {
        val result = buildEvaluationSettings(CqlOptions.defaultOptions(), null)
        assertNull(result.npmProcessor)
    }

    @Test
    fun `buildEvaluationSettings accepts non-null npmProcessor`() {
        val npmProcessor = NpmProcessor(null)
        val result = buildEvaluationSettings(CqlOptions.defaultOptions(), npmProcessor)
        assertSame(npmProcessor, result.npmProcessor)
    }

    // -------------------------------------------------------------------------
    // CqlSourceStringProvider inner class tests
    // -------------------------------------------------------------------------

    @Test
    fun `CqlSourceStringProvider returns source when library id matches`() {
        val innerClass = CqlEvaluator::class.java.declaredClasses.first { it.simpleName == "CqlSourceStringProvider" }
        val ctor = innerClass.getDeclaredConstructor(String::class.java, String::class.java)
        ctor.isAccessible = true
        val provider = ctor.newInstance("testLib", "define X: 1")
        val getLibSourceMethod = innerClass.getDeclaredMethod("getLibrarySource", VersionedIdentifier::class.java)
        getLibSourceMethod.isAccessible = true
        val result = getLibSourceMethod.invoke(provider, VersionedIdentifier().withId("testLib"))
        assertNotNull(result)
    }

    @Test
    fun `CqlSourceStringProvider returns null when library id does not match`() {
        val innerClass = CqlEvaluator::class.java.declaredClasses.first { it.simpleName == "CqlSourceStringProvider" }
        val ctor = innerClass.getDeclaredConstructor(String::class.java, String::class.java)
        ctor.isAccessible = true
        val provider = ctor.newInstance("testLib", "define X: 1")
        val getLibSourceMethod = innerClass.getDeclaredMethod("getLibrarySource", VersionedIdentifier::class.java)
        getLibSourceMethod.isAccessible = true
        val result = getLibSourceMethod.invoke(provider, VersionedIdentifier().withId("otherLib"))
        assertNull(result)
    }

    // -------------------------------------------------------------------------
    // Logger inner class tests
    // -------------------------------------------------------------------------

    @Test
    fun `Logger logMessage does not throw`() {
        val innerClass = CqlEvaluator::class.java.declaredClasses.first { it.simpleName == "Logger" }
        val ctor = innerClass.getDeclaredConstructor()
        ctor.isAccessible = true
        val logger = ctor.newInstance()
        val logMessageMethod = innerClass.getDeclaredMethod("logMessage", String::class.java)
        logMessageMethod.isAccessible = true
        assertDoesNotThrow { logMessageMethod.invoke(logger, "test message") }
    }

    @Test
    fun `Logger logDebugMessage does not throw`() {
        val innerClass = CqlEvaluator::class.java.declaredClasses.first { it.simpleName == "Logger" }
        val ctor = innerClass.getDeclaredConstructor()
        ctor.isAccessible = true
        val logger = ctor.newInstance()
        val logDebugMethod = innerClass.getDeclaredMethod("logDebugMessage", ILoggingService.LogCategory::class.java, String::class.java)
        logDebugMethod.isAccessible = true
        assertDoesNotThrow { logDebugMethod.invoke(logger, ILoggingService.LogCategory.INIT, "debug msg") }
    }

    @Test
    fun `Logger isDebugLogging returns Boolean`() {
        val innerClass = CqlEvaluator::class.java.declaredClasses.first { it.simpleName == "Logger" }
        val ctor = innerClass.getDeclaredConstructor()
        ctor.isAccessible = true
        val logger = ctor.newInstance()
        val isDebugMethod = innerClass.getDeclaredMethod("isDebugLogging")
        isDebugMethod.isAccessible = true
        val result = isDebugMethod.invoke(logger)
        assertInstanceOf(Boolean::class.javaObjectType, result)
    }

    // -------------------------------------------------------------------------
    // evaluate — no results expression test
    // -------------------------------------------------------------------------

    @Test
    fun `evaluate returns Error expression when library evaluation fails`() {
        val request =
            ExecuteCqlRequest(
                fhirVersion = "R4",
                rootDir = null,
                optionsPath = null,
                libraries =
                    listOf(
                        LibraryRequest(
                            libraryName = "NonExistentLib",
                            libraryUri = "file:///nonexistent/path",
                            libraryVersion = "1",
                            terminologyUri = null,
                            model = null,
                            context = null,
                            parameters = emptyList(),
                        ),
                    ),
            )
        val response = CqlEvaluator.evaluate(request, contentService, igContextManager, libraryResolutionManager)
        assertEquals(1, response.results.size)
        val errorExpr = response.results[0].expressions.find { it.name == "Error" }
        assertNotNull(errorExpr, "Expected an Error expression for a failed library evaluation")
    }

    // -------------------------------------------------------------------------
    // evaluate — multiple libraries batching
    // -------------------------------------------------------------------------

    @Test
    fun `evaluate processes multiple libraries in same request`() {
        val request =
            ExecuteCqlRequest(
                fhirVersion = "R4",
                rootDir = null,
                optionsPath = null,
                libraries =
                    listOf(
                        LibraryRequest("WithParam", "file:///any/path", "1", null, null, null, emptyList()),
                        LibraryRequest("WithDateTimeParam", "file:///any/path", "1", null, null, null, emptyList()),
                    ),
            )
        val response = CqlEvaluator.evaluate(request, contentService, igContextManager, libraryResolutionManager)
        assertEquals(2, response.results.size)
        assertTrue(response.results.all { it.expressions.none { e -> e.name == "Error" } })
    }

    // -------------------------------------------------------------------------
    // evaluate — null rootDir path
    // -------------------------------------------------------------------------

    @Test
    fun `evaluate with null rootDir does not throw`() {
        val request =
            ExecuteCqlRequest(
                fhirVersion = "R4",
                rootDir = null,
                optionsPath = null,
                libraries =
                    listOf(
                        LibraryRequest("WithParam", "file:///any/path", "1", null, null, null, emptyList()),
                    ),
            )
        assertDoesNotThrow {
            CqlEvaluator.evaluate(request, contentService, igContextManager, libraryResolutionManager)
        }
    }

    // -------------------------------------------------------------------------
    // parseCqlQuantityValue — edge case: space-separated value and unit
    // -------------------------------------------------------------------------

    @Test
    fun `parseCqlQuantityValue parses with space before unit delimiter`() {
        // "5 'mg'" has a space before the apostrophe — verify parsing still works
        val q = parseCqlQuantityValue("5 'mg'")
        assertNotNull(q)
        assertEquals("mg", q.unit)
    }

    @Suppress("UnstableApiUsage")
    private fun createNoOpRepo(): IRepository = NoOpRepository(r4Context)

    // -------------------------------------------------------------------------
    // ModelInfo resolution root
    // Regression: the client sends libraryUri as the CQL *directory* (e.g. .../input/cql),
    // so the ContentServiceModelInfoProvider must be rooted there and read
    // .../input/cql/{model}-modelinfo-{version}.xml. A prior bug applied Uris.getHead(libraryUri),
    // stripping a segment and reading from .../input/{model}-modelinfo-{version}.xml — which
    // failed during execution (but not during editing, where the provider is already rooted at
    // input/cql). See CqlEvaluator.evaluateBatch.
    // -------------------------------------------------------------------------

    private class RecordingContentService : ContentService {
        val reads = mutableListOf<URI>()
        private val delegate = TestContentService()

        override fun locate(
            root: URI,
            identifier: VersionedIdentifier,
        ): Set<URI> = delegate.locate(root, identifier)

        override fun read(uri: URI): InputStream? {
            reads.add(uri)
            return delegate.read(uri)
        }
    }

    // -------------------------------------------------------------------------
    // Cause-chain surfacing (describeCauseChain / deepestCause)
    // -------------------------------------------------------------------------

    @Test
    fun `deepestCause returns the root cause`() {
        val root = IllegalStateException("root")
        val mid = IllegalArgumentException("mid", root)
        val top = RuntimeException("top", mid)
        assertEquals("root", CqlEvaluator.deepestCause(top).message)
    }

    @Test
    fun `deepestCause returns self when there is no cause`() {
        val e = RuntimeException("only")
        assertSame(e, CqlEvaluator.deepestCause(e))
    }

    @Test
    fun `deepestCause terminates when cause is self`() {
        // Override the Kotlin `cause` property to return `this`, exercising the `next === current` guard
        val selfCausing =
            object : RuntimeException("self-referential") {
                override val cause: Throwable get() = this
            }
        val result = CqlEvaluator.deepestCause(selfCausing)
        assertSame(selfCausing, result, "deepestCause should return the self-causing exception without looping")
    }

    @Test
    fun `describeCauseChain includes each distinct level deepest last`() {
        val root = IllegalStateException("version 7.0.0 conflicts with 6.1.0-derived")
        val top = RuntimeException("Could not load model information for model C4BB", root)
        val chain = CqlEvaluator.describeCauseChain(top)
        assertTrue(chain.contains("Could not load model information for model C4BB"), chain)
        assertTrue(chain.contains("version 7.0.0 conflicts with 6.1.0-derived"), chain)
        // deepest cause rendered after the top-level message
        assertTrue(
            chain.indexOf("Could not load model information") < chain.indexOf("conflicts with"),
            chain,
        )
    }

    @Test
    fun `describeCauseChain collapses consecutive identical messages`() {
        val root = IllegalStateException("same")
        val top = RuntimeException("same", root)
        // Both levels share the message "same"; it should appear once.
        assertEquals(1, CqlEvaluator.describeCauseChain(top).split(" -> ").size)
    }

    @Test
    fun `describeCauseChain uses no message placeholder when cause has a null message`() {
        // lastMessage starts as null, so a root-level null message is deduped away.
        // A null message IS rendered when it follows a non-null message (null != "top").
        val nullMessageCause = RuntimeException(null as String?)
        val top = RuntimeException("top message", nullMessageCause)
        val chain = CqlEvaluator.describeCauseChain(top)
        assertTrue(chain.contains("(no message)"), "Expected '(no message)' placeholder for null-message cause, got: $chain")
    }

    @Test
    fun `evaluate produces Error expression when library cannot be found`() {
        val request =
            ExecuteCqlRequest(
                fhirVersion = "R4",
                rootDir = null,
                optionsPath = null,
                libraries =
                    listOf(
                        LibraryRequest(
                            libraryName = "NonExistentLib",
                            libraryUri = "file:///nonexistent/path",
                            libraryVersion = "1",
                            terminologyUri = null,
                            model = null,
                            context = null,
                            parameters = emptyList(),
                        ),
                    ),
            )
        val response = CqlEvaluator.evaluate(request, contentService, igContextManager, libraryResolutionManager)
        assertEquals(1, response.results.size)
        val errorExpr = response.results[0].expressions.find { it.name == "Error" }
        assertNotNull(errorExpr, "Expected an Error expression in results")
        assertTrue(errorExpr!!.value.isNotEmpty(), "Error message should not be empty")
    }

    @Test
    fun `evaluate resolves model info relative to the libraryUri directory not its parent`() {
        val recording = RecordingContentService()
        val libDir = "file:///project/input/cql"
        val request =
            ExecuteCqlRequest(
                fhirVersion = "R4",
                rootDir = null,
                optionsPath = null,
                libraries =
                    listOf(
                        LibraryRequest(
                            libraryName = "UsesCustomModel",
                            libraryUri = libDir,
                            libraryVersion = "1",
                            terminologyUri = null,
                            model = null,
                            context = null,
                            parameters = emptyList(),
                        ),
                    ),
            )

        // Evaluation is expected to fail to resolve the Custom model (no real model info on the
        // classpath); we only assert WHERE the provider looked for it.
        CqlEvaluator.evaluate(request, recording, igContextManager, libraryResolutionManager)

        val modelInfoReads = recording.reads.filter { it.toString().contains("custom-modelinfo") }
        assertTrue(
            modelInfoReads.isNotEmpty(),
            "Expected a model info read attempt for the Custom model, got reads: ${recording.reads}",
        )
        // Use rawPath (path component only) so the assertion is platform-agnostic.
        // On Windows, file:///project/... becomes file:////project/... (UNC form) after
        // Uris.parseOrNull, so toString() equality against the 3-slash form fails.
        // rawPath strips the scheme+authority and is identical on both platforms.
        assertTrue(
            modelInfoReads.any {
                it.rawPath?.endsWith("/project/input/cql/custom-modelinfo-1.0.0.xml") == true
            },
            "ModelInfo must be read from the libraryUri directory. Attempts: $modelInfoReads",
        )
        // The parent-directory path is the regression signature — it must never be attempted.
        // The /cql/ segment in the correct path prevents a false positive here.
        assertFalse(
            modelInfoReads.any {
                it.rawPath?.endsWith("/project/input/custom-modelinfo-1.0.0.xml") == true
            },
            "ModelInfo must not be read from the parent of libraryUri. Attempts: $modelInfoReads",
        )
    }

    // -------------------------------------------------------------------------
    // evaluateDetailed
    // -------------------------------------------------------------------------

    @Test
    fun `evaluateDetailed returns detailed tracing results`() {
        val request =
            ExecuteCqlRequest(
                fhirVersion = "R4",
                rootDir = null,
                optionsPath = null,
                libraries =
                    listOf(
                        LibraryRequest(
                            libraryName = "WithParam",
                            libraryUri = "file:///any/path",
                            libraryVersion = "1",
                            terminologyUri = null,
                            model = null,
                            context = null,
                            parameters = emptyList(),
                        ),
                    ),
            )
        val result =
            CqlEvaluator.evaluateDetailed(request, contentService, igContextManager, libraryResolutionManager)
        assertNotNull(result.response)
        assertTrue(result.response.results.isNotEmpty())
        assertTrue(result.response.results[0].expressions.isNotEmpty())
    }

    @Test
    fun `evaluateDetailed returns defineOrder`() {
        val request =
            ExecuteCqlRequest(
                fhirVersion = "R4",
                rootDir = null,
                optionsPath = null,
                libraries =
                    listOf(
                        LibraryRequest(
                            libraryName = "WithParam",
                            libraryUri = "file:///any/path",
                            libraryVersion = "1",
                            terminologyUri = null,
                            model = null,
                            context = null,
                            parameters = emptyList(),
                        ),
                    ),
            )
        val result =
            CqlEvaluator.evaluateDetailed(request, contentService, igContextManager, libraryResolutionManager)
        assertTrue(result.defineOrder.isNotEmpty())
    }

    // -------------------------------------------------------------------------
    // evaluateStreaming
    // -------------------------------------------------------------------------

    @Test
    fun `evaluateStreaming completes with BreakpointHandler`() {
        val request =
            ExecuteCqlRequest(
                fhirVersion = "R4",
                rootDir = null,
                optionsPath = null,
                libraries =
                    listOf(
                        LibraryRequest(
                            libraryName = "WithParam",
                            libraryUri = "file:///any/path",
                            libraryVersion = "1",
                            terminologyUri = null,
                            model = null,
                            context = null,
                            parameters = emptyList(),
                        ),
                    ),
            )
        val handler =
            object : BreakpointHandler {
                override fun onBeforeExpression(
                    elm: Element,
                    state: State,
                ): BreakpointAction {
                    return BreakpointAction.CONTINUE
                }
            }
        val future =
            CqlEvaluator.evaluateStreaming(request, contentService, igContextManager, libraryResolutionManager, handler)
        future.get(STREAMING_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        assertTrue(future.isDone)
        assertFalse(future.isCancelled)
    }

    @Test
    fun `evaluateStreaming with failing library completes normally with Error expression`() {
        val request =
            ExecuteCqlRequest(
                fhirVersion = "R4",
                rootDir = null,
                optionsPath = null,
                libraries =
                    listOf(
                        LibraryRequest(
                            libraryName = "NonExistentLib",
                            libraryUri = "file:///nonexistent/path",
                            libraryVersion = "1",
                            terminologyUri = null,
                            model = null,
                            context = null,
                            parameters = emptyList(),
                        ),
                    ),
            )
        val handler =
            object : BreakpointHandler {
                override fun onBeforeExpression(
                    elm: Element,
                    state: State,
                ): BreakpointAction {
                    return BreakpointAction.CONTINUE
                }
            }
        val future =
            CqlEvaluator.evaluateStreaming(request, contentService, igContextManager, libraryResolutionManager, handler)
        assertDoesNotThrow { future.get(STREAMING_TIMEOUT_SECONDS, TimeUnit.SECONDS) }
        assertTrue(future.isDone)
    }

    @Test
    fun `evaluateStreaming completes exceptionally when evaluation throws an Error`() {
        // An Error (e.g. NoClassDefFoundError from a dependency mismatch) is not an Exception.
        // If evaluateStreaming only catches Exception, executor.submit swallows the Error and
        // the returned future never completes, so callers block forever.
        val request =
            ExecuteCqlRequest(
                fhirVersion = "R4",
                rootDir = null,
                optionsPath = null,
                libraries =
                    listOf(
                        LibraryRequest(
                            libraryName = "WithParam",
                            libraryUri = "file:///any/path",
                            libraryVersion = "1",
                            terminologyUri = null,
                            model = null,
                            context = null,
                            parameters = emptyList(),
                        ),
                    ),
            )
        val simulated = LinkageError("simulated linkage failure")
        val handler =
            object : BreakpointHandler {
                override fun onBeforeExpression(
                    elm: Element,
                    state: State,
                ): BreakpointAction {
                    throw simulated
                }
            }
        val future =
            CqlEvaluator.evaluateStreaming(request, contentService, igContextManager, libraryResolutionManager, handler)
        val thrown =
            assertThrows<ExecutionException> { future.get(STREAMING_TIMEOUT_SECONDS, TimeUnit.SECONDS) }
        assertSame(simulated, thrown.cause)
        assertTrue(future.isCompletedExceptionally)
    }

    private companion object {
        const val STREAMING_TIMEOUT_SECONDS = 30L
    }
}
