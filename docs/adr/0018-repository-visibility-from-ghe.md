# 0018: A repository's visibility comes from GHE, never from the uploader

- **Status**: Accepted (what happens to a repository's visibility between uploads is [0021](0021-visibility-between-uploads.md); a renamed repository keeps its row since [0023](0023-a-repository-is-ghes-id-not-its-name.md); an Actions token also says which commit and ref it uploads, [0025](0025-actions-uploads-bound-to-commit-and-ref.md); a sync repository's upload for another repository is described by GHE to Horizon's own reader App, [0029](0029-sync-repository-uploads-for-its-organization.md))
- **Supersedes**: [0007](0007-auth-and-acl-model.md) item 2's upload authorization, as far
  as the visibility an upload records; [0008](0008-unified-cli-and-ci-upload-flow.md)
  item 3's `repo register` visibility

## Context

ACLs (ADR 0013, 0015) are only as good as `repo.visibility`, and that was whatever the
uploader declared. `horizon upload --visibility` defaulted to `internal`, and
`createIndexUpload` wrote the declared value on every upload, overwriting the stored one;
the server checked only that the caller could upload for the repository. So a private
repository's CI that left the flag out exposed it to every signed-in human, a
`--visibility public` exposed it to anonymous callers, and one such run was enough to
declassify a repository that had been registered `private`. The Actions OIDC token carried
GHE's own answer in its `repository_visibility` claim, unread.

Manual uploads, from a laptop, had no credential at all: only an Actions job has an OIDC
token, and upload tokens are issued per repository by an operator.

## Decision

1. **The upload no longer says how visible its repository is.** `RepoInput` has no
   `visibility`, and `horizon upload` and `horizon repo register` no longer take
   `--visibility`. Each kind of uploader brings GHE's answer instead, from a source it
   cannot forge, and every upload records it, so a repository GHE makes private stops
   being visible on its next upload.
2. **Actions (OIDC)**: the signed `repository_visibility` claim. A token without it, or
   with a value Horizon does not know, is refused like any other invalid token.
3. **Upload tokens (Jenkins-style CI)**: the upload token still decides *whether* the job
   may upload, as an operator scoped it. The upload also brings a GHE token that can read
   the repository (`--ghe-token` / `HORIZON_GHE_TOKEN`, usually the credential the job
   already clones with), and Horizon asks GHE `GET /repos/{owner}/{name}` with it for the
   visibility. The GHE token decides nothing else: a GitHub App installation token, which
   is what such CI usually holds, does not report push permission, and a read-only token
   alone would let anyone who can read a repository replace its index. It is used for that
   one call and never stored.
4. **Humans (`horizon login`)**: a signed-in human may upload, as a manual upload with the
   `hzs_` session the CLI stored, for a repository GHE lets them *push* to. The same
   `GET /repos/{owner}/{name}`, asked with their session's GHE token, answers both that and
   the visibility. `finalizeIndexUpload` asks the push question again.
5. **Every way GHE cannot answer refuses the upload**: no GHE token, a token GHE hides the
   repository from (404), a different repository in the answer (a rename), GHE unreachable
   or slow (10 s). None falls back to a guessed or previously declared visibility.
6. **`horizon repo register`**, which an upload token still needs first, creates the row
   `private` and leaves an existing row's visibility alone. A registered repository is
   hidden, not exposed, until its first upload records GHE's answer.

`GheRepositoryLookup` (in `auth`) is the GHE call; `IngestResolver.authorizeUpload` is
where each identity's answer is taken.

## Consequences

- A forgotten flag can no longer expose a repository: there is no flag.
- Non-Actions CI needs a GHE token next to its upload token. One that clones over SSH
  with a deploy key, and holds no API token, needs a read-only token added.
- Uploads from upload tokens and humans now depend on GHE being reachable; Actions uploads
  do not.
- Old CLIs fail loudly against a new server: `visibility` is no longer a field of
  `RepoInput`, so their `createIndexUpload` does not validate.
- A human's upload polling goes through the ad-hoc rate limit, which it shares with their
  own queries; at the default 2 s interval it uses half of it.
- A GHE repository renamed since it was indexed must be uploaded under its new name; the
  old row is not renamed.
