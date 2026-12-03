# 0023: A repository is GHE's id for it, not its name

- **Status**: Accepted
- **Supersedes**: [0021](0021-visibility-between-uploads.md) item 2's treatment of a renamed
  or transferred repository (hidden under its old name), and its last consequence;
  [0018](0018-repository-visibility-from-ghe.md)'s last consequence ("the old row is not
  renamed"); [0013](0013-private-repository-access.md) item 1's grants by `owner/name`

## Context

A `repo` row was whatever GHE served under its `org/name`: an upload found its row by
name, a private row was granted to whoever GHE granted a repository *of that name*, and
the webhook addressed rows by name. A name is not an identity. Two things follow.

**A rename lost the repository.** After ADR 0021, a renamed or transferred repository's
row was hidden, and the next upload, under the new name, started an empty row. Everything
indexed before stayed behind, the release snapshots other repositories resolve into
included, and could not be re-uploaded: GHE no longer accepts the old name. Letting the
webhook rename the row instead was considered and is unsafe by itself. A private row is
granted by name, so whoever could produce a `renamed` delivery, by stealing the webhook
secret or replaying a captured one, could file a private repository's index under a name
they can read.

**A reused name inherited the repository.** This one predates the webhook. Once a
repository was renamed or deleted, a new repository created under its old name uploaded
into the same row. The old snapshots, releases kept indefinitely among them, then showed
at the *new* repository's visibility. A deleted private `payments` followed by a new
internal `payments` showed the old code to every signed-in user.

GHE has an identity that neither a rename nor a reuse disturbs: its own numeric id for the
repository. Every upload can bring it from the same source it cannot forge as the
visibility (ADR 0018).

## Decision

1. **`repo.ghe_repo_id`** (V8, nullable, unique) is GHE's id for the row's repository.
   Every upload records it: the Actions OIDC token's signed `repository_id` claim, or the
   `id` in GHE's answer to `GET /repos/{owner}/{name}` for an upload token and for a human.
   A token without a usable `repository_id` is refused, as one without
   `repository_visibility` is.
2. **An upload lands on the row with its id** (`RepoIdentity.record`). GHE's answer says
   two things, that this id is the repository and that this name is its name, and the rows
   are made to agree with both:

   | Row with this id | Row with this name | What happens |
   | --- | --- | --- |
   | the same row | | its visibility and default branch are recorded, as before |
   | under another name | none | it is renamed: a rename the webhook never delivered is caught up |
   | under another name | a different row | that row is retired, then this one renamed |
   | none | a row with no id | that row becomes this repository |
   | none | a row with another id | that row is retired, and a new row is made |
   | none | none | a new row is made |

3. **Retiring** a row takes it off its name, because GHE now gives that name to another
   repository. It is hidden (`private`) and renamed to `<name>~retired-<row id>`, which no
   GHE repository can be called. Nothing is deleted: its releases may be what other
   repositories resolve into. Its own next upload, or a delivery about it, finds it by id
   and gives it its name back.
4. **A private row is granted by id.** `GET /user/repos` returns each repository's id
   (`GheGrants`), and `ViewerLayer` matches a row that has a GHE id against the ids and
   nothing else. The name a row is filed under no longer decides who reads it.
5. **The webhook addresses the row by id** (`GheWebhookRoutes`). For the row with the
   delivery's repository id: its visibility is tightened as before; it takes the name the
   delivery gives the repository, if no other row holds it; and `deleted` hides it. Every
   `repository` event carries the current name, so any of them catches up a missed rename,
   not only `renamed`. If another row holds the name, this one is hidden and left for an
   upload to sort out: a delivery never retires another row.
6. **What a delivery can do is still bounded.** It can hide a row, and it can now change
   the name a row is shown under. It cannot change who reads a private row (item 4), cannot
   make any row more visible (ADR 0021), and cannot move data between repositories (item
   2 keys on the id). A stolen webhook secret or a replayed delivery can therefore mislabel
   a repository until its next upload, and no more.
7. **A credential is for a repository, not a name.** An upload token is bound to a row.
   If GHE reports a different id under that row's name, the token is refused: the name
   changed hands, the operator's decision did not. `finalizeIndexUpload` and `ingestJob`
   check an Actions token's `repository_id`, and a human's pushable repository, against
   the row's id the same way. The one exception is a row with no id of its own, which was
   only ever a name: when it is retired in favour of the row GHE says has that name, the
   tokens bound to it go with the name.
8. **Ingest resolves its row by id** (`RepoIdentity.resolve`), so a rename landing while a
   job waits does not send its snapshot to whichever row holds the old name by then.
9. **A row without an id is still known by name.** `horizon repo register` makes one, and
   every row that predates V8 is one until it uploads. Such a row is granted by name,
   reached by the webhook by name (and then only hidden, ADR 0021), and becomes the first
   repository that uploads under its name. The webhook never gives a row an id: only an
   upload does.

## Consequences

- A renamed or transferred repository keeps its row, its history and its upload tokens.
  With the webhook the name follows at once; without it, at the next upload.
- A new repository under an old name starts empty, and the old one's snapshots are hidden
  rather than inherited.
- **Rows that predate V8 are adopted by the first upload under their name**, whichever
  repository that is. For a name that changed hands *before* this migration the old hole
  is therefore still open, once. An operator who knows of such a row should hide or delete
  it before the new repository uploads.
- A retired row is visible, to those GHE still grants that repository, under its
  `~retired-` name until its repository uploads again. If that repository is gone, it is
  hidden for good and its storage stays until someone deletes the row.
- An upload-token CI whose repository was replaced under the same name needs the new
  repository registered and a new token: by design, the old token is for the old one.
- The Actions token must carry `repository_id`. GHE Server's tokens do; the workflow in
  the README prints it.
- New code that finds a `repo` row for something GHE said finds it by `ghe_repo_id` first.
  New code that grants a private row uses `GheGrants.covers`, never a name comparison.
