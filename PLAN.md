# Issue 18: authentication

Status: done; accepted by the author on 2026-12-12. Purpose and goals agreed on 2026-12-12. After the
structure review the tenant moved from a scope to a dedicated claim, and the five rough
points the author named were fixed. `clojure -M:test` passes 104 tests (1782
assertions), `clojure -M:test:pro` the same 104 (1786). ARCHITECTURE.md records the means
(goal 7); PRODUCT.md holds the eleventh hypothesis and its verdict, accepted by the
author on 2026-12-12 (goal 8). Issues 1 to 17 are done; their conclusions are in ARCHITECTURE.md and
PRODUCT.md.

Agreed with the goals (author, 2026-12-12): the callers are machines, a tenant's own
backend calling Kura server to server, and no UI is in view; so Kura only checks a
credential that came with the request, shows no login screen and keeps no session.
Another tenant's path is 403, not 404: the answer is the same whether that tenant
exists or not, so it hides the tenants as well as 404 would, and it tells an honest
caller with the wrong path what is wrong. Roles inside a tenant wait for writes.

## Purpose

A reader can see that reaching the service is no longer enough to read a ledger: a
request proves who sent it, that proof names one tenant, and it opens that tenant's
ledger and no other. The sentence "anyone who can reach the service can name any
tenant" leaves the README.

## Goals (each checked by `clojure -M:test` in `kura/`, and by `-M:test:pro`)

1. A request with no credential is answered 401 in the JSON error shape, and costs no
   storage call.
2. A request whose credential is not good (malformed, signed by another key, expired,
   from another issuer, meant for another service) is answered 401. The message does
   not say which check failed in a way that helps a forger, and no token is logged.
3. A good credential names exactly one tenant. Asking for that tenant's customer
   answers as in issue 17. Asking for any other tenant in the path is answered 403,
   and the answer is the same whether that other tenant exists or not, so a caller
   cannot list the tenants. The check runs before the tenant is looked up.
4. The tenant a request may read comes only from the checked credential, never from
   a header or parameter the caller writes freely. A test tries the obvious ways round.
5. `kura.core.owed`, the `Ledger` protocol and the `Tenants` protocol do not change;
   the check lives at the edge. The boundary test enforces what is cheap to enforce.
6. The service started with `clojure -M:serve` can be tried by a reader: README.md
   gives the commands to get a dev credential for `acme` and to see 200, 401 and 403
   with curl. No secret is in the repository, and what the service must trust (issuer,
   keys) comes from the config.
7. The choice of means is recorded in ARCHITECTURE.md with the options not taken and
   why (the author favours OIDC), and what a real deployment must supply.
8. Eleventh hypothesis, written in PRODUCT.md and read by the author: authentication
   costs the core nothing, that is, `kura.core` changes at most by a function that
   says whether a caller may read a tenant. What had to change is listed with the
   reason.

## Not in this issue

- A login screen, browser redirects, sessions or cookies (stage 3, with the browser
  view).
- Running an identity provider in production, registering callers, rotating or
  revoking their credentials: the identity provider's work, not Kura's.
- Users and roles inside a tenant (who may read, who may correct). One credential, one
  tenant, read access. Roles come with writes.
- Writes over HTTP, a real clock, creating a tenant over HTTP.
- TLS and rate limiting; a real deployment puts Kura behind a proxy that does both.

## Means

