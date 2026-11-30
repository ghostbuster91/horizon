# 0008: Unified CLI binary, CI uploader, and non-Actions token bootstrap

- **Status**: Accepted (`repo register`'s visibility superseded by [0018](0018-repository-visibility-from-ghe.md))
- **Date**: 2026-11-26

## Context

Horizon's spec (§4, §5, §6) describes a single binary serving both runtime roles (`api`, `worker`), a CI upload command (`horizon upload`) that streams large `index.scip` files directly to S3 over presigned PUT URLs without passing bulk bytes through GraphQL, and a fallback scoped-token mechanism for non-Actions CI runners. Because `createIndexUpload` intentionally validates upload-token authorization *before* touching `repo` (ADR 0007), a brand-new non-Actions repository also needs a clean way to be registered before issuing a scoped upload token.

## Decision

Add `modules/cli` (`horizon.cli.Main`, built with `decline-effect`) as the unified binary entrypoint:

1. **Server role subcommands**: `horizon api` delegates to `horizon.api.Main`, and `horizon worker` delegates to `horizon.ingest.Main`.
2. **CI uploader (`horizon upload`)**:
   - Acquires credentials from `--token` / `HORIZON_UPLOAD_TOKEN`, or automatically fetches a GitHub/GHE Actions OIDC JWT from `ACTIONS_ID_TOKEN_REQUEST_URL` + `ACTIONS_ID_TOKEN_REQUEST_TOKEN` when running in Actions (`ActionsOidcClient`).
   - Infers `SnapshotKind.Release` for `refs/tags/*` and `BranchHead` otherwise unless overridden with `--kind`.
   - Executes `createIndexUpload` over GraphQL, streams `index.scip` directly from disk via `fs2.io.file.Files.readAll` with `Content-Length` to the presigned PUT URL (never buffering the file in heap), calls `finalizeIndexUpload`, and optionally polls `ingestJob(id)` with `--wait` until `READY` or `FAILED`.
3. **Admin commands (`horizon repo register`, `horizon token issue|list|revoke`)**:
   - Connect directly to Postgres via `HORIZON_DB_*` (`AdminDbConfig`).
   - `horizon repo register` upserts the `repo` row (case-insensitive on `(org, name)`).
   - `horizon token issue` resolves every `--repo org/name` against `repo` (failing clearly if unregistered), issues an Argon2id-hashed scoped token via `UploadTokens`, and prints the raw secret once.
   - `horizon token list` displays metadata and bound repos without ever exposing secrets or hashes; `horizon token revoke --id` revokes idempotently.

## Consequences

- One artifact deploys `api`, `worker`, CI uploaders, and operator admin tooling.
- `createIndexUpload` keeps its fail-closed authorization invariant (never touching `repo` before auth) without blocking onboarding of non-Actions runners.
- CI pipelines on GitHub/GHE Actions need zero static secrets when `id-token: write` is enabled.
