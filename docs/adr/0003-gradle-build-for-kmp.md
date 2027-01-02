---
title: "ADR-0003: Build with Gradle to Add a Kotlin Multiplatform Target"
status: "Proposed"
date: "2027-01-01"
tags: ["build", "gradle", "maven", "kmp", "js", "distribution"]
issues: ["cqframework/cql-language-server#192", "cqframework/cql-language-server#171"]
---

## 1. Context

The team's goal is a JavaScript-only CQL toolchain. ADR-0002 §2.2 plans a permanent in-process `js` implementation
of the client API, backed by a Kotlin Multiplatform (KMP) JS build of the language server (LS). The CQL engine has
already made that move: `cql`, `cql-to-elm`, `elm`, `engine` and `shared` build their `commonMain` code for the JVM,
JS and wasmJs. So the LS needs a build that can compile common Kotlin for the JVM **and** JS.

**Today's build** is Maven, with a single module:

| Concern | Today |
| --- | --- |
| Modules | Parent `cql-ls` (`pom.xml`, packaging `pom`) and `ls/server` (`cql-ls-server`) |
| Kotlin | `kotlin-maven-plugin` 2.3.20, JVM target 17 |
| Artifact | `maven-shade-plugin` replaces the main jar: `ManifestResourceTransformer` (`Main-Class` `org.opencds.cqf.cql.ls.service.MainKt`), `ServicesResourceTransformer`, signature files excluded |
| Quality | spotless 2.44.0 with ktlint 1.2.1; JaCoCo; surefire |
| Publishing | `central-publishing-maven-plugin` and `maven-gpg-plugin`; sources and Dokka javadoc jars in the `package` profile |
| CI | `ci.yml` runs `./mvnw spotless:check` and `./mvnw prepare-package -Pci`; `build.yml` runs `./mvnw deploy -Ppackage` and refuses non-SNAPSHOT versions |
| Build JVM flags | `.mvn/jvm.config`: `--add-exports`/`--add-opens` for `jdk.compiler` |
| Scripts | `deploy_local.sh`, and `scripts/deploy.sh`, `install.sh`, `maintenance.sh`, `setversion.sh`, `test.sh`, `update_cql_version.py` call Maven or edit the POM |

**Clients depend on the artifact, not the build.** vscode-cql (`javaServiceInstaller.ts`, `scripts/download-jar.js`)
and cql-mcp (`src/jvm/jarInstaller.ts`) download `org.opencds.cqf.cql.ls:cql-ls-server:<version>` from Maven Central
as `cql-ls-server-<version>.jar` and run it with `java -jar`.

