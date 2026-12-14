# 14. Deploy on AWS Lambda with Neo4j Aura Free, provisioned with Terraform

Date: 2026-12-02

## Status

Accepted, amended by [ADR-0015](0015-function-url-resource-url-in-two-applies.md) (resource URL set in a second
apply). Replaces the deployment target assumed by [ADR-0013](0013-stateless-streamable-http-with-oauth.md) (an ECS
service behind a load balancer); the decisions of ADR-0013 on transport and authorization are unchanged.

## Context

The project has run only on a developer machine: the analyzer is a command line tool writing to a local Neo4j, the MCP
server talks STDIO to a local assistant or, since ADR-0013, stateless Streamable HTTP as an OAuth 2.1 resource
server. The target architecture recorded so far is event driven on AWS: an uploaded artifact starts an analysis, and
the MCP server is a shared network service, everything provisioned with Terraform.

The deployment is a showcase, not a product: few users, used for demos, idle most of the time. The goal is the
**minimal infrastructure that makes the system work**, at a cost close to zero while idle, on an AWS account without
free tier credits. The developer writes the Terraform.

**Database, checked in the Neo4j documentation** (2026-12-02). Neo4j Aura is Neo4j operated by Neo4j itself, in its
own cloud accounts. AuraDB Free costs nothing and allows one instance, 200,000 nodes, 400,000 relationships and 1 GB;
it has no backups, pauses after three days without activity (resumed from the Aura console without data loss) and is
deleted if left paused too long (the Neo4j pages say 30 or 90 days). It is reached on a public endpoint,
`neo4j+s://<id>.databases.neo4j.io` (TLS required); private connectivity and IP filtering exist only on the higher paid
tiers. Database users and roles are not available on the Free tier: the only user, `neo4j`, can write.

**Compute and network.** Whoever calls Aura must reach the internet: Aura runs in Neo4j's account, so even when it is
hosted on AWS it is a third-party service for our VPC. The MCP server must also reach the discovery document and the
JWKS of the authorization server (ADR-0013), a public endpoint. On ECS, tasks in private subnets need a NAT Gateway
for both (about 35 USD a month per Availability Zone); VPC endpoints reach AWS services but not Aura. A Lambda function
outside any VPC reaches the internet with no network resource at all.

**Lambda, checked in the AWS documentation** (2026-12-02). A function runs at most 15 minutes, with up to 10 GB of
memory and up to 10 GB of ephemeral storage (`/tmp`). A function URL is a free HTTPS endpoint on an AWS domain
(`https://<id>.lambda-url.<region>.on.aws/`); with auth type `NONE` its resource-based policy lets any principal
invoke it through the URL, and authentication is left to the function. Buffered function URL responses are limited to
6 MB. SnapStart (Java 11 and later) snapshots the initialized execution environment and restores it instead of
starting the JVM: everything initialized before the snapshot (cached credentials, open connections) is shared by every
restored environment, and it works only on published versions and with at most 512 MB of ephemeral storage. AWS
Lambda Web Adapter, an open-source extension, runs an unchanged web application inside Lambda by forwarding the
invocation to its HTTP port.

**Concurrency, checked on the account** (2026-12-02). Every analysis wipes the database before writing (ADR-0002):
two analyses running together would interleave and leave a graph mixing both artifacts, or neither. Analyses must
run one at a time. Reserved concurrency would cap the analyzer at one execution, but Lambda lets an account reserve
concurrency only while leaving at least 100 executions unreserved, and this account's limit is **10** concurrent
executions (new accounts get a low limit; the usual default is 1,000, raised through Service Quotas). The limit is
shared by all functions: with 10, the MCP server alone would be throttled beyond 10 simultaneous requests.
An asynchronous invocation that fails is retried only twice, within minutes, while an analysis may take up to 15.

**Secrets.** A Systems Manager Parameter Store `SecureString` parameter is encrypted with KMS; standard parameters are
free. The AWS managed key `aws/ssm` lets every IAM principal of the account decrypt, so with that key access is decided
by `ssm:GetParameter` alone. Terraform stores every attribute it writes in its state, a `sensitive` value included;
since Terraform 1.11, write-only arguments (`value_wo` on `aws_ssm_parameter`) send a value to the provider without
storing it in the state, fed by `ephemeral` variables, and a companion `value_wo_version` tells Terraform when to send
it again.

Options considered:

