---
title: "ADR-0002: A TypeScript Client API with a Temporary JVM Implementation"
status: "Proposed"
date: "2026-12-27"
tags: ["architecture", "kmp", "client", "jvm", "distribution", "jar", "restricted-networks"]
issues: ["cqframework/cql-language-server#180"]
supersedes: ["cqframework/cql-mcp ADR-0001"]
---

## 1. Context

The language server (LS) is a server process. It speaks LSP on stdio and DAP on a TCP socket. Its clients are:

- **vscode-cql**, which uses LSP and DAP, as editors do;
- **cql-mcp**, a Node MCP server, which uses LSP `executeCommand` and DAP;
- **cql-notebook**, a standalone VS Code notebook extension, which uses LSP `executeCommand` and DAP, plus a
  companion JVM of its own;
- **a CI/CD CLI**, which is planned.

The LS is gaining an operations layer: named `cql/*` operations with JSON requests and responses, reachable as LSP
custom requests, with the existing `executeCommand` IDs as aliases. cql-mcp, cql-notebook and the CLI need a way to
call those operations.

The team's goal is a JavaScript-only toolchain. The LS internals will move to Kotlin Multiplatform (KMP) and compile
to JS, as the CQL engine already has. No Java consumer of the LS needs to be supported. Until then, the LS has to
run in a JVM, and some capabilities can't run in JS even after the internals do, until upstream catches up:

| Capability | Blocked by |
| --- | --- |
| FHIR-backed evaluation (test cases, Execute CQL), tracing of FHIR runs, the current debugger | `engine-fhir` has no JS FHIR model resolver yet |
| FHIR operations (`$apply`) | `clinical-reasoning` is JVM-only |
| Test-case profile validation | HAPI `ValidationEngine` is JVM-only, with no KMP path planned |

So RPC to a JVM is a **transition**, not the end state. cql-mcp is a Node process, cql-notebook runs in VS Code's
extension host, and the CLI is a Node program. Once the operations run in JS, none of them has a reason to start a
JVM or use RPC; they can call the JS build in-process. vscode-cql is different: VS Code's language and debug
integration is built on LSP and DAP, so it keeps both, talking to a Node server process.

Three clients already have their own code to find Java and the `cql-ls-server` jar, and each behaves differently:

| Client | Implementation | Behaviour |
| --- | --- | --- |
| cql-mcp | `src/jvm/*`, cql-mcp ADR-0001 | Env path, cache, copy from vscode-cql, a configured repo, the `settings.xml` mirror, Maven Central; `HTTPS_PROXY` / `NODE_EXTRA_CA_CERTS`; SHA-1 check; lazy start; pin 5.2.0 |
| cql-notebook | `src/languageServer/lsLocator.ts`, `jarDownloader.ts`, cql-notebook ADR-0004 | Setting path or Maven Central download into extension storage; fetch, then a system-curl fallback to get around VS Code's proxy agent; SHA-256 check; no mirror support; pin 5.1.0 |
| vscode-cql | `javaServiceInstaller.ts` | Maven Central download into the extension folder |

cql-notebook's companion evaluator (cql-notebook ADR-0009) is compiled against the fat jar and imports LS internals
(`IgStandardRepository`, `Converters`) to keep a long-lived engine session, which the LS couldn't host.

Other facts that shape the decision:

- **Distribution is GitHub Releases only.** Publishing to the npm registry needs CQF principals' approval, so
  clients can't install a shared package from a registry at install time; they have to bundle it.
- **The client must match the jar.** It depends on operations and DAP behaviour in a specific jar version, so the
  two have to be released together.
- **cql-notebook is a standalone extension** (cql-notebook ADR-0004). It can't depend on vscode-cql or share its
  processes.

## 2. Decision

### 2.1 One typed TypeScript client API, designed as the in-process API

`packages/client` in this repo is the one way cql-mcp, cql-notebook and the CLI call the LS:

- **One typed async function per `cql/*` operation**, with JSON-shaped requests and responses, generated from the
  operation definitions in this repo, alongside the operations' JSON Schemas.
- **It's designed as the in-process API from the start.** Callers never see processes, RPC or Java. When the
  operations run in JS, the implementation changes and the calls don't.
- **Debugging:** during the transition, the API exposes the jar's DAP connection.
- vscode-cql keeps using LSP and DAP directly. It may adopt the launcher (§2.4) without using the rest of the API.

### 2.2 Exactly two implementations

| Implementation | What it does | Lifetime |
| --- | --- | --- |
| `jar` | Calls the LS jar over LSP custom requests and DAP, through the launcher (§2.4) | **Temporary.** Deleted under §2.8 |
| `js` | Calls the KMP JS build in-process through `execute(operation, requestJson)`, in a worker thread | **Permanent.** Ships when every capability runs in JS |

