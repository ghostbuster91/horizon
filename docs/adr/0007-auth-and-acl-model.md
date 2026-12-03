# 0007: GHE OAuth sessions, Actions OIDC + scoped upload tokens, and ACL short-circuits

- **Status**: Accepted (item 3's private-repository check superseded by [0013](0013-private-repository-access.md), its `internal` short-circuit by [0015](0015-internal-repositories-for-signed-in-users.md); the visibility an upload records by [0018](0018-repository-visibility-from-ghe.md); a session's lifetime by [0022](0022-sessions-last-24-hours.md); where the session cipher's key comes from, and what a sealed token is bound to, by [0024](0024-session-cipher-keys-in-kms.md); which upload an Actions token covers narrowed by [0025](0025-actions-uploads-bound-to-commit-and-ref.md); a token from an organization's sync repository also covers its other repositories since [0029](0029-sync-repository-uploads-for-its-organization.md))

## Context

Horizon serves both human developers (interactive code navigation via GraphQL/browser) and CI pipelines (uploading SCIP indexes), while mirroring GHE repository visibility so private code is never leaked across unauthorized callers.

## Decision

1. **Human auth (GHE OAuth + PKCE + server-side sessions)**:
   - `LoginRoutes` enforces a `HttpOnly` CSRF state cookie bound to `oauth_attempt` (one-time consume on callback).
   - Sessions use 256-bit opaque cookies stored in Postgres by SHA-256 `token_hash` (never raw token) for instant revocation on `POST /logout`.
   - The user's GHE OAuth token is sealed with AES-256-GCM (`TokenCipher`, key via `HORIZON_SESSION_CIPHER_KEY`) so Horizon can evaluate private-repo ACLs as that user.
2. **CI upload auth**:
   - Primary: GHE Actions OIDC JWTs verified against GHE's JWKS (`JwksSource`, single-flight coalesced refresh with kid-miss reload and rate-limit cooldown) and matched to the target repository.
   - Fallback for non-Actions runners: scoped `upload_token` secrets indexed by SHA-256 `token_lookup`, verified with Argon2id, and bound via FK to explicit `repo_id`s.
   - Unauthorized upload mutations cannot overwrite an existing repository's visibility.
3. **ACL evaluation (`RepoAcl`)**:
   - `public` and `internal` repositories short-circuit without calling GHE.
   - `private` repositories are checked against GHE using the caller's token and cached in-process (Caffeine).
   - Every navigation, search, `ingestJob`, and `unprovidedPackages` query filters results through the caller's `RepoAcl` predicate.
4. **GraphQL surface protection (`GraphQLRoutes`)**:
   - Anonymous callers cannot run ad-hoc queries (`adHocGate`); only pre-registered hash-only persisted queries are permitted without authentication, and query complexity is bounded (`maxFields`).

## Consequences

- Instant session revocation works without distributed token blacklists, at the cost of one indexed Postgres lookup per authenticated request.
- Unauthenticated `GET /graphiql` redirects to `/login` so interactive exploration is gated behind OAuth.
- Any new GraphQL root field or resolver returning repository, snapshot, symbol, or job data must enforce `RepoAcl` (and anonymous denial where required).
