# 15. Give the MCP server its function URL in a second apply

Date: 2026-12-14

## Status

Accepted. Amends decision 3 of [ADR-0014](0014-serverless-deployment-on-aws.md) (how the resource URL reaches the
server) and records what the first spike found.

## Context

ADR-0014 runs the MCP server on Lambda behind a function URL and says that Terraform wires the resource URL "from the
same attribute" into the server and the authorization server. The server needs that URL before it can start: the
audience check and the Protected Resource Metadata both come from `MCP_RESOURCE_URL`, which ADR-0013 makes required
and never derives from the request.

**Spike, 2026-12-02** (resources created with the AWS CLI, then deleted). The unchanged server jar ran on the Java 21
runtime with AWS Lambda Web Adapter (layer version 30, adapter 1.1.0): a zip with the jar and an executable `run.sh`
starting `java -jar` with the `http` profile, `AWS_LAMBDA_EXEC_WRAPPER=/opt/bootstrap`, the server listening on its
default `127.0.0.1:8080`. Found:

- **Cold start.** 7.4 s for the first request without SnapStart (Spring started in 5.3 s, init 6.5 s), **1.3 s with
  SnapStart** on a published version behind an alias; about 0.2 s once warm. The Neo4j driver opens no connection at
  startup, so the snapshot holds none; a tool call after a restore could not be tried, since it needs a token from a
  real issuer.
- **Behaviour.** `401` without a token and the RFC 9728 metadata at
  `/.well-known/oauth-protected-resource/mcp` as locally. A public function URL needs two resource-based statements:
  `lambda:InvokeFunctionUrl` with auth type `NONE`, and `lambda:InvokeFunction` limited to calls through the URL.
- **The function URL renames `WWW-Authenticate`** to `x-amzn-Remapped-www-authenticate`. A client reading the `401`
  does not find the address of the metadata there. The MCP authorization specification lets a client that finds no
  such header construct the well-known address itself, and that address answers.
- **The URL is random and exists only after the function** (with SnapStart, after its alias): it cannot be written in
  the configuration of the function that creates it. In Terraform this is a dependency cycle (function → alias →
  function URL → function).

Options considered:

- **Two applies.** The first creates everything with a placeholder resource URL and outputs the function URL; it is
  then set as an input variable and applied again. Free. The URL changes only if the alias or the function is
  recreated. Leaves the renamed header as it is.
- **A custom domain in front** (Route 53 domain and hosted zone, an ACM certificate, CloudFront before the function
  URL, a CloudFront Function writing `WWW-Authenticate` back). The address is known before anything exists, so there
  is no cycle, and the header is restored. About 12 to 15 USD a year for the domain plus 0.50 USD a month for the
  zone; CloudFront and its functions within the always-free tier. More Terraform to write.
- **Reading the URL at run time** (a parameter written after the URL exists, read on the first request). Breaks the
  cycle, but adds code to move a trust anchor out of the configuration the server validates at startup, and with
  SnapStart the snapshot is taken before the parameter could exist.
- **Deriving it from the request** (`Host`): rejected by ADR-0013, since whoever controls the header would decide
  which audience is accepted.

This is a showcase: nobody but its owner connects to the server, and the repository is what others read.

## Decision

1. **The resource URL is a required input variable** of `infra/app` (`mcp_resource_url`), with no default. It feeds
   `MCP_RESOURCE_URL` and the identifier of the Cognito resource server, as ADR-0013 requires one value for both.
2. **The first apply uses a reserved placeholder**, `https://resource-url.pending.invalid/mcp` (`.invalid` cannot
   resolve, RFC 2606). The server starts and fails closed: no real token carries that audience. The function URL is a
   Terraform output; the second apply sets the variable to it plus `/mcp`. The README describes both steps.
3. **Terraform checks the two match.** A `check` block compares the variable with the URL of the function URL and
   warns on every plan until they are equal, so a forgotten second apply, or a function URL recreated later, is
   visible instead of silently rejecting every token.
4. **The function URL is attached to an alias**, `live`, pointing at the published version, so that SnapStart applies
   and the URL survives new versions. SnapStart is on; the first tool call through Cognito verifies that the Neo4j
   driver works after a restore, and if it does not, SnapStart is turned off (a configuration change).
5. **The renamed `WWW-Authenticate` is accepted** and stated in the README: discovery relies on the client trying the
   well-known address. It is checked with a real MCP client during the deployment; a client that cannot connect is
   the trigger for the custom domain.
6. **A custom domain with CloudFront is the recorded way out**, for when a personal domain exists anyway (a portfolio):
   only the value of `mcp_resource_url` and the resources in front of the function change, not the server.

## Consequences

- One manual step, once per environment and again only if the function URL is recreated; the `check` block says
  when.
- Between the two applies the server rejects every token, and the Cognito resource server is replaced when its
  identifier changes from the placeholder to the real URL.
- Clients configured with the function URL must be updated if it changes.
- A client that only reads `WWW-Authenticate` cannot discover the authorization server on its own; it can still be
  configured by hand.
- Moving to a custom domain later changes infrastructure and one variable, not code.