- **One switch, no mixing:** clients use `jar` for every operation until every capability in §1's table runs in JS
  (or is dropped). Then every client moves to `js` in one release and `jar` is deleted (§2.8). There's no
  per-operation routing and no period where some operations run in-process and others in the jar. Running a JVM
  path and a JS path side by side doubles the maintenance and testing, and every operation would need parity with
  its other half while both ship.
- **`js` may be built and parity-tested before the switch,** behind the same API, but it isn't shipped to clients
  until it covers everything.
- **The `jar` implementation isn't a parallel project.** It replaces the Java bridges cql-mcp and cql-notebook
  already maintain (§1).
- **No other RPC transports.** There's no pluggable protocol layer and no separate "service mode". Each would be a
  second RPC protocol built only to be deleted, and in the end state these clients use no RPC at all.
- **Worker thread:** the engine is synchronous Kotlin/JS. Running `js` off the main thread keeps MCP requests and
  the shared VS Code extension host responsive and makes cancellation possible.

### 2.3 One repo, one version, a handshake

- The jar, `packages/client` and (later) the JS build come from the same commit and carry the same version.
- On connect, the `jar` implementation checks the server's version and operations-protocol version. On a mismatch,
  including when the user overrides `CQL_LS_VERSION`, it fails with an error that names both versions.
- Each client pins one version: the `packages/client` it bundles. The jar version comes from that package. It's no
  longer a separate constant like cql-mcp's `DEFAULT_CQL_LS_VERSION`.

### 2.4 The launcher: cql-mcp ADR-0001's rules carry over

The `jar` implementation includes a launcher that finds Java and resolves the jar. These cql-mcp ADR-0001 sections
carry over unchanged:

- **§2.1:** don't bundle the jar; resolve exactly one released version; SNAPSHOTs only through `CQL_LS_JAR_PATH`.
- **§2.3:** the resolution order, with the changes in §2.5 below.
- **§2.4:** `settings.xml` is used only for `<mirrors>` and `<servers>`; never look in the local Maven repository.
- **§2.5:** proxies and TLS come from `HTTPS_PROXY`/`HTTP_PROXY`/`NO_PROXY` and `NODE_EXTRA_CA_CERTS`, through
  `undici`'s `EnvHttpProxyAgent`.
- **§2.6:** check the checksum and size, use a stall timeout, and write through a per-process temp file.
- **§2.7:** Java is located (`JAVA_HOME`, then `PATH`, version 17 or newer) and never installed.
- **§2.8:** exact npm dependency pins.

One rule is generalized. cql-mcp ADR-0001 §2.2 ("resolve after connecting") becomes **resolve lazily**: a client
finds Java and the jar on its first call, never during its own startup handshake (MCP `initialize`, extension
activation, CLI start-up). A client that's started but never called never needs Java.

The JVM's own network traffic (FHIR packages) stays governed by cql-language-server ADR-0001.

### 2.5 Changes to jar resolution

- **One shared cache** for every client: `CQL_LS_JAR_DIR`, or `~/.cqframework/jars` (name to confirm). The cql-mcp
  cache (`CQL_MCP_JAR_DIR` or `~/.cql-mcp/jars`) stays a read-only fallback, so existing users don't download again.
- **Installed-extension copies** cover cql-notebook as well as vscode-cql. The rule against running a jar in place
  from an extension folder stays: copy it into the cache first.
- **Environment variable names** (`CQL_LS_JAR_PATH`, `CQL_LS_VERSION`, `CQL_LS_MAVEN_*`) keep working.
- **Checksums:** verify SHA-256 when the repository publishes it, otherwise SHA-1. This combines cql-mcp's SHA-1 rule
  with cql-notebook's SHA-256 rule.
- **Transport fallback:** if cql-notebook's system-curl fallback is still needed for VS Code's proxy agent, it moves
  into the launcher behind an option.

### 2.6 One JVM per client process

The LS's `Main.kt` serves one stdio client. Each client process starts its own jar, and jars aren't shared across
processes or extensions. When vscode-cql and cql-notebook are both active in one window, that's two JVMs. This is
accepted until combining the extensions is approved.

`cql/session.*` operations host cql-notebook's incremental-evaluation sessions in the LS. cql-notebook's companion JVM
is then retired, and nothing outside this repo compiles against the jar's internal classes.

### 2.7 Clients bundle it

`packages/client` is a GitHub Release asset of this repo. Each client references the asset URL and bundles it at
build time (esbuild), into cql-mcp's release tarball, the CLI tarball and cql-notebook's VSIX.

### 2.8 Deletion criteria for the `jar` implementation

The `jar` implementation and its launcher are deleted when every capability in §1's table runs in JS or has been
dropped. At that point:

