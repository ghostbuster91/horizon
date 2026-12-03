# 0015: Internal repositories are visible to signed-in humans only

- **Status**: Accepted (item 2's read of the snapshot superseded by [0020](0020-upload-credentials-read-job-progress-only.md); how long a session, and so its third consequence, lasts is [0022](0022-sessions-last-24-hours.md))
- **Supersedes**: [0007](0007-auth-and-acl-model.md) item 3's `internal` short-circuit, and
  the open gap [0013](0013-private-repository-access.md) records under Consequences

## Context

ADR 0007 let `public` and `internal` repositories skip the ACL, and ADR 0013 kept that:
`RepoAccess.visible` hid only `private` repositories. So anyone who could reach the API saw
every `internal` repository, with no GHE identity at all: anonymous callers through
persisted queries (an editor that never ran `horizon login`, or anything else on the
network), and CI bearers. `internal` is also what `horizon repo register` and
`horizon upload` default to, so this covered most of what Horizon indexes.

GHE's own rule for `internal` is that every member of the enterprise may read it, whatever
organization the repository and the member are in. That rule cannot be checked through
ADR 0013's `GET /user/repos`: the endpoint lists repositories by the user's affiliation
(owner, collaborator, organization member), so it leaves out the internal repositories of
organizations the user is not in, which GHE still lets them read.

## Decision

1. **An internal repository is visible to every signed-in human, and to nobody else.**
   Signing in is through GHE (the browser's OAuth session, or the `hzs_` bearer `horizon
   login` stores for `horizon lsp` and `horizon mcp`), so a signed-in human is a GHE user of
   this enterprise. GHE is not asked anything more: no per-repository check, no grant
   listing, and so no new outage dependency for the common case.
2. **Anonymous callers and CI bearers see `public` repositories only.** A CI bearer was
   already confined to the ingest control-plane fields (`GraphQLApi.ciOperationGate`), and
   reads its own upload's job and snapshot through `IngestResolver`'s credential check,
   which does not consult `RepoAccess`. So CI loses nothing it used.
3. **`RepoAccess` carries the flag.** `RepoAccess(internal, privateRepos)`:
   `RepoAccess.publicOnly` for anonymous and CI, `RepoAccess.signedIn(privateRepos)` for a
   human. `RepoAccess.visible(alias)` renders one predicate per visibility, so every
   statement already filtering through it, counts included, picks the rule up unchanged.

## Consequences

- An editor or agent that has not run `horizon login` sees public repositories only.
- A GHE account that is not an enterprise member but can still sign in to Horizon (an
  outside collaborator, where GHE has them) sees every internal repository Horizon has
  indexed, though GHE would not show it those. Closing that needs GHE asked per
  repository, as the viewer; this ADR deliberately does not.
- A revoked Horizon session stops internal access immediately. A user removed from GHE
  keeps it until their Horizon session expires or is revoked: the session is not
  re-validated against GHE per request.
- New code builds access only through `RepoAccess.publicOnly` and `RepoAccess.signedIn`,
  and filters through `RepoAccess.visible` / `allows`, as ADR 0013 already requires.