- **Database.** Aura Free: free, managed, with the limits above. Aura Professional: from about 65 USD a month. Neo4j in
  a container on ECS with EFS: we would own a stateful database (backups, upgrades, disks). Amazon Neptune: never scales
  to zero (tens of USD a month at minimum), reachable only from inside a VPC (so Lambda in a VPC and a NAT Gateway
  for the authorization server), and it speaks openCypher, not Neo4j's Cypher: `query_graph` relies on `EXPLAIN` and
  Neo4j plan operators (ADR-0010) and the tools on Neo4j syntax such as `COLLECT { }` subqueries. `GraphRepository`
  keeps a Neptune adapter possible; it is not this decision.
- **Compute.** ECS on Fargate: no cold starts, but an Application Load Balancer (about 16 to 20 USD a month while it
  exists), plus VPC, subnets and security groups; private subnets add a NAT Gateway. Lambda outside a VPC: pay per
  invocation, no network to build, a function URL instead of a load balancer; cold starts of a Spring Boot application.
- **Network for ECS, had it been chosen.** Private subnets with a NAT Gateway (standard, costly), private subnets with
  VPC endpoints only (cannot reach Aura), public subnets with public task IPs and closed security groups (cheap, no
  defence in depth), a NAT instance (cheap, a server to maintain). Lambda makes the question moot.
- **Neo4j password.** Written by Terraform as a plain `value` (in clear text in the state), a Lambda environment
  variable (visible in the console and in the state), Secrets Manager (0.40 USD a month per secret, for rotation Aura
  Free does not need), Parameter Store `SecureString` written through a write-only argument.
- **Reading the password.** ECS can inject a parameter as an environment variable; Lambda cannot. Spring Cloud AWS
  (`spring.config.import=aws-parameterstore:`) reads it at startup into an ordinary Spring property; the AWS Parameters
  and Secrets Lambda Extension serves it on a local HTTP endpoint the code must call; our own SDK call would rewrite
  the first.
- **Starting the analysis, one at a time.** An S3 event notification invoking the function directly, capped by
  reserved concurrency 1: the simplest, but impossible until the quota is raised, and the guarantee is one number in
  a configuration. A lock in the analyzer (a conditional write, like Terraform's `.tflock`): a second analysis would
  fail and its event be lost after two quick retries. S3 events through EventBridge into an SQS FIFO queue with a
  single message group, consumed by the function: one message at a time by construction, retries and a dead-letter
  queue handled by SQS, independent of the quota. S3 cannot notify a FIFO queue directly; EventBridge can, and its
  events from AWS services on the default bus are free.
- **Package filter for an upload** (required by ADR-0012, no default). A fixed environment variable (another
  application needs a Terraform change), object metadata set at upload (travels with the file, read with the same
  `GetObject`), the object key (mixes data and configuration), object tags (an extra call and permission).
- **Terraform layout.** One root module (impossible: the state bucket cannot hold the state that creates it), one per
  component (cognito, analyzer, server: separate states wired by outputs, useful for separate teams, overhead for
  one developer), or a bootstrap module for the state bucket plus one for the application.

## Decision

1. **Neo4j Aura Free** is the graph database. The instance is created once from the Aura console: for Terraform it is
   an external dependency whose URI is an input variable. The README says how to resume a paused instance before a
   demo. The analysis keeps a `--include` on the application packages, so that stubs do not exhaust the node limit.
2. **Both components run on AWS Lambda, outside any VPC**, in `eu-west-1`. There is no VPC, NAT Gateway, load
   balancer or security group.
3. **The MCP server** is the same Spring Boot jar, run by AWS Lambda Web Adapter with the `http` profile of ADR-0013,
   on the Java 21 managed runtime, exposed by a function URL with auth type `NONE`. The application validates every
   token (ADR-0013) and is the only barrier. The resource URL configured in the server and in the authorization server
   is the function URL plus `/mcp`, wired by Terraform from the same attribute. SnapStart is enabled if a spike shows
   that it works with the Web Adapter and that the Neo4j driver reconnects after a restore; otherwise cold starts are
   accepted.
4. **The analyzer** is a Lambda function with its own handler. An upload bucket sends its events to EventBridge; a rule
   matching `Object Created` for keys ending in `.jar`, `.war` or `.ear` sends them to an **SQS FIFO queue with a
   single message group**, and the function consumes it through an event source mapping with batch size 1, so
   analyses run **one at a time**, in upload order. The queue's visibility timeout exceeds the function timeout (15
   minutes) with margin; a message that fails three times moves to a FIFO dead-letter queue. The function downloads
   the archive to `/tmp` and runs the same pipeline as the command line, which stays. The package filter comes from
   the object metadata (`x-amz-meta-include`, set with `aws s3 cp ... --metadata include=com.acme`), falling back to
   `ANALYZER_INCLUDE`; an upload with neither is refused before the database is touched.
   The account's Lambda concurrency quota is raised (Service Quotas) for the MCP server; the serialization of the
   analyses does not depend on it.
