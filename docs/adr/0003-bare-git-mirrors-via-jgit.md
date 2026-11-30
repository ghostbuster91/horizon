# 0003: Bare local git mirrors read via JGit

- **Status**: Superseded by [0014](0014-source-text-from-upload.md)
- **Date**: 2026-11-24

## Context

`scip-java` does not embed source text in `index.scip` by default (`docs/scip-notes.md` §4), so Horizon must serve file contents and verify git blob SHAs at arbitrary indexed commits. Spawning `git` subprocesses per file read adds process-management overhead, and full checkouts waste disk space.

## Decision

Maintain **bare git mirrors** on a local volume (`HORIZON_GIT_MIRROR_ROOT`), accessed in-process via **JGit** (`modules/git`, `GitMirrors`):

1. **Fast local path**: `tryOpenLocal` resolves the commit directly from the bare mirror without taking the fetch lock or contacting GHE when the commit is already present.
2. **Serialized fetch/clone**: On a commit miss, a per-repo in-process `Mutex[IO]` serializes `--mirror` clones (staged to a sibling temp dir and atomically moved into place) and `fetch +refs/*:refs/*` updates (updating `remote.origin.url` if the repo moved).
3. **Path-traversal guard**: `org` and `name` segments are validated before constructing on-disk paths (`<root>/<org>/<name>.git`).
4. **Optional HTTP(S) token auth**: `GitMirrors.instance(root, Option[GitCredentials])` wires JGit's `UsernamePasswordCredentialsProvider` (`HORIZON_GIT_TOKEN` + `HORIZON_GIT_USERNAME`, default `"x-access-token"`) on clone and fetch for private GHE repositories.

## Consequences

- Bare mirrors are the **only stateful non-Postgres component**; losing the mirror volume preserves the symbol graph but breaks file viewing until repos are re-cloned.
- Missing paths at a valid commit are recorded as `missing_git_blob` warnings (dirty build trees), whereas a missing commit itself fails the ingest job permanently.
- Per-repo locking is currently in-process; if multiple worker processes share one mirror volume concurrently, cross-process file locking will be needed.
