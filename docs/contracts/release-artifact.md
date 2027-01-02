# Release Artifact Contract

**Decision:** [ADR-0003 §2.7](../adr/0003-gradle-build-for-kmp.md#27-the-artifact-contract-is-a-living-set-of-examples)

This is the contract between the published language server jar and the clients that download it. Clients see only
the artifact at Maven Central, not the build that made it. So the contract is written as concrete examples of what
each client relies on, and each example names the client code that depends on it.

## Rules

- **IDs are stable.** Don't reuse an ID. Retire an example by marking it *Retired* with the date and the reason.
- **Every active example has an automated check,** unless it's marked *Manual*. The check's test name starts with the
  ID (for example `A5 no class file above Java 17`). CI fails when an active, non-manual ID has no test.
- **Changing an expected value changes the client contract.** It needs coordinated vscode-cql and cql-mcp releases,
  and the PR has to say so.
- **Add an example when a client starts relying on something new** about the artifact, in the same PR that changes
  the client or the artifact.
- **Baselines are data, not hand-written.** The baseline class list and `META-INF/services` contents (A6, A8) are
  generated from a known-good jar and checked in next to the tests. They're regenerated on purpose, in their own
  commit, with the reason in the PR.

## How it's checked

- **A1–A9:** the `verifyReleaseJar` task, which runs after the fat jar is built, in CI and before every publish.
  A1 and A2 check the file layout locally, and check the real URLs during the staging dry run.
- **A10, A15:** checked during the Maven Central staging dry run and the release workflow.
- **A11–A13:** *Manual*, or a CI job in the client repo. Run for the Maven → Gradle switch, and before the first
  release built by a changed toolchain (Gradle, Kotlin, Shadow or publishing-plugin upgrades).
- **A14:** CI, for every KMP module.

For the Maven → Gradle switch (#192), the baseline is the Maven-built jar for the same commit.

## Examples

`V` is the released version.

| ID | Given | When | Then | Relied on by |
| --- | --- | --- | --- | --- |
| A1 | Version `V` published (to staging for the dry run) | `GET …/org/opencds/cqf/cql/ls/cql-ls-server/V/cql-ls-server-V.jar` | 200, and the jar contains the LS classes **and** its dependencies (for example `org/eclipse/lsp4j/`, `ca/uhn/fhir/`, `org/hl7/elm/r1/`). The fat jar is the main artifact, with no `-all` classifier | vscode-cql `javaServiceInstaller.ts`, `scripts/download-jar.js`; cql-mcp `src/jvm/jarInstaller.ts`, CI |
| A2 | The same | `GET …/cql-ls-server-V.jar.sha1` | 200, and its first 40 characters equal the jar's SHA-1 | cql-mcp `jarInstaller.ts` (runtime) and `ci.yml` (`sha1sum -c`) |
| A3 | The jar | Read `META-INF/MANIFEST.MF` | `Main-Class: org.opencds.cqf.cql.ls.service.MainKt` | both clients start it with `java -jar` |
| A4 | The jar on Java 17 | `java -jar` and an LSP `initialize` request on stdin | An `initialize` result on stdout, nothing but logs on stderr | both clients |
| A5 | The jar | Read every class file's major version, outside `META-INF/versions/` | None is above 61 (Java 17) | vscode-cql's "Java 17 or newer" requirement; both clients' Java detection |
| A6 | The Maven baseline jar | Compare `META-INF/services/*` file names and lines | Identical | HAPI, the validator and logback load through the service loader |
| A7 | The jar | Read `versions.properties`; send `getVersionInfo` | No `${` left; `cql-ls-server.version` is `V`, the engine and cql-to-elm versions equal the catalog's `cql` version | vscode-cql `cqlLanguageClient.ts` (`getVersionInfo`); ADR-0002 §2.3 handshake |
| A8 | The Maven baseline jar | Compare the class list and the other resources (logging configuration included) | Identical, or each difference explained in the PR | stderr log format shown by vscode-cql; runtime behaviour in general |
| A9 | The jar | List `META-INF/` | No `*.SF`, `*.DSA` or `*.RSA` | `java -jar` fails on a fat jar carrying stale signatures |
| A10 | The release | List the Central files for `V` | `.asc` signatures for the jar, POM, sources and javadoc | Central's publishing rules |
| A11 | The Gradle-built jar as `CQL_LS_JAR_PATH` | cql-mcp `npm run test:integration -- --forbid-pending` and `npm run smoke` | Both pass | cql-mcp |
| A12 | The Gradle-built jar in a local vscode-cql build | Open a CQL project; hover; Execute CQL; start a debug session | Diagnostics, hover, results and a stop at a breakpoint, as with the Maven jar | vscode-cql |
| A13 | The same commit | Run the tests under Maven and under Gradle | The same number of tests runs and passes | — |
| A14 | A trivial common source set | `./gradlew` `jvmTest` and `jsNodeTest` in CI | Both run and pass | the KMP toolchain (§2.4) |
| A15 | A non-SNAPSHOT version on master | The `build.yml` deploy job | It refuses to deploy | the release model |

## Change log

| Date | Change |
| --- | --- |
| 2027-01-01 | A1–A15 defined for the Maven → Gradle switch (#192) |
