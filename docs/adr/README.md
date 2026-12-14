# Architecture Decision Records

Format: [Michael Nygard's ADR](https://cognitect.com/blog/2011/11/15/documenting-architecture-decisions)
(see [ADR-0001](0001-record-architecture-decisions.md)). Accepted ADRs are never edited: a new ADR supersedes them.

| ADR | Title | Status |
|-----|-------|--------|
| [0001](0001-record-architecture-decisions.md) | Record architecture decisions | Accepted |
| [0002](0002-one-artifact-per-analysis-run.md) | One artifact per analysis run | Accepted |
| [0003](0003-chunked-graph-writes.md) | Chunked graph writes with managed transactions | Accepted |
| [0004](0004-secrets-from-environment-variables.md) | Database credentials from environment variables | Accepted |
| [0005](0005-integration-tests-with-testcontainers.md) | Integration-test graph persistence against a real Neo4j | Accepted |
| [0006](0006-resolve-overrides-at-ingestion.md) | Resolve inheritance and method overrides at ingestion time | Accepted |
| [0007](0007-keep-bridge-methods-and-attribute-overrides.md) | Keep bridge methods and attribute their overrides to the bridged method | Accepted |
| [0008](0008-point-calls-at-declared-method.md) | Point calls at the declared method and record how they are invoked | Accepted |
| [0009](0009-mcp-server-with-spring-ai.md) | MCP server with Spring AI: STDIO first, read-only graph queries | Accepted |
| [0010](0010-guard-query-graph-by-plan-operators.md) | Guard query_graph by plan operators, not only by query type | Accepted |
| [0011](0011-serialize-stdio-tool-calls.md) | Serialize tool calls over STDIO with immediate execution | Accepted |
| [0012](0012-read-nested-archives-filter-packages.md) | Read nested archives, analyze the packages chosen by configuration | Accepted |
| [0013](0013-stateless-streamable-http-with-oauth.md) | Serve MCP over stateless Streamable HTTP, as an OAuth 2.1 resource server | Accepted |
| [0014](0014-serverless-deployment-on-aws.md) | Deploy on AWS Lambda with Neo4j Aura Free, provisioned with Terraform | Accepted |
| [0015](0015-function-url-resource-url-in-two-applies.md) | Give the MCP server its function URL in a second apply | Accepted |