Decided by the author before the prototype (2026-12-12): OAuth 2.0 client credentials;
Kura is only a resource server that checks a Bearer JWT access token (signature against
the issuer's JWKS, issuer, audience, expiry) with Nimbus JOSE+JWT 10.3, and takes one
tenant from it. Ory Hydra v26.2.0 in Docker is the dev issuer; Keycloak was not taken.

Asked by the author after the claim prototype (2026-12-12), and done: Hydra on a normal
bridge network again, reaching the hook as `host.docker.internal`; the hook behind
Hydra's own API-key authentication, with a key drawn per session and never written
down; the claim's name once in Kura's configuration; tests for the hook; the JWKS
timeouts as an optional configuration key.

Decided by the author after the first prototype (2026-12-12):

- A token that names no tenant, or two, is not a good credential: 401.
- RS256 is the one algorithm accepted, fixed in code; making it configuration waits
  until an issuer needs another.
- An unknown path is 404 without a token, as before; the check guards the route.
- A key set that cannot be fetched is 503, not 500: the failure is the issuer's. The
  message names no URL and no token. The key set is still fetched on the first token,
  not at start.
- The tenant does not ride in the OAuth scope (structure review): a scope says what may
  be done, and choosing it because Hydra can emit it without a hook would let an outside
  tool shape Kura's contract. Scopes stay free for operations such as `ledger:read`,
  which are not added now.

Agreed by the author on 2026-12-12, with the dev-only token hook and Hydra in its own
`docker/hydra.yaml`: the tenant is the value of one dedicated claim
of the checked token, its name in the configuration (`:tenant-claim`, `"tenant"` in
dev). The contract is the same for any issuer; a real one often requires a namespaced
name such as `https://kura.example/tenant`, so the name may hold `:` and `/`. The claim
must be one non-empty string; missing, empty, a list or another type is 401. Kura no
longer reads or requires `scope`.

Where the tenant could ride, and why the claim:

- A dedicated claim (agreed): it says one thing, which tenant, in a form every issuer
  can write, and only the issuer writes it.
- A scope per tenant, `tenant:acme` (the first prototype): rejected by the author, for
  the reason above.
- An audience per tenant, `kura:acme`: the audience would name two things, and the
  check every library does would no longer say "meant for Kura".
- The client id or subject, `acme`: a tenant by naming convention, one client per
  tenant, nothing to rotate to.

How Hydra writes the claim, from its v26.2.0 documentation and source
(https://www.ory.com/docs/hydra/guides/claims-at-refresh,
https://github.com/ory/hydra/blob/v26.2.0/oauth2/token_hook.go,
https://github.com/ory/hydra/blob/v26.2.0/oauth2/session.go,
https://github.com/ory/hydra/blob/v26.2.0/.schema/config.schema.json):

- Configuration alone cannot: no setting copies client metadata into a token. A token
  hook (`oauth2.token_hook`) is needed. Hydra POSTs `{session, request}` to it for every
  grant, client credentials included; `request` holds `client_id`, the requested and
  granted scopes and audience, the grant types and the form, but not the client's
  metadata. The hook answers 200 with `{"session":{"access_token":{...}}}`, whose claims
  go under `ext` and, if named in `oauth2.allowed_top_level_claims`, at the top level.
- It fails closed: 403 from the hook is `access_denied`, any other status but 200 and
  204, an unreadable body or an unreachable hook is `server_error`, and no token is
  issued. (204 would issue a token without the claim, which Kura refuses.)
- Hydra can authenticate itself to the hook: `oauth2.token_hook.auth` with `type:
  api_key` and `config: {in: header|cookie, name, value}` (the `webhook_config` of the
  config schema; `applyAuth` in `token_hook.go` sets the header). As environment
  variables: `OAUTH2_TOKEN_HOOK_URL`, `OAUTH2_TOKEN_HOOK_AUTH_TYPE`,
  `OAUTH2_TOKEN_HOOK_AUTH_CONFIG_IN`, `_NAME`, `_VALUE` (checked by running; the string
  form `OAUTH2_TOKEN_HOOK` fails the schema's `oneOf`).
- Client metadata is set only by the admin API: dynamic client registration, off by
  default, refuses `metadata` (`client/validator.go`).

```mermaid
flowchart LR
  B[tenant's backend] -->|client id + secret, audience kura| I[Ory Hydra, dev: docker/hydra.yaml]
  I -->|NEW dev only: POST client_id, X-Hook-Key, to host.docker.internal| K[NEW kura.token-hook, demo/: tenant from the client's metadata]
  K -->|GET /admin/clients/:id| I
  I -->|JWT access token, RS256, claim tenant| B
  B -->|GET /tenants/:tenant/... with Authorization: Bearer| H[kura.adapter.http]
  H -->|token| J[NEW kura.adapter.jwt: token to the tenant claim, or nil]
  J -.JWKS, fetched and cached.-> I
  H -->|NEW may-read?, then ledger-of, on-record?, owed-as-known| A[kura.core]
  A -->|Tenants, Ledger: unchanged| P{{kura.port}}
  C[NEW :kura.adapter.jwt/tenant-claim: the claim's name, once] -.-> J
  C -.-> K
  F[config/*.edn] -.NEW :kura.adapter.jwt/verifier: issuer, audience, JWKS URL, timeout.-> J
  F -.the server takes the verifier as :tenant-of.-> H
  F -.NEW, dev only: :kura.token-hook/server, started by -M:serve, key from KURA_HOOK_KEY.-> K
```

- `kura.adapter.jwt` (new): turns a token into the tenant of its `:tenant-claim`, or
  nil. Nimbus's `DefaultJWTProcessor` with a key selector for RS256 alone (so no `none`
  and no HMAC keyed with the public key), `DefaultJWTClaimsVerifier` with the audience,
  the exact issuer, and `exp` and the tenant claim required; nil for any token that
  fails, the exception dropped unread. A key set that cannot be fetched (Nimbus's
  `KeySourceException`) is rethrown as an ex-info of `:type :kura/unavailable` with the
  cause, a plain keyword the HTTP adapter knows without knowing Nimbus. The key set is
  fetched with connect and read timeouts of `:jwks-timeout-ms` (optional, default 2000),
  not Nimbus's 500 ms: the dev Hydra's first JWKS answer after a start, which makes its
  OpenID key set, took 0.27 to 0.73 s, and gave a 503 once. `:jwks` is a URL in the
  config, or a `JWKSource` from a test. The key `:kura.adapter.jwt/tenant-claim` holds
  the claim's name once; the verifier and the dev hook both refer to it. Nothing in
  `src/` names Hydra or a hook.
- `kura.adapter.http` (changed): `handler` takes the verifier as a function,
  `tenant-of`, and does not require Nimbus or `kura.adapter.jwt`. A middleware after
  the error handling and before parameter coercion answers 401 (JSON,
  `WWW-Authenticate: Bearer`) to a missing or bad token, and puts the token's tenant on
  the request. The handler asks `core/may-read?` first: 403, one fixed message, before
  the period and before the tenant is looked up. The error middleware answers an ex-info
  of `:type :kura/unavailable` with 503 and a fixed message, the cause on stderr.
- `kura.core` (changed): `may-read?`, one function, equality of the token's tenant and
  the path's. `kura.core.owed`, `kura.port` and the adapters below it are unchanged.
- `kura.token-hook` (new, `demo/`, dev tooling): a JDK `HttpServer` on port 4446,
  started by `clojure -M:serve` only (an Integrant key in both config files; tests start
  only the store). It listens where Hydra's container finds the host as
  `host.docker.internal`: on Linux the `docker0` bridge's address (172.17.0.1 here,
  Docker's `host-gateway`), looked up at start; where there is no `docker0`, such as
  Docker Desktop, 127.0.0.1, which Desktop forwards that name to; `KURA_HOOK_HOST`
  overrides the guess (needed on a Linux host with both). Checked here:
  reachable from Hydra's container, refused on the LAN address and on loopback. Every
  request must carry `X-Hook-Key`, compared in constant time
  (`MessageDigest/isEqual`); without it, 401, and the admin API is not asked. The key
  comes from `KURA_HOOK_KEY`, read when the hook starts, not with
  `#kura/secret-from-env`, which would make every reader of the config file, tests too,
  need it; unset, `-M:serve` stops with a plain message. For the hook request's
  `client_id` it reads the client from Hydra's admin API and answers the claim from
  `metadata.tenant` if that is one non-empty string, else 403; anything thrown is 500.
  It keeps no table of its own. JDK HTTP server and client, and Cheshire, which the
  boundary test allows it.
- `docker/hydra.yaml` (new; `docker/compose.yaml` is back as it was in issue 17):
  `oryd/hydra:v26.2.0`, in memory, `--dev` (plain HTTP), JWT access tokens, on a normal
  bridge network with 4444 and 4445 published on 127.0.0.1, `extra_hosts:
  host.docker.internal:host-gateway`, the hook URL and its API key
  (`${KURA_HOOK_KEY:?...}`, so compose stops with a plain message when it is unset), and
  `OAUTH2_ALLOWED_TOP_LEVEL_CLAIMS: tenant`. A file of its own because compose checks a
  required variable for every service of a file, so the transactor's commands would
  have needed the key too. Its system secret is drawn at random on each start by the
  entrypoint, so none is written down.
- Order of answers: Jetty's own refusals and an unknown path (no auth there), then 401,
  then 400 for parameters, names and ids, then 403, then 400 for the period, then 404;
  503 when the key set cannot be fetched.

How each goal is met:

1. `a-request-without-a-token-is-401-and-costs-no-storage-call` (`kura.adapter.http-test`):
   no header, an empty one, `Bearer` alone, Basic, a token without the scheme; a
   malformed request without a token is 401 too; storage counted zero. The socket test
   checks the `WWW-Authenticate` header over the wire.
2. `a-token-that-is-not-good-names-no-tenant` (`kura.adapter.jwt-test`, fifteen kinds:
   malformed, three empty parts, cut short, another key under the same key id, expired,
   no expiry, not yet valid, another issuer, another audience, no audience, `alg: none`
   with and without a signature part, HS256 keyed with the public key, RS512, the
   tenant as a list of one) and
   `a-token-that-is-not-good-is-401-says-not-why-and-is-never-printed`: each is the same
   401 body, nothing is written to `*out*` or `*err*`, and storage is not reached.
   `a-key-set-that-cannot-be-read-is-a-failure-not-a-refusal` (the ex-info and its cause)
   and `an-issuer-whose-key-set-cannot-be-fetched-is-503` (the JSON 503, the cause on
   stderr without the token, no storage call).
3. `another-tenant-is-403-the-same-whether-it-exists-or-not`: a birch token asking acme
   (which exists, with a `c1`), ghost (which does not), or acme's unknown customer gets
   the same response map, status, headers and body bytes; storage counted zero. Its own
   tenant answers 200 as in issue 17, and every issue 17 test still passes with a token
   for the tenant it asks. `a-token-opens-the-one-tenant-of-its-claim-or-none`
   (`kura.adapter.jwt-test`): the claim missing, empty, a list of one or two, a number,
   a boolean, a map or null is no tenant; a `tenant:acme` scope alone opens nothing; a
   namespaced name (`https://kura.example/tenant`, `urn:kura:tenant`) works when it is
   the configured one, and only then. Over HTTP, an empty claim or a list of two is 401.
4. `the-tenant-comes-from-the-token-alone`: `X-Tenant`, `Tenant` and
   `X-Forwarded-User` headers, `tenant=` and `caller=` query parameters; `scope`, `sub`,
   `client_id`, `ext`, a namespaced claim and an extra audience in the token naming
   acme; two tokens in one header, and a caller key set on the request before the
   check: none opens acme. At the issuer, run against Hydra (README): acme's client
   asking with `tenant=birch` still gets `tenant: acme`, and with `scope=tenant:birch`
   gets `invalid_scope`; a client with no tenant in its metadata, or a list, gets
   `access_denied`; with the hook down, every token request is `server_error`; the hook
   asked without the key is 401. Without Docker (`kura.token-hook-test`, against a fake
   admin API): `the-tenant-comes-from-the-clients-metadata` (200 with the claim, under a
   namespaced name too), `no-single-tenant-or-any-failure-issues-no-token` (no
   metadata, an empty, null, list, number or map tenant, an unknown client, a body
   without a string client id: 403; a body that is not JSON, the admin API down: 500),
   `without-the-key-the-hook-refuses-and-asks-nothing` (no, empty or wrong key: 401,
   the admin API never called).
5. `only-the-token-adapter-uses-the-jwt-library` (`kura.boundary-test`, which scans
   `:import` as well as `:require`): only `kura.adapter.jwt` and its test use Nimbus,
   and the HTTP adapter does not require the token adapter.
   `src-knows-nothing-of-the-dev-issuer`: no file under `src/` mentions Hydra or a
   token hook. The diff leaves `kura.core.owed` and `kura.port` untouched;
   `no-billing-rule-and-no-query-mentions-a-tenant` still passes.
6. README.md, "Run it": the commands, run as written against `clojure -M:serve` and a
   fresh Hydra v26.2.0 on 2026-12-12 (bridge network, hook key), gave the token's
   claims, 200, 401 and 403, acme's client could not get birch, and the hook refused a
   request without the key, as shown. Issuer, JWKS URL, audience, timeout and claim name
   are in `config/local.edn` and `config/pro.edn`.
   `a-key-set-slower-than-the-timeout-is-unavailable` (`kura.adapter.jwt-test`): a key
   set served after 300 ms is read with the default timeout and is 503-unavailable with
   100 ms.
7. ARCHITECTURE.md: "Authentication (issue 18, 2026-12-12)" (the means and the options
   not taken, the tenant claim, the author's decisions, the dev issuer, what a real
   deployment must supply, when to revisit), and the HTTP section, components, tools,
   boundary rules and critical points.
8. PRODUCT.md: the eleventh hypothesis and its verdict (held: `kura.core` gained
   `may-read?` and nothing else), accepted by the author on 2026-12-12.

Rough edges left on purpose:

- Jetty's refusals come before any check; the route's shape is public in the README
  anyway.
- The token type is `JWT` (Nimbus's default); an issuer that types its tokens `at+jwt`
  (RFC 9068), or signs with ES256, needs a change in `kura.adapter.jwt`.
- The JWKS is cached by Nimbus's defaults (five minutes, with rate limiting); the issuer
  down at start is noticed at the first token, as 503.
- The claim's name is written twice: `:kura.adapter.jwt/tenant-claim` in Kura's
  configuration and Hydra's `OAUTH2_ALLOWED_TOP_LEVEL_CLAIMS`, each with a comment
  naming the other. Hydra also mirrors the claim under `ext`, which Kura does not read.
- Docker Desktop for Linux was run on 2026-12-12 (200, 401, 403) with
  `KURA_HOOK_HOST=127.0.0.1`: on a host that also has `docker0` the hook's guess is the
  bridge, which Desktop's containers do not reach. macOS and Windows are untested.
  `clojure -M:serve:pro` with Hydra was run the same day on the engine.
- On Linux the hook listens on the `docker0` address. The kernel accepts packets for
  any of its addresses on any interface, so a machine on the LAN that routes
  172.17.0.1 through this host could reach it; the key still refuses it.
- The hook's key travels in plain HTTP between Hydra's container and the host, as all
  dev traffic here does.
- The README needs jq to read Hydra's JSON and a token's claims.
