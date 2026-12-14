# jar-graph-mcp

Turn compiled Java code into a queryable knowledge graph, so AI assistants can **look up** the structure of a codebase
instead of guessing it.

## Why

LLMs lack a complete picture of the dependencies between classes, methods and interfaces, and it is often hard to give
them enough context to understand the code. Enterprise monoliths are typically built on a deep hierarchy of such
dependencies, which forces you to keep in the workspace even projects you have no need to change, just so the assistant
can see them.

The approach I adopted is the opposite: keep in the workspace only the projects you are actually changing, and give
the model an MCP server able to explore the whole codebase. Dependencies don't need to be checked out: their compiled
JARs are enough.

The MCP server can also work alongside the GitHub MCP server: the graph pinpoints the relevant classes, and GitHub
provides their source code.

## How it works

The graph is built in CI from the artifact the build already produces (e.g. a Spring Boot fat jar), so it always
reflects the latest build of the application, internal dependencies included.

```mermaid
flowchart LR
    JAR[".jar"] --> A["analyzer<br/>bytecode parsing (ASM)<br/>+ override resolution"]
    A --> N[("Neo4j<br/>knowledge graph")]
    N --> M["mcp-server<br/>MCP tools over STDIO<br/>or authenticated HTTP"]
    M --> AI["AI assistant / IDE"]
```