**What a KMP target needs, and where Maven stands.** These were checked on 2027-01-01 against
`clinical_quality_language` v5.10.0 (the LS's `cql.version`) and Maven Central:

| Need | Maven | Gradle |
| --- | --- | --- |
| Compile `commonMain` for the JVM and JS, and produce klibs, the JS IR output and TypeScript definitions | Not possible. The Kotlin Multiplatform plugin exists only for Gradle; `kotlin-maven-plugin` builds JVM code | The `org.jetbrains.kotlin.multiplatform` plugin |
| Run `commonTest` on the JVM and on Node | Not possible | Built in (Mocha on Node, as upstream uses) |
| **Consume KMP libraries on the JVM** | Maven ignores Gradle module metadata, so it resolves the empty root stubs. Since `cqf-fhir-cr` 4.18.0 (#171), the LS declares seven `-jvm` artifacts by hand (`cqf-fhir-cql-jvm`, `cqf-fhir-utility-jvm`, `engine-jvm`, `engine-fhir-jvm`, `cql-to-elm-jvm`, `elm-jvm`, `cql-jvm`). The clinical-reasoning maintainers won't change their POMs for Maven users, so this list grows with each module that goes KMP | Reads the `.module` metadata and picks the right variant; no hand-declared `-jvm` artifacts |
| **Consume upstream's JS artifacts** | Not possible | `cql-to-elm-js`, `engine-js`, `engine-fhir-js` and `cqf-fhir-api-js` 5.10.0 are published on Maven Central as klibs |
| Build against local upstream checkouts | `mvn install` of each upstream repo, then SNAPSHOT juggling | Composite builds. Upstream already has a "linked builds" pattern (`linked-builds/`, `local.properties` paths) |

**Upstream KMP facts that shape the target setup:**

- Upstream's JS target (`cql.kotlin-multiplatform-conventions`) uses `js { useEsModules(); nodejs(); browser();
  binaries.library(); generateTypeScriptDefinitions() }` and the compiler flag `-Xes-long-as-bigint`. A consumer
  should match the module system and the `Long` representation.
- Upstream builds v5.10.0 with Kotlin 2.3.10 and Gradle 9.3.1. A klib consumer's compiler must be at least as new as
  the producer's; the LS is on 2.3.20.
- Some KMP libraries carry JVM-only code on their JVM variant. `engine-fhir`'s `commonMain` depends on
  `cqf-fhir-api`, whose JVM variant is typealiases onto HAPI (it depends on `hapi-fhir-base`), and its `jvmMain`
  pulls in the HAPI structures. A common source set can compile cleanly for JS and still drag HAPI onto the JVM
  classpath.
- UCUM: `cql-to-elm` declares `expect val defaultLazyUcumService`. The JVM actual uses the Java `ucum` module, and the
  JS actual throws. JS consumers supply one through `createUcumService(...)`.
- Kotlin/JS downloads Node.js and a package manager at build time, and locks JS dependencies in a committed
  `kotlin-js-store/` lock file (upstream commits `kotlin-js-store/yarn.lock`). Build machines need access to those
  downloads or a mirror, the build-time counterpart of ADR-0001's runtime concerns.

Without a KMP target, there'd be little reason to leave Maven: the JVM-only build works, apart from the #171
workaround. **The KMP target is the reason for this decision.**

## 2. Decision

### 2.1 The whole LS builds with Gradle; Maven is removed

- Gradle with the Kotlin DSL and the wrapper (`./gradlew`), on the same Gradle major version as upstream.
- Dependency versions in a version catalog, `gradle/libs.versions.toml`. The pins that matter today (`cql.version`,
  `cqf-fhir-cr.version`, HAPI, Jackson and caffeine, which must move together) keep their names there.
- Shared configuration in `build-logic/` convention plugins, following upstream's layout.
- `mvnw`, `mvnw.cmd`, `.mvn/` and both POMs are deleted in the same change. **There's no period with two build
  systems.**

### 2.2 The switch is build-only

The migration PR changes no Kotlin sources, dependency versions or runtime behaviour. Moving code into common source
sets is separate work, reviewed on its own. This keeps the switch small enough to verify against the Maven build
(§2.7).

### 2.3 The artifact contract doesn't change

- Coordinates stay `org.opencds.cqf.cql.ls:cql-ls-server`, and the Maven Central file stays
  `cql-ls-server-<version>.jar`: the shaded jar is the **main** artifact, as today, not a `-all` classifier.
- The Shadow plugin reproduces the shade configuration: the same `Main-Class`, `mergeServiceFiles()`, and
  `META-INF/*.SF`, `*.DSA` and `*.RSA` excluded. Shadow's defaults don't do this: it names the fat jar with an `-all`
  classifier and publishes the thin jar as the main artifact, which would serve a jar with no dependencies at the URL
  clients download.
- Bytecode stays Java 17 (`jvmTarget` and `release` 17), whatever JDK runs the build.
- `versions.properties` is filtered as Maven does today (`${project.version}`, `${cql.version}`,
  `${cqf-fhir-cr.version}`). Gradle's default `expand()` is a Groovy template and can't resolve dotted or hyphenated
  names, so it uses token replacement.
- Publishing goes to Maven Central with signatures, sources and javadoc jars, using the same publishing plugin as
  upstream (vanniktech `maven-publish`). The SNAPSHOT-only deploy guard in `build.yml` stays.
- The version lives in `gradle.properties`, with `-SNAPSHOT` on master (the release model doesn't change).
- The parent `cql-ls` POM isn't published any more. No client consumes it.

### 2.4 KMP is set up in the build from the start

- The build applies the Kotlin Multiplatform plugin through a convention plugin, with targets **`jvm`** and **`js`**
  (`nodejs()`, ES modules, `-Xes-long-as-bigint`, `binaries.library()`, `generateTypeScriptDefinitions()`), matching
  upstream. `browser()` and `wasmJs` aren't enabled until a client needs them.
- `ls/server` stays a JVM module at first. The first change that moves code to common adds a KMP module that uses the
  convention plugin. Which code moves, and when, is outside this ADR.
- The migration PR proves the toolchain with a trivial common source set whose `commonTest` runs on the JVM and on
  Node in CI.
- `kotlin-js-store/` lock files are committed. CI caches the Node and package-manager downloads.

### 2.5 Rules for common source sets

For every KMP module:

- `commonMain` may depend only on KMP libraries, using their common APIs. JVM-only libraries (HAPI, clinical-reasoning,
  the HL7 validator, lsp4j, cql-formatter, `ucum`) go in `jvmMain` or in JVM-only modules.
- A KMP dependency whose JVM variant brings in a JVM-only library (today `engine-fhir` and `cqf-fhir-api`, §1) is
  checked on the JVM classpath. A dependency-guard task fails the build when a forbidden artifact reaches a common
  module's JVM runtime classpath, and an import rule rejects `ca.uhn.*`, `org.hl7.fhir.*`, `org.opencds.cqf.fhir.*`
  and `java.*` in `commonMain`.
- `commonTest` runs on both targets in CI.

### 2.6 Dependency resolution uses Gradle module metadata

- Upstream BOMs (`cql-bom`, `cqf-fhir-bom`, the HAPI BOM) are imported as platforms.
- The hand-declared `-jvm` artifacts from #171 are removed. Dependencies are declared by their root KMP coordinates
  and resolved through module metadata.
- Local upstream checkouts are linked through `local.properties` paths (for example `cql.repo.path` and
  `cqf.fhir.repo.path`) as composite builds, following upstream's linked-builds pattern. Nothing is linked by default.

### 2.7 The artifact contract is a living set of examples

Clients see only the published jar, so the migration's acceptance criteria are written as concrete examples of what
each client relies on. Each example names the client code that depends on it.

- The examples live in [`docs/contracts/release-artifact.md`](../contracts/release-artifact.md), not in this ADR,
  because they change as clients do, and accepted ADRs aren't rewritten.
- Each example has a stable ID. Automated checks use the ID in their test names, and CI fails when an active example
  has no check.
- For this switch, the Maven-built jar for the same commit is the baseline. The baseline class list and service
  files are generated from it and checked in.
- The examples stay in CI after Maven is removed (`verifyReleaseJar`), so a later Shadow, Kotlin or publishing-plugin
  upgrade can't break clients silently.
- Changing an example's expected value is a change to the client contract.

## 3. Alternatives Considered

- **Stay on Maven and build only the KMP code with Gradle.** **Rejected.** Two build systems for as long as the
  migration lasts: the KMP module handed to Maven through `mavenLocal` or a staging repo, one version kept in sync by
  hand, formatting, coverage and CI configured twice, and an awkward IDE import. The #171 workaround would stay for
  the Maven half.
- **Stay on Maven and wait for Maven KMP support.** **Rejected.** JetBrains supports Kotlin Multiplatform only through
  Gradle, and nothing announced changes that.
- **Switch later, when the first code moves to common.** **Rejected.** The build switch would land mixed with code
  moves, which makes both harder to review and to revert, and the #171 workaround keeps growing in the meantime.
- **Put the multiplatform code in a separate repository.** **Rejected.** It adds a repository to the release chain
  and turns the LS's version into a cross-repo pin, the reason ADR-0002 §3 rejected a separate client repo.
- **Amper or another build tool.** **Rejected.** Upstream uses Gradle, and its conventions and linked builds can be
  reused directly. Amper is still experimental.

## 4. Consequences

- **Positive:** The LS can add JS targets, consume upstream's `-js` klibs, and run common tests on Node. This is the
  prerequisite for ADR-0002's `js` implementation.
- **Positive:** The #171 workaround is removed. Upstream modules that go KMP no longer break the build or need a new
  `-jvm` entry.
- **Positive:** The LS's build looks like upstream's, so contributors who work in both repos see the same structure,
  and testing against local engine or clinical-reasoning changes doesn't need `mvn install` round trips.
- **Negative:** Contributors need a new workflow (`./gradlew`), and everything that calls Maven changes: CI, scripts,
  README and IDE setup.
- **Negative:** Kotlin/JS downloads Node.js and JS packages at build time. Build machines on restricted networks need
  access or a mirror.
- **Negative:** The first Gradle-built release carries the risk that the jar differs in a way §2.7 misses. Mitigation:
  ship it first as a SNAPSHOT and let both clients test it before a release.
- **Follow-up:**
  - The local jar moves from `ls/server/target/` to `ls/server/build/libs/`. Update any tooling outside this repo
    that builds or links the LS with `./mvnw` or reads `target/`.
  - cql-mcp: `docs/ad-hoc-eval-coverage.md` tells contributors to run `./mvnw package` and use
    `ls/server/target/cql-ls-server-<version>.jar`.
  - vscode-cql: no tracked file refers to the Maven build; only local linking of a dev jar changes.
  - Record in the PR whether `.mvn/jvm.config`'s `jdk.compiler` flags are still needed under Gradle, and keep them in
    `gradle.properties` (`org.gradle.jvmargs`) if they are.

## 5. Agent Directives

- **MUST** build, test and format with `./gradlew`. **MUST NOT** add `pom.xml`, `mvnw` or `.mvn/` back.
- **MUST** declare dependency versions in `gradle/libs.versions.toml`, not in individual build files.
- **MUST NOT** hand-declare `-jvm` variants of KMP libraries; declare the root coordinates.
- **MUST NOT** change the published coordinates or the jar name without a superseding ADR and coordinated client
  releases.
- **MUST** keep the examples in `docs/contracts/release-artifact.md` passing in CI (`verifyReleaseJar`). Changing an
  example's expected value is a change to the client contract: it needs coordinated vscode-cql and cql-mcp releases.
- **MUST NOT** add a JVM-only dependency to a `commonMain` source set, or import `java.*`, `ca.uhn.*`,
  `org.hl7.fhir.*` or `org.opencds.cqf.fhir.*` there.
- **MUST** run `commonTest` on the JVM and JS targets in CI for every KMP module.
- **MUST** keep the JS target's settings (ES modules, `-Xes-long-as-bigint`) aligned with upstream's when the pinned
  CQL version changes.
- **MUST** cover any path-handling change with tests for macOS/Linux (`/…`), Windows backslash (`C:\…`) and Windows
  forward slash (`C:/…`) paths.