5. **The Neo4j password** lives in a Parameter Store `SecureString` written with the write-only argument `value_wo`
   from an `ephemeral` variable (`TF_VAR_neo4j_password`), and bumped through `value_wo_version`. It never reaches the
   Terraform state. Both applications read it at startup through Spring Cloud AWS for the server, and the AWS SDK for
   the analyzer, which has no Spring.
6. **One execution role per function**, least privilege: CloudWatch Logs and `ssm:GetParameter` on that one parameter
   for both; for the analyzer only, `s3:GetObject` on the upload bucket and `sqs:ReceiveMessage`,
   `sqs:DeleteMessage`, `sqs:GetQueueAttributes` on its queue (the event source mapping polls with the function's
   role). Who may send is decided by resource-based policies: the queue accepts messages only from the EventBridge
   rule (`aws:SourceArn`), and the server is invoked only through its function URL.
7. **The authorization server is Amazon Cognito** on the Essentials plan, as ADR-0013 anticipated: a user pool with
   managed login on its prefix domain, a resource server whose identifier is the resource URL and its scope
   `graph:read`, and a client registered by Terraform (no dynamic client registration).
8. **Terraform** in two root modules in the repository: `infra/bootstrap` creates the state bucket (versioning,
   SSE-S3, public access block, `prevent_destroy`, never `force_destroy`) with local state, then migrates its own
   state into it; `infra/app` stores its state there (`use_lockfile = true`, `encrypt = true`, partial backend
   configuration) and holds everything else, one file per component. The two functions share a role, a log group and
   base permissions, the first candidate for a reusable child module. Provider versions are pinned and the lock file
   is committed. Resources
   carry `Project` and `ManagedBy` default tags. Credentials come from the environment (`aws login`), never from the
   code.
9. **Accepted for a demo, and stated as such:** the function URL is public and OAuth is the only barrier; the server
   connects as a Neo4j user that can write, so `ReadOnlyCypherRunner` (ADR-0010) is the only guard against writes;
   Aura Free has no backups (the graph can be rebuilt by uploading the artifact again). In production: a database user
   with read-only rights, private connectivity to a paid Aura tier, a WAF in front of the endpoint.

## Consequences

- Idle cost is close to zero: Lambda, the function URL, Parameter Store standard parameters, Cognito Essentials under
  10,000 monthly active users, EventBridge events from S3, an empty-ish S3 bucket and Aura Free cost nothing or
  cents. The event source mapping polls the queue even when idle: those SQS requests stay within or near the SQS free
  tier, cents a month at most. Nothing needs to be destroyed between demos, except to clean up.
- Uploads queue up instead of colliding: a second upload is analyzed after the first ends, so the graph always holds
  the last artifact analyzed (ADR-0002). A failing analysis blocks the queue until it reaches the dead-letter queue.
- The quota increase is a request AWS may grant in days or not at all; until then the MCP server serves at most 10
  requests at once (fewer while an analysis runs).
- The first MCP request after an idle period waits for a cold start of Spring Boot (seconds, unless SnapStart works).
  The README says so.
- The function URL changes if the function is recreated: the resource URL, the Cognito resource server and every
  client configuration follow it. Terraform wires them from one attribute; clients must be updated by hand. A custom
  domain (CloudFront or API Gateway) would remove this, at a cost.
- The analyzer gains a Lambda entry point (an SQS event carrying an EventBridge event carrying the S3 object) and a
  dependency on the AWS SDK for S3 and Parameter Store; the command line
  keeps working unchanged. The server gains Spring Cloud AWS and a packaging for Lambda; its code does not change.
- The load balancer health endpoint left open by ADR-0013 is no longer needed. Its other open point moves: whoever can
  change the function configuration (issuer, resource URL) decides which tokens are valid, so
  `lambda:UpdateFunctionConfiguration` must be restricted like access to a secret.
- Large archives that need more than 15 minutes or 10 GB cannot be analyzed; Aura Free caps the graph at 200,000 nodes.
  Either limit needs a new ADR (ECS for the analysis, a paid Aura tier).
- Two spikes come before the implementation: Spring Boot with the Web Adapter (and SnapStart) on Lambda, answering
  `initialize` and a tool call with a valid token; the analyzer handler on a real upload.
- The VPC networking evaluated here (subnets, routes, security groups) is not deployed; it remains a separate exercise.