1. **Analyzer**: reads the `.class` files of a JAR, WAR or EAR with [ASM](https://asm.ow2.io/), including the jars
   nested in it (a Spring Boot fat jar's `BOOT-INF/lib`), and extracts classes, interfaces, inheritance, methods,
   method calls and `@Transactional` markers, straight from bytecode (no source code needed). A package filter keeps
   the analysis to the organization's own code ([ADR-0012](docs/adr/0012-read-nested-archives-filter-packages.md)).
   It then works out which methods override which, so that a call to an interface can be followed to the code that
   actually runs.
2. **Knowledge graph**: the model is persisted to Neo4j as nodes and relationships, queryable with Cypher.
3. **MCP server**: exposes the graph to AI assistants as tools of the
   [Model Context Protocol](https://modelcontextprotocol.io/), so the IDE can fetch the exact context of the code
   being changed. Built with Spring AI, it reads the graph only, and its answers are facts from bytecode: an empty
   answer always says why ([ADR-0009](docs/adr/0009-mcp-server-with-spring-ai.md)). The same jar runs locally over
   STDIO, or as a shared server over stateless Streamable HTTP that accepts only OAuth 2.1 access tokens
   ([ADR-0013](docs/adr/0013-stateless-streamable-http-with-oauth.md)).

## Status

| Component | Status |
|-----------|--------|
| Bytecode parser (classes, interfaces, methods, calls, `@Transactional`) | ✅ Done |
| Neo4j persistence (chunked writes, integration-tested with Testcontainers) | ✅ Done |
| Inheritance and override resolution (abstract classes, interface hierarchies) | ✅ Done |
| Bridge methods (generics, covariant return types) | ✅ Done |
| Call resolution (inherited methods, `super` and static calls) | ✅ Done |
| MCP server: `find_implementations`, `describe_class`, `find_callers` (STDIO) | ✅ Done |
| MCP server: guarded read-only Cypher (`query_graph`), graph model resource | ✅ Done |
| MCP server: STDIO transport safe for parallel tool calls, end-to-end test over STDIO | ✅ Done |
| MCP server: stateless Streamable HTTP as an OAuth 2.1 resource server (JWT, RFC 9728 metadata, Origin check) | ✅ Done |
| Nested archives (Spring Boot fat jar, WAR, EAR) and package filter | ✅ Done |
| Parser fidelity (lambdas / method references) | 📋 Planned |
| Analyzer as an AWS Lambda function (SQS FIFO events, package filter from the upload's metadata) | ✅ Done |
| AWS deployment: serverless (Lambda, Aura Free, SQS FIFO), Terraform (ADR-0014) | 🚧 Next |

## Quick start

Prerequisites: JDK 21, Maven 3.9+, Docker.

```bash
# 1. Start Neo4j (browser on http://localhost:7474, user neo4j / password123)
docker compose up -d

# 2. Build the analyzer (runs unit tests)
mvn -pl analyzer -am package

# 3. Analyze a JAR (here: the analyzer itself)
mvn -q -pl analyzer exec:java \
    -Dexec.mainClass=com.jgraph.analyzer.AppAnalyzer \
    -Dexec.args="analyzer/target/analyzer-1.0.0-SNAPSHOT.jar --include com.jgraph.*"
```

> ⚠️ Each run **replaces** the whole graph: one artifact per analysis.

`--include` says which packages are yours, and it is required: a Spring Boot fat jar, a WAR or an EAR also holds the
jars of its libraries, hundreds of times more classes than the application. The analyzer reads your packages wherever
they are, internal libraries in `BOOT-INF/lib` included, and leaves the rest out (`com.acme`, `com.acme.*` and
`com.acme.**` mean the same; `--include-all` analyzes everything).

Settings come from `analyzer/src/main/resources/application.properties` and can be overridden with environment
variables: `NEO4J_URI`, `NEO4J_USERNAME`, `NEO4J_PASSWORD`, and `ANALYZER_INCLUDE` for the package filter (in CI,
e.g. `ANALYZER_INCLUDE=com.acme.*`). The analyzer exits with 0 on success, 1 when the analysis fails, 2 when the input
or the configuration is invalid. It checks the connection to Neo4j before reading the archive, so a wrong address or
password fails in seconds and leaves the graph as it is.

### Use it from an AI assistant

```bash
# 4. Build the MCP server: an executable jar that MCP clients start and talk to over stdin/stdout
mvn -pl mcp-server -am package
```

Register it in an MCP client, e.g. in the `.mcp.json` of a project for Claude Code (Claude Desktop uses the same
`mcpServers` format), with an absolute path to the jar:

```json
{
  "mcpServers": {
    "jar-graph": {
      "command": "java",
      "args": ["-jar", "/absolute/path/to/mcp-server/target/mcp-server-1.0.0-SNAPSHOT.jar"],
      "env": {
        "NEO4J_URI": "bolt://localhost:7687",
        "NEO4J_USERNAME": "neo4j",
        "NEO4J_PASSWORD": "password123"
      }
    }
  }
}
```

The assistant can then answer questions like *"what runs when `PaymentService.pay` is called?"*, *"who calls
`OrderRepository.save`?"* or *"what does `JarReader` contain?"* from the graph instead of guessing:

| Tool | Answers |
|------|---------|
| `find_implementations` | The concrete methods that may run when a method is called: the method itself if it has a body, plus every override. Notes abstract methods with no implementation and Spring Data repositories, implemented at run time. |
| `describe_class` | A class's kind, direct supertypes (flagged when outside the analysis) and subtypes, and declared methods, lambda bodies flagged. |
| `find_callers` | The calls that may run a method: direct calls, plus calls to a method it overrides that may dispatch to it (shown with `through`). "No caller" comes with a note: entry points, framework callbacks and reflection are not visible in bytecode. |
| `query_graph` | Any other question, as read-only Cypher written by the assistant: checked with `EXPLAIN` (no writes, `LOAD CSV`, procedures or admin commands, see [ADR-0010](docs/adr/0010-guard-query-graph-by-plan-operators.md)), run in a read transaction with a timeout and a row limit. |

The resource `graph://model` describes nodes, relationships and the rules of a correct query, for assistants writing
Cypher.

Class names can be simple (`JarReader`) or qualified (`com.jgraph.analyzer.parser.JarReader`): every matching class
and every overload is returned, and the assistant picks.

### Run it as a shared HTTP server

The same jar serves MCP over stateless Streamable HTTP with the `http` profile
([ADR-0013](docs/adr/0013-stateless-streamable-http-with-oauth.md)). It is an OAuth 2.1 **resource server**: it never
logs users in, it validates the access tokens an authorization server (e.g. Amazon Cognito) issued for it. There is no
unauthenticated HTTP mode; for local use without tokens, use STDIO.

```bash
MCP_OAUTH_ISSUER_URI=https://cognito-idp.eu-west-1.amazonaws.com/eu-west-1_AbC123 \
MCP_RESOURCE_URL=https://mcp.example.com/mcp \
MCP_REQUIRED_SCOPE=https://mcp.example.com/mcp/graph:read \
java -jar mcp-server/target/mcp-server-1.0.0-SNAPSHOT.jar --spring.profiles.active=http
```

| Variable | Meaning | Required |
|----------|---------|----------|
| `MCP_OAUTH_ISSUER_URI` | The only trusted issuer; its signing keys are found through its discovery document | yes |
| `MCP_RESOURCE_URL` | Public URL of the MCP endpoint: tokens must carry it in `aud`, and the metadata publishes it | yes |
| `MCP_REQUIRED_SCOPE` | Scope every request needs, as the issuer writes it (Cognito: `<resource server id>/graph:read`) | yes |
| `MCP_ALLOWED_ORIGINS` | Comma-separated `Origin` values accepted from browser-based clients; empty refuses them all | no |
| `SERVER_ADDRESS`, `SERVER_PORT` | Listen address and port; `127.0.0.1:8080` by default (`0.0.0.0` in a container) | no |

A missing required variable stops the server at startup. A request without a valid token gets `401` with a
`WWW-Authenticate` header pointing at `/.well-known/oauth-protected-resource/mcp` (RFC 9728), where an MCP client
reads which authorization server to use and which scope to ask for; a valid token without the scope gets `403`.
Tokens are checked locally on every request: `RS256` signature against the issuer's keys, expiry, issuer, and
audience, so a token issued for another service of the same issuer is refused.

### Example queries

Run them in the Neo4j Browser after analyzing the analyzer's own JAR.

Which classes implement an interface?

```cypher
MATCH (c:Class)-[:IMPLEMENTS]->(:Class {fqcn: 'com/jgraph/analyzer/repository/GraphRepository'})
RETURN c.fqcn AS implementation
```

What does `main` reach within two calls?

```cypher
MATCH (:Method {name: 'main'})-[:CALLS*1..2]->(m:Method)<-[:DECLARES]-(:Class)
RETURN DISTINCT m.signature AS reachable
```

A call often targets an interface or an abstract method. Follow `OVERRIDES` to the code that may actually run, only
for calls that dispatch at run time (not for `super` or static calls):

```cypher
MATCH (caller:Method)-[call:CALLS]->(declared:Method {name: 'save'})<-[:OVERRIDES*0..]-(impl:Method)
WHERE NOT impl.isAbstract
  AND (impl = declared OR call.invocation IN ['VIRTUAL', 'INTERFACE'])
RETURN DISTINCT caller.signature AS caller, impl.signature AS resolvedTarget
```

Which classes extend a library type?

```cypher
MATCH (c:Class)-[:EXTENDS]->(s:Class)
WHERE s.fqcn STARTS WITH 'org/objectweb/asm/'
RETURN c.fqcn AS class, s.fqcn AS superclass
```

Which library or JDK methods does a class depend on?

```cypher
MATCH (:Class {fqcn: 'com/jgraph/analyzer/parser/ModelBuildingClassVisitor'})-[:DECLARES]->(m)-[:CALLS]->(ext:Method)
WHERE NOT ()-[:DECLARES]->(ext)
RETURN m.name AS method, collect(DISTINCT ext.signature) AS externalCalls
```

## Graph model

```
(:Class {fqcn, simpleName, kind, isAbstract})-[:EXTENDS]->(:Class)             class -> superclass, interface -> superinterface
(:Class)-[:IMPLEMENTS]->(:Class)                                               class -> interface
(:Class)-[:DECLARES]->(:Method {signature, name, descriptor, returnType, parameterTypes,
                                visibility, isStatic, isAbstract, isBridge, isTransactional})
(:Method)-[:CALLS {invocation, receiver}]->(:Method)                          declared method that is called
(:Method)-[:OVERRIDES]->(:Method)                                              nearest overridden declaration
```

- `fqcn` is the JVM internal name (`com/acme/OrderService`); `signature` is `owner#name + descriptor`, unique even
  across overloads.
- Classes and methods referenced but not included in the analysis (JDK, libraries) appear as nodes without a
  `DECLARES` relationship.
- `kind` is one of `CLASS`, `INTERFACE`, `ENUM`, `RECORD`, `ANNOTATION`. Supertypes added implicitly by the compiler
  (`java/lang/Object`, `Record`, `Enum`, `annotation/Annotation`) are not linked: they would only add supernodes.
- `OVERRIDES` follows the Java rules (no static, private or constructor overrides; package-private only within the same
  package) and is computed at ingestion time ([ADR-0006](docs/adr/0006-resolve-overrides-at-ingestion.md)).
- Bridge methods generated by javac (generics, covariant return types) stay in the graph with `isBridge = true`, but
  never own an `OVERRIDES`: it starts from the method the developer wrote
  ([ADR-0007](docs/adr/0007-keep-bridge-methods-and-attribute-overrides.md)). Queries that list methods should add
  `WHERE NOT m.isBridge`.
- `CALLS` points to the method the call refers to in the source code, like the IDE's "Go to Declaration": for
  `sub.inherited()` it is the superclass declaration, even though bytecode names the subclass. `receiver` keeps the
  type named in bytecode, `invocation` the instruction (`VIRTUAL`, `INTERFACE`, `SPECIAL`, `STATIC`)
  ([ADR-0008](docs/adr/0008-point-calls-at-declared-method.md)).

### Known limitations

- Virtual calls resolved to a superclass declaration also return overrides from sibling subclasses, which the receiver
  can never be: a superset that always includes the right answer.
- Methods inherited from outside the analysis (e.g. `name()` of an enum, methods of a framework superclass) stay on a
  node named after the receiver, without `DECLARES`.
- Calls that target a visibility bridge directly (a public class inheriting from a package-private one) resolve to the
  bridge, one `CALLS` away from the real method.
- Methods of JDK or library supertypes are unknown, so implementing them (e.g. `Comparable#compareTo`) creates no
  `OVERRIDES` relationship.
- Calls through lambdas and method references (`invokedynamic`) are not captured yet.

## Architecture decisions

Significant design decisions, with their context and trade-offs, are recorded as
[Architecture Decision Records](docs/adr/README.md).

## Tests

```bash
mvn -pl analyzer -am test       # unit tests
mvn -pl analyzer -am verify     # + integration tests against a real Neo4j (Testcontainers, requires Docker)
mvn -pl mcp-server -am verify   # + MCP tools, on a graph written by the analyzer itself, and both transports
```

The HTTP security tests need no cloud account: the test plays the authorization server, signing tokens with a key it
generates and publishing the public key, so the server validates them exactly as in production.

## Roadmap & cloud vision

The MCP server works end to end locally and is ready to run as a shared, authenticated service. The next step is a
serverless, event-driven deployment on AWS, built as the minimal infrastructure that makes the system work and costs
close to nothing while idle ([ADR-0014](docs/adr/0014-serverless-deployment-on-aws.md)):

1. **Ingestion**: uploading a JAR to Amazon S3 emits an event that Amazon EventBridge routes to an Amazon SQS FIFO
   queue, so analyses run one at a time, in upload order.
2. **Analysis**: an AWS Lambda function parses the JAR and populates a Neo4j Aura Free database; the packages to
   analyze travel with the upload, as object metadata.
3. **MCP server**: the same jar runs on AWS Lambda behind a function URL, with the `http` profile (stateless, so any
   execution environment answers any request). No VPC, NAT gateway or load balancer.
4. **Security**: MCP clients authenticate with OAuth 2.1, as required by the MCP authorization specification, with
   Amazon Cognito as the authorization server (Essentials plan, for resource indicators); each function has its own
   least-privilege IAM role, and the database password never enters the Terraform state.
5. **Infrastructure as code**: the whole AWS infrastructure is provisioned with Terraform.

## License

[Apache License 2.0](LICENSE)