- delete the `jar` implementation, the launcher and the lsp4j dependency;
- `packages/client` keeps the same API, backed only by `js`;
- mark §2.2's `jar` row and §2.4–§2.6 Deprecated in a superseding ADR.

Any new operation that can't run in JS requires a note explaining why, so the JVM-only surface doesn't grow.

## 3. Alternatives Considered

* **Each client keeps its own Java and jar bootstrap.** **Rejected.** Three implementations already behave
  differently (§1), and the CLI would add a fourth.
* **Leave the launcher in cql-mcp; other clients depend on cql-mcp.** **Rejected.** cql-notebook and the CLI would
  depend on the MCP repo, the reverse of the intended dependencies, and MCP releases would gate them.
* **A pluggable client with swappable RPC transports (LSP, a service-mode JSON-RPC, others).** **Rejected.** Only two
  implementations are ever needed: the jar now and in-process JS later. Extra transports would be built only to be
  deleted.
* **Route each operation to `js` as soon as the JS build supports it.** **Rejected.** It would give earlier
  Java-free paths for some operations, but it means shipping and testing a JVM and a JS implementation side by side
  for the whole migration, which is too much maintenance.
* **A separate repo for the client.** **Rejected for now.** It adds a repo to the release chain and turns the
  client/jar version lock into a cross-repo pin.
* **A JVM CLI (picocli in the jar).** **Rejected.** Java CLIs are common in FHIR tooling only because the libraries
  were JVM-only. In a JS end state, a JVM CLI would be the one artifact that still needs Java.
* **Speak MCP from the jar.** **Rejected**, for cql-mcp ADR-0006 §3's reasons: MCP clients time out during
  `initialize` while a JVM starts or a jar downloads; crash isolation; tool text changes faster than jar releases.
* **Share one JVM across extensions and processes.** **Deferred.** It needs multi-client support in the LS and
  coordination between extensions that may not both be installed.
* **A Docker image with Node, a JDK and the jar.** **Deferred.** The CLI is the better candidate. An MCP image would
  break host-native paths (cql-mcp ADR-0003).
* **Bundle a JDK.** **Rejected.** Same reasons as cql-mcp ADR-0001 §2.7, and it adds hundreds of MB per platform.

## 4. Consequences

* **Positive:** Clients code against one typed API that doesn't change when operations move from the jar to JS.
* **Positive:** Every client behaves the same way on restricted networks, with one launcher and one set of tests.
* **Positive:** After the switch, cql-mcp, cql-notebook and the CLI need no Java at all.
* **Positive:** Only one implementation ships at any time, so there's never a JVM/JS split to test per operation.
* **Negative:** No client gets a Java-free path until the last JVM-only capability moves to JS. The slowest
  upstream dependency sets the date.
* **Positive:** Removing the JVM is one change in one repo, with no client API changes.
* **Negative:** cql-mcp's `src/jvm`, `src/lsp` and `src/dap` move out of cql-mcp. cql-mcp picks up launcher fixes by
  bumping its bundled `packages/client`.
* **Negative:** Two JVMs per window when vscode-cql and cql-notebook are both active.
* **Negative:** The install URL for GitHub-only distribution includes the version, unless a version-free asset name
  is adopted.
* **Follow-up:**
  - Set cql-mcp ADR-0001's status to "Superseded by cql-language-server ADR-0002" and update cql-mcp's ADR index.
  - Revise cql-mcp ADR-0006 §2.3 (npm and MCP Registry publishing) to GitHub Releases only.
  - vscode-cql#94 follows the launcher rules once vscode-cql adopts it.
  - cql-notebook supersedes the bootstrap part of its ADR-0004, and ADR-0009 (companion evaluator) once
    `cql/session.*` exists.
  - Add `doctor` and `install-backend` commands to cql-mcp and the CLI, so the jar can be fetched outside a tool
    call or command.

## 5. Agent Directives

Every directive from cql-mcp ADR-0001 §5 still applies to the launcher. Read "before the MCP transport has connected"
as "during a client's startup handshake". In addition:

* **MUST** generate the client API from the operation definitions; don't hand-write per-operation wrappers.
* **MUST NOT** expose processes, transports or Java in the client API.
* **MUST NOT** add a third implementation or another RPC transport without a superseding ADR.
* **MUST NOT** add an operation that can't run in JS without recording why (§2.8).
* **MUST** release the jar and `packages/client` together, with the same version, and keep the version handshake.
* **MUST** run the `js` implementation off the main thread.
* **MUST** keep the cql-mcp cache as a read fallback until a major version removes it.
* **MUST** cover any path-handling change with tests for macOS/Linux (`/…`), Windows backslash (`C:\…`) and
  Windows forward slash (`C:/…`) paths.
