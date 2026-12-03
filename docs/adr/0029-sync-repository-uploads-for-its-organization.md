# 0029: A sync repository uploads for the rest of its organization

- **Status**: Accepted
- **Amends**: [0007](0007-auth-and-acl-model.md) item 2 ("matched to the target
  repository"), [0018](0018-repository-visibility-from-ghe.md) item 2 (visibility from the
  token's claim), and [0025](0025-actions-uploads-bound-to-commit-and-ref.md)'s "a branch
  can still index itself, and only itself"

## Context

An Actions upload was accepted only when the token's `repository` claim was the
repository being uploaded. So every repository needed its own indexing job: a workflow
change in each, and a release-tag trigger that is easy to forget (README, "Index
repositories in CI").

The alternative is one central repository per organization that indexes a list of
repositories on a schedule, as a Scala Steward setup does. That worked only with upload
tokens: `horizon repo register` for each repository, a token re-issued whenever the list
changes, and a long-lived secret in the central repository.

What is missing is a way for an organization's owner to say "this repository's jobs may
upload for the rest of the organization", in a form Horizon can check without config of
its own per organization.

## Decision

1. **Horizon has two GHE Apps of its own** (`SyncApps`), each configured as an id and
   the PEM GHE issues for it: the **sync App** (`HORIZON_GHE_SYNC_APP_ID`,
   `HORIZON_GHE_SYNC_APP_PRIVATE_KEY`) and the **reader App** (`HORIZON_GHE_READER_APP_*`).
   All four or none, and two different Apps. Neither asks for more than `Metadata: read`.
   Without them nothing below applies, and a token for another repository is refused as
   before.
2. **A sync repository is one the sync App is installed on, for "Only select
   repositories".** Only an organization's owners may install an App or change which
   repositories it is installed on, so the installation is the authorization; Horizon
   keeps no list. An installation on all repositories makes none a sync repository: every
   repository would be one. Every repository in the selection is one; nothing limits an
   organization to one.
3. **The reader App is installed on all of the organization's repositories**, so that
   Horizon can describe the repository an upload is for itself. It has to be a second App
   because an App has one installation per organization, and the sync App's installation
   must stay limited to the sync repository.
4. **An Actions token for another repository covers an upload when all of these hold**,
   checked in this order, so what the token alone settles costs no GHE call:
   - the token is valid as any Actions token is (signature, issuer, audience, `exp`,
     `nbf`, the required claims of ADR 0018, 0023 and 0025);
   - its repository's owner is the upload's organization, by name;
   - its `event_name` is neither `pull_request` nor `pull_request_target`. The first runs a
     branch's workflow; the second runs the default branch's under its ref, and is how
     anyone's pull request reaches a job that has a token;
   - GHE, asked as the sync App (`SyncRepositories`), says the repository is a sync
     repository: `GET /repos/{owner}/{name}/installation` finds the installation and its
     `repository_selection` is `selected`; GHE mints an installation token limited to this
     one repository, which it refuses unless the installation includes it; and, asked
     with that token, GHE's id for the repository is the token's `repository_id` (ADR
     0023);
   - the token's `ref` is `refs/heads/<the sync repository's default branch>`, so neither a
     branch nor a tag of the sync repository uploads for others;
   - GHE, asked as the reader App the same way (its installation, a token limited to the
     upload's repository, `GET /repos/{owner}/{name}`), describes the upload's repository,
     and GHE's id for its owner is the sync repository's owner's.
5. **The upload's repository is described by GHE to the reader App** (ADR 0018, 0023,
   0027): visibility, GHE's id and default branch all come from that last answer. The
   token's `repository_visibility`, `repository_id` and `ref_protected` are about the sync
   repository and are not used for the upload's. A `gheToken` the upload brings is not
   used: the job's GHE token, which can read the whole organization, never reaches
   Horizon. Every way GHE cannot answer, the reader App not being installed included,
   refuses the upload (ADR 0018 item 5).
6. **The upload's commit, ref and kind are the job's word.** The token's `sha` and `ref`
   are the sync repository's, so ADR 0025's binding cannot apply; a sync job names them as
   an upload token or a human does, releases included. Its upload is never from a
   protected ref (ADR 0026): `ref_protected` says whether GHE protects the sync
   repository's branch, not the upload's.
7. **`finalizeIndexUpload` and `ingestJob` ask the same questions of the token** but the
   last: the upload's organization is the one its row was filed under, which the creation
   already checked against GHE's ids.
8. **GHE's answer about a sync repository is kept for five minutes**, per repository, its
   name compared without case. A batch of uploads asks the sync App's questions once.
   Removing a repository from the installation, or uninstalling the App, stops its uploads
   within that time. A failure is not kept. The reader App's description is asked for
   each upload and not kept. Installation tokens are not kept either: each is minted for
   one repository, used once and dropped.
9. **A valid Actions token is never tried as an upload token**, for another repository as
   for its own (ADR 0025 item 2): GHE signed it, and it is not one. A refusal names the
   token's repository and ref, which the caller holds.
10. **The CLI is unchanged.** A sync job passes what it uploads explicitly: `--repo`,
    `--ref` and `--source-root` (the target's checkout, whose `HEAD` is the commit
    uploaded). It does not pass `--ghe-token`. `--ref` defaults to `GITHUB_REF`, which in
    a sync job is the sync repository's own ref, so it has to be given.

## Consequences

- Onboarding a repository is one line in the sync repository's list: no `repo register`,
  because the upload creates the row, and no upload token. Adding an organization is two
  App installations by an owner, with no Horizon deploy.
- The sync job still holds a GHE token that can read the repositories it uploads for, to
  clone them. It keeps it: nothing of it is sent to Horizon.
- Trust: anyone who can run the sync repository's default-branch workflows (push to it,
  or dispatch it) can upload any index, of any commit and ref, for any repository of the
  organization. That is an upload token's reach, scoped to an organization and granted by
  its owner. They cannot change a repository's visibility, which is always GHE's answer.
  Protecting the sync repository's default branch is what keeps that group small.
- What a sync job can replace is ADR 0026's answer for an unprotected upload: not a
  snapshot a protected ref uploaded, unless it names a tag, as an upload token can.
- A member who creates a repository with a well-known name gains nothing: it is a sync
  repository only once an owner adds it to the installation, and a repository that takes
  over a sync repository's name is not one, by GHE's id.
- Horizon now holds GHE credentials of its own, the two Apps' keys. All they can do is read
  the metadata of the repositories the Apps are installed on: for the reader App, every
  repository of the organization, which is what Horizon records of a repository on upload
  anyway. Neither reads code. The reader App answers only for sync uploads; upload tokens
  and humans are still described by GHE to the uploader's own token (ADR 0018), though
  the reader App could take that over later.
- An owner who installs the reader App on selected repositories only limits which
  repositories the sync repository can upload for to those.
- Not done: a list in Horizon of which repositories a sync repository may upload for (the
  reader App's installation is the only limit, and the owner's to set), pinning sync
  uploads to a workflow file (`job_workflow_ref`), or enforcing one sync repository per
  organization.
