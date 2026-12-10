# Horizon

Cross-repository code intelligence for GitHub Enterprise (and github.com).

GitHub shows code as text. It can't tell you where a symbol is defined when the
definition is in another repository, or who calls your library across the organization.
Horizon can. CI builds a [SCIP][scip] index of each repository with
[scip-java][scip-java] and uploads it, together with the source files the index names.
Horizon answers **go-to-definition, find-references, find-implementations and hover
across repository boundaries**: in your editor, for coding agents, and over a GraphQL
API.

## What Horizon does

- **Go to definition across repositories, at the right version.** Jump from a call in
  your service into the library repository that defines it, at the release you compiled
  against. If that release was never indexed, Horizon falls back to the closest indexed
  version.
- **Find references across the organization.** "Who calls this API?" covers every indexed
  repository, and all versions of the library are counted together. A reference to
  `mylib 1.2` and one to `mylib 1.3` both show up. Each repository is counted as its
  default branch has it, so indexing branches and pull requests does not repeat callers.
- **Find implementations at any depth.** Subclasses and overrides in other repositories
  are included.
- **Hover**: signature and documentation, including for symbols defined in another
  repository.
- **Browse other repositories at an indexed commit.** Read files, list trees and search
  symbols in every repository you can see.
- **An onboarding queue.** Horizon lists the packages that indexed repositories depend
  on but that no indexed repository provides, ranked by how many repositories consume
  them. That is the list of repositories to onboard next.
- **Libraries nobody uploads, indexed from Maven.** An admin approves a library from that
  queue, and `horizon indexer` indexes each version in use from what it published: Java
  from its sources jar, Scala 3 from the TASTy in its jar. See
  [Third-party libraries](#3-third-party-libraries).
- **Three ways to use it:**
  - `horizon lsp`, a language server that runs next to Metals or jdtls in your editor.
  - `horizon mcp`, an MCP server for Claude Code and other coding agents.
  - A GraphQL API with GraphiQL.
- **Login with GitHub.** Users sign in through GHE OAuth. CI on GitHub Actions uploads
  with its OIDC token, so it needs no stored secret. Other CI systems use scoped upload
  tokens.

Not in scope: full-text or regex search, blame, diffs, PR integration, a web UI, and
completion, diagnostics or rename in the editor. Only JVM languages are indexed today,
through scip-java.

### Where Horizon helps most

Horizon is most useful for **fan-out discovery across repositories**, rather than fan-in
or single-repository navigation — especially for coding agents.

Inside a single repository, coding agents are already effective: the source is on disk,
simple grep is fast, and go-to-definition works locally through a language server or MCP.
Even looking *inward* at a dependency (fan-in) can often be approximated from sources jars
or a clone, though Horizon still helps by resolving the exact release version a build
compiled against without cloning anything.

Where agents struggle is looking **outward** from a repository into the rest of the
organization, where downstream callers are not in the checkout and no dependency jar
points back to them:

- **Find all references across repositories ("who uses this method?"):** list every caller
  of a method, type, or overload across all indexed repositories — aggregated across
  library versions — before changing a signature, deprecating an API, or removing dead
  code.
- **Cross-repository implementations:** find who implements an interface or overrides a
  method in downstream services.
- **Fleet-wide dependency audits:** see which repositories' default branches resolve a
  library at a given version or range (for example, during a migration or security
  advisory), including dependency scopes.
- **Compiler-resolved precision without cloning everything:** cloning and grepping dozens
  or hundreds of repositories is slow, noisy on common names (`.toPath`, overloaded
  methods, same-named types in different packages, comments), and misses calls with no
  matching name at the call site. Because Horizon indexes compiler-resolved SCIP symbols,
  one query answers the exact overload and receiver type across every repository you have
  access to.

Horizon sits alongside local tools rather than replacing them: keep reading and grepping
your current checkout on disk, and use Horizon for everything beyond that repository's
boundary.

### How the cross-repository linking works

After aggregation, scip-java writes every symbol with the package coordinates of the
artifact that defines it:

```
scip-java maven maven/com.example/mylib 1.2.3 com/example/Foo#bar().
└ scheme  └ mgr └ package name            └ ver └ descriptors
```

A reference written while indexing repository A and the definition written while
indexing repository B are **the same string**. So Horizon links them by exact string
match, without guessing from names. The indexer doesn't do this join itself, and Horizon
exists to do it. A repository that doesn't publish Maven coordinates still gets full
navigation inside the repository and into its dependencies. The only thing missing is
other repositories linking into it.

## Using Horizon

### 1. Run the server

Horizon is one binary with two server roles. Both need PostgreSQL 16 and an
S3-compatible bucket (AWS S3, Garage, …). Neither keeps local state. (A third role,
`horizon indexer`, is optional and needs neither: see
[Third-party libraries](#3-third-party-libraries).)

```sh
horizon worker   # ingests uploads; runs migrations and provisions the bucket, so start it first
horizon api      # GraphQL on :8080 (/api/graphql, /graphiql, /api/persisted-queries), / (landing page), /admin, /view, /login, /healthz, /readyz
```

You need a GHE OAuth app with **Enable Device Flow** ticked, since editors log in through
the device flow. The settings are the [environment variables](#configuration) below. See [Container image](#container-image)
for deploying with podman or docker.

### 2. Index repositories in CI

Upload an index on **two** triggers:

- **Default-branch pushes** become `branch_head` snapshots, used for browsing and
  references.
- **Release tags** become `release` snapshots, which hold definitions only and are kept
  for as long as any indexed repository depends on that version. Exact go-to-definition
  into a library needs these. They're the trigger people most often forget to set up.

On GitHub Actions the upload authenticates with the runner's OIDC token, with no secret
to configure:

```yaml
on:
  push:
    branches: [main]
    tags: ['v*']

permissions:
  contents: read
  id-token: write          # lets `horizon upload` fetch an OIDC token

jobs:
  index:
    runs-on: ubuntu-latest
    steps:
      - uses: actions/checkout@v4
      # … set up the JDK and build tool …
      - run: scip-java index                    # writes an aggregated index.scip
      - run: >
          horizon upload --url https://horizon.example.com
          --index index.scip
          --wait
```

`--repo` and `--ref` default to `GITHUB_REPOSITORY` and `GITHUB_REF`, and `--commit` to
the commit checked out in the workspace, on Actions and everywhere else: the index was
built from that checkout. A `refs/tags/*` ref is uploaded as a `release` snapshot.
`--wait` blocks until the index is ingested and fails the step if ingest fails.

Index without scip-java's inverse relationships. Our fork leaves them out; with upstream,
run `scip-java index --aggregate-no-emit-inverse-relationships`. An index that has them
lists a method's overriders as what it overrides, and Horizon stores what the index says
([scip-notes §13](docs/scip-notes.md#13-relationships-are-populated-and-usable)).

An Actions job can upload only the commit and ref it ran for: Horizon compares the upload
with the OIDC token's `sha` and `ref` claims, so leave `--commit` and `--ref` at their
defaults (ADR 0025). A job that checked out some other commit than the one it was started
for is refused.

If the repository's default branch is not `main`, pass `--default-branch`. The OIDC token
does not say which branch that is, and other repositories see this one as its default
branch has it (ADR 0027).

A pull request's job is the exception. GHE runs it for the pull request's *merge* commit,
which no checkout has in its history, so index the head commit instead:

```yaml
on: pull_request

# … permissions as above …
    steps:
      - uses: actions/checkout@v4
        with:
          ref: ${{ github.event.pull_request.head.sha }}
      # … build and index …
      - run: >
          horizon upload --url https://horizon.example.com
          --index index.scip
          --wait
```

The upload needs no extra flags. `--ref` defaults to the pull request's own
`refs/pull/N/merge`, under which its snapshots are filed, always as `branch_head`. Editors
and agents find them by commit, so someone on the branch gets them without doing anything.

The checkout is what matters, and in a pull request's job `horizon upload` checks it,
because the server cannot: the job's token names only the merge commit. It refuses when

- the checkout is the merge commit, which is what `actions/checkout` leaves without the
  `ref:` above. An index of the merge is not an index of the head;
- the checkout is not the head commit the job was started for, which it reads from the
  event payload on the runner. That happens when the branch is checked out by name and has
  moved on since; the newer push has its own job.

Neither applies to any other job. A push to `main` uploads whatever commit it is, a merge
commit included.

Two uploads never replace a snapshot that is already there (ADR 0026): a branch's, when the
commit was indexed from a protected ref (a branch created at the head of a protected
`main`), and a pull request's, when any other ref indexed the commit. The job still ends
`READY`, with nothing ingested, and `--wait` prints why. A tag's upload does replace what
`main` indexed, so a release of the commit `main` is at gets in. Protecting your release
tags on GHE is optional; it keeps a branch at the tagged commit from replacing the release.

On other CI systems, an operator registers the repository and issues a scoped upload
token, which CI passes as `HORIZON_UPLOAD_TOKEN`:

```sh
horizon repo register --repo acme/widgets
horizon token issue --name jenkins --repo acme/widgets --expires-in 90d
horizon token list
horizon token revoke --id 1
```

CI also passes a GHE token that can read the repository, as `HORIZON_GHE_TOKEN` (or
`--ghe-token`); the token the job clones with will do. Horizon asks GHE with it how
visible the repository is and which branch is its default, and does not store it. It does
not authorize the upload; the upload token does.

To upload by hand, run `horizon login --url https://horizon.example.com` first: with no
other credential, `horizon upload` uses that session, and Horizon accepts it for
repositories GHE lets you push to.

Before uploading, the CLI fills in each indexed file's source text from the checkout it
runs in, so run it after the indexer, in the same checkout. It reads only files under
the git top level of the working directory (`--source-root` to override), and lists any
it could not find. Files the indexer generated during the build are included like any
other indexed file. The CLI also adds every other file git tracks at the uploaded commit,
such as the README, build files and configuration. It reads those from git, not from the
disk, and they carry text only, with no navigation. Binary, empty and over-1 MiB files are
skipped. `--no-fill-text` uploads the index as the indexer wrote it, for an index that
already embeds its sources. Horizon stores each file's text once per repository and
content, so later snapshots reuse a file that hasn't changed
([ADR 0033](docs/adr/0033-every-tracked-file-stored-once-per-content.md)). The CLI also
tells Horizon which indexed files git does not track at the commit, generated sources
mostly, since no code host has a page for those
([ADR 0046](docs/adr/0046-a-document-records-whether-git-tracks-it.md)); a CLI that sends
this needs a server that knows it, so upgrade the server first.

It also sends the build's resolved dependencies, transitive ones included, read from the
files scip-java's build plugins leave in the targetroot (`target/scip-targetroot` or
`build/scip-targetroot` under the source root, or `--dependencies <path>`). For sbt,
scip-java's plugin records each dependency's scope (compile, runtime, provided, test), so
a search can leave out libraries only tests use; other builds fall back to
`*dependencies.txt`, which has no scope. That list is what "which repositories use library X at version
Y" is answered from (`find_dependents` below). Without it, the snapshot has no list and
counts as unknown, never as unaffected.

The CLI uploads the index directly to object storage through a presigned URL, so the
bytes never go through the API. Uploading the same commit again replaces its snapshot
cleanly, so a CI retry does no harm.

A commit has one snapshot, so a repository with several indexers runs them all in the job
that uploads and gives each index its own `--index`
([ADR 0049](docs/adr/0049-one-snapshot-per-commit.md)):

```sh
horizon upload --index index.scip --index native/index.scip=native --wait
```

The CLI merges them into one index. An index made in a subdirectory (a Go module, one
service of a monorepo) is rebased onto the repository's root, so its files get the paths
the code host has them at. When the directory an index was made in is not on this
machine, `--index <file>=<directory>` says where it was rooted. A file two indexes name,
a source two builds of a library share, becomes one document with the symbols of both. If
any index is missing or refused, nothing is uploaded. Two jobs that each upload one
language replace each other's snapshot, and `--tool` is gone: upgrade the CLI with the
server.

#### A repository that publishes nothing

sbt gives every project coordinates, published or not. A module that many repositories
declare from one template, a code-generation subproject for one, then has the same
coordinates in each of them over different code, and Horizon joins what are unrelated
classes of one name. A repository that publishes nothing says so
([ADR 0053](docs/adr/0053-a-repository-that-publishes-nothing-says-so.md)):

```sh
horizon upload --index index.scip --all-packages-local --wait
```

Every package the index defines is then uploaded as that repository's own code, under a
local name: `maven/com.example/app_3` at any version becomes `./maven/com.example/app`,
with no version. Navigation inside the repository and into its dependencies is unchanged,
two modules of the repository stay two packages, and nothing in another repository is
joined with it. The builds of one module (`app_3`, `app_2.13`, `app_sjs1_3`) share a local
name, so a class of their shared sources is one symbol. The CLI lists the packages it made
local and what each is called now. Do not pass it for a repository that publishes
anything, since every link into that repository stops; it is refused for a release.

A symbol of such a repository is the same string in every repository built from the same
template, so asking about it by its string names the repository: `in` on
`describe_symbol`, `find_references` and `find_implementations` (`--in-repository
owner/name` on the command line).

#### One package under several names

A library built for two Scala versions or two platforms publishes the same code as
`foo_3`, `foo_2.13` and `foo_sjs1_3`, and a consumer's symbols carry the name of the jar
it compiled against. Horizon joins those names when it is told they are one package
([ADR 0051](docs/adr/0051-package-aliases.md)): references and implementations then cover
every build, and go-to-definition from a build that is not indexed lands in the one that
is, marked approximate.

- A library indexed in several of its builds needs nothing: the sources they share show
  the same definition under each package name, and the alias is inferred.
- Otherwise the build says so in a `*.aliases.txt` file in the targetroot, beside its
  `*dependencies.txt`, or in a file given as `--aliases <file>`. A line with two package
  names is an alias (`maven/com.example/foo_3 maven/com.example/foo_2.13`).
- A line with four fields is a copy: `maven/com.example/bundle 7.0.0
  maven/com.example/greeter 1.2.0` says that the bundle at 7.0.0 carries the `greeter`
  package at 1.2.0, unchanged. Go-to-definition from a consumer of the bundle then lands
  exactly, on that version. Only the default branch's and a release's upload state
  copies.

#### A release without a second build

A snapshot can be a branch's head and a tag's release at once
([ADR 0050](docs/adr/0050-a-snapshot-can-be-a-head-and-a-release.md)), so tagging a commit
`main` already indexed costs neither: the tag's upload replaces the contents and `main`
keeps its head, in either order. When the index does not depend on the ref, the tag's job
need not build at all. It asks Horizon to mark the commit's snapshot as the release, and
uploads only if that is refused:

```sh
horizon indexed --ref refs/tags/v2.0.0 --release-version 2.0.0 || { scip-java index && horizon upload --index index.scip --ref refs/tags/v2.0.0; }
```

The mark is given when the snapshot provides every package of the release at its version:
`--release-version` for a repository of one version, or `--packages <file>` with a
package and its version on each line. The default branch's own job may ask too, after
`horizon upload --wait`, naming the tag with `--ref`; no other branch's job may.

#### From a sync repository

Instead of a workflow in every repository, one repository per organization can index the
others on a schedule, like a Scala Steward setup. An organization owner makes it a **sync
repository** by installing Horizon's sync App on it, choosing "Only select repositories"
and picking that repository, and installing Horizon's reader App on all repositories (see
[Sync repositories](#sync-repositories) for the Apps). Its jobs on its default branch may
then upload for every repository of the organization, with their own OIDC token: no `repo
register`, no upload token, and no GHE token sent to Horizon.

```yaml
# In acme/horizon-sync, on its default branch.
on:
  schedule: [{ cron: '0 3 * * *' }]
  workflow_dispatch:

permissions:
  contents: read
  id-token: write

jobs:
  index:
    runs-on: ubuntu-latest
    strategy:
      matrix:
        repo: [acme/widgets, acme/gadgets]
    env:
      HORIZON_URL: https://horizon.example.com
    steps:
      # Skip the build when Horizon already has this commit (ADR 0030).
      - id: check
        env:
          GH_TOKEN: ${{ secrets.READ_TOKEN }}   # can read the repositories in the list
          GH_HOST: ghe.example.com
        run: |
          sha=$(gh api "repos/${{ matrix.repo }}/commits/main" --jq .sha)
          echo "sha=$sha" >> "$GITHUB_OUTPUT"
          if horizon indexed --repo ${{ matrix.repo }} --ref refs/heads/main --commit "$sha"
          then echo "skip=true" >> "$GITHUB_OUTPUT"
          fi
      - if: steps.check.outputs.skip != 'true'
        uses: actions/checkout@v4
        with:
          repository: ${{ matrix.repo }}
          ref: ${{ steps.check.outputs.sha }}
          token: ${{ secrets.READ_TOKEN }}
      # … set up the JDK and build tool, with the same `if:` …
      - if: steps.check.outputs.skip != 'true'
        run: scip-java index
      - if: steps.check.outputs.skip != 'true'
        run: >
          horizon upload
          --index index.scip
          --repo ${{ matrix.repo }}
          --ref refs/heads/main
          --wait
```

Pass `--repo` and `--ref`: their defaults are the sync repository's own. `--commit`
defaults to the checkout, as everywhere; `horizon indexed` runs before there is one, so it
is given the commit the checkout then takes. `READ_TOKEN` is only for reading and cloning
the repositories; Horizon learns their visibility, id and default branch from GHE through
its reader App. To index a release, check out the tag and pass `--ref refs/tags/<tag>`.

`horizon indexed` takes `horizon upload`'s options without `--index`, and exits 0 when
Horizon has a ready snapshot of that repository and commit, with that ref and kind: what
the upload would make. Anything else, an error included, exits 1, so the job builds
when in doubt. Re-indexing a commit that is already there (a new scip-java, a fixed build)
is running the upload without the check. Use it for default branches and tags: a branch
that is never uploaded again is retired after `HORIZON_GC_BRANCH_IDLE_RETENTION`, however
often it was checked (ADR 0028, 0030).

A sync repository's job is refused from a pull request, from any branch but the default,
and for a repository outside its organization. Anyone who can push to its default branch
can upload any repository of the organization, so protect that branch. Its uploads are
never treated as from a protected ref, so they do not replace what a repository's own
protected `main` indexed, unless they name a tag (ADR 0026, 0029).

### 3. Third-party libraries

A jump into a library ends where the index ends. For a library whose repository will
never upload (a third-party one), Horizon can index what it published to a Maven
repository instead ([ADR 0037](docs/adr/0037-maven-artifacts-indexed-from-what-they-published.md)).

1. **Name the admins.** Set `HORIZON_ADMIN_LOGINS` on the `api` to a comma-separated list
   of GHE logins.
2. **Approve libraries**, signed in as one of them, at **`/admin`**, the admin panel
   ([ADR 0041](docs/adr/0041-an-admin-panel-served-by-the-api.md)). It lists every library
   indexed code uses and nothing provides, most used first. Filter it, tick the ones to
   index and approve them together. Revoke an approval, or retry a version that failed,
   from the same page. The same is in GraphQL, for scripts:

   ```graphql
   { unindexedArtifacts(first: 50) {        # used by indexed code, provided by nothing
       groupId artifactId approved consumerRepos
       versions { version state detail } } }

   mutation { approveArtifact(groupId: "com.google.guava", artifactId: "guava") }
   ```

   An approval is for the artifact: every version in use now, and every version your code
   moves to later. It also covers the library's other builds
   ([ADR 0052](docs/adr/0052-approving-an-artifact-approves-its-other-builds.md)):
   approve `cats-core_3` and the indexer finds `cats-core_2.13`, `cats-core_sjs1_3` and
   the rest in its Maven repositories, which are approved with it and indexed as one
   package under several names, so references join across them. The panel shows a
   library as one line with its builds under it, and a build approved that way can be
   revoked on its own. `revokeArtifactApproval` withdraws it, and `retryArtifactIndex` tries a
   version that failed again. The list covers every repository, private ones included, so
   an admin sees which libraries each uses.
3. **Run an indexer** wherever there is a JDK, a scip-java with `index-artifact` (our fork;
   upstream has no such command), and a way to Maven Central. It
   needs nothing of Horizon's but a token:

   ```sh
   horizon token issue --name indexer --artifacts          # prints HORIZON_INDEXER_TOKEN
   HORIZON_INDEXER_TOKEN=… JAVA_HOME=… horizon indexer --url https://horizon.example.com
   ```

   It asks for work every `--poll-interval` (30s), or with `--once` stops when there is
   none, which suits a scheduled job. Several can run at once.

Each library becomes a repository named `maven:<group>/<artifact>` that every signed-in
person can read, with one release per version (`revision: "33.0.0-jre"`). A version is
dropped again when nothing indexed depends on it.

- **Java** and **Kotlin** artifacts are compiled from their sources jar; files that do not
  compile are left out. **Scala 3** artifacts are read from their TASTy, and a library
  built without `-sourceroot` (Mill) is matched to its sources jar too.
  **Scala 2** artifacts, artifacts with no sources jar, and the JDK show as `UNSUPPORTED`.
- **The indexer reads Maven Central and nothing else** unless you pass `--repository`.
  The queue also lists your own libraries whose repositories are not indexed yet. Do not
  point the indexer at a repository that serves those unless you mean every signed-in
  person to read them: index their repositories instead.

### 4. In your editor

`horizon lsp` is a language server that runs *next to* your language's own server
(Metals, jdtls) and adds what that server can't see: other repositories
([ADR 0010](docs/adr/0010-lsp-server.md)).

```sh
horizon login --url https://horizon.example.com   # GHE device flow; the login lasts 24 hours
horizon lsp                                       # what the editor runs
horizon logout --url https://horizon.example.com  # revokes the session
```

- In your own checkout, Horizon answers only what lies in other repositories:
  go-to-definition into a dependency's repository at the version you use, and references
  and implementations *elsewhere*. Your own repository stays with your language server.
- Horizon finds the newest indexed commit that your `HEAD` descends from and maps
  positions past your local edits. A line you have edited gets no answer rather than a
  wrong one.
- Locations in other repositories open as read-only `horizon://owner/name@sha/path`
  documents, and every request (definition, references, implementations, hover) works
  inside them.

`login` stores an `hzs_…` session in `$XDG_CONFIG_HOME/horizon/credentials` (mode 0600).
Your GHE token stays on the server. **Neovim:** see [editors/nvim](editors/nvim/README.md).
Other editors need a small handler for the `horizon:` scheme, which uses the custom
`horizon/readFile` request, and `horizon/listFiles` for a URI ending in a slash: a
directory of that commit, which is how the Neovim plugin browses from an open file.
`horizon/searchText`, `horizon/readFiles` and `horizon/findFiles` give an editor what the
agents' `search_text`, `read_files` and `find_files` tools do. A request that is still
waiting on Horizon reports LSP work-done progress.

### 5. For coding agents

`horizon mcp` is an [MCP](https://modelcontextprotocol.io) server on stdin/stdout. It
gives Claude Code, or any other MCP client, the same cross-repository index as tools
([ADR 0011](docs/adr/0011-mcp-server.md)). It uses the session that `horizon login`
stores.

An agent already navigates a single repository well using local file reads, grep, and
local go-to-definition. `horizon mcp` adds the **fan-out discovery** an agent cannot get
from one checkout — finding all callers of a method across repositories, checking
downstream implementations, auditing which services depend on a library version, and
reading the files in other repositories that turn up (see
[Where Horizon helps most](#where-horizon-helps-most)).

```sh
horizon login --url https://horizon.example.com
claude mcp add horizon -- horizon mcp             # Claude Code; other clients: run `horizon mcp`
```

For Claude Code there is also a plugin ([`editors/claude-plugin`](editors/claude-plugin)),
which registers the same server:

- **Nix / home-manager:** `inputs.horizon.packages.<system>.claude-plugin` is the plugin
  with `horizon` pinned to the same build (`$HORIZON_BIN` still overrides it). Pass it with
  `claude --plugin-dir`, or add it to your Claude Code plugin list.
- **Without Nix:** `/plugin install horizon --marketplace https://github.com/ghostbuster91/horizon.git`
  in Claude Code (2.1.275 or later), or
  `claude plugin marketplace add ghostbuster91/horizon && claude plugin install horizon@horizon`.
  It runs the `horizon` on your `PATH`, or `$HORIZON_BIN`.

Every tool is also a command, for a person or a script: `horizon mcp <tool>` makes the
call an agent would make and prints the result as JSON. Required arguments are
positional; the rest are flags named after the tool's arguments (`--exclude-repository`,
and `--at-line`, `--at-column`, ... for a position). `horizon mcp <tool> --help` lists
them.

```sh
horizon mcp search_symbols Greeter                # find the SCIP symbol string by name
horizon mcp find_references 'semanticdb maven maven/com.acme/mylib 1.2.3 com/acme/Greeter#greet().'
horizon mcp describe_symbol 'scip-java maven . . com/acme/Main#' --in-repository acme/billing
horizon mcp symbols_at acme/billing src/main/java/com/acme/Main.java 12
horizon mcp read_file acme/mylib src/main/java/com/acme/Greeter.java | jq -r .content
horizon mcp read_files '[{"repository":"acme/mylib","path":"src/main/java/com/acme/Greeter.java"},
  {"repository":"acme/billing","path":"src/main/java/com/acme/Main.java","startLine":10,"endLine":20}]' --jsonl
horizon mcp find_dependents org.apache.logging.log4j:log4j-core --at-least 2.0 --below 2.17.1
```

`--jsonl`, on a tool whose result is one list (`read_files`, `find_files`,
`list_repositories`, ...), prints each element of it on its own line instead of the whole
result, for a script to read line by line.

| Tool | What it answers |
| --- | --- |
| `search_symbols` | Symbols whose name contains a query, in every repository you can see, and the JDK's or a third-party library's when indexed code uses them |
| `describe_symbol` | A symbol's signature, documentation, package and definitions |
| `find_references` | Who references a symbol, per file and by location, optionally leaving out one repository |
| `find_implementations` | Implementations and overrides, at any depth |
| `symbols_at` | The symbols on a line of an indexed file, which is how to get from code to a symbol |
| `read_file`, `list_files` | Files of other repositories at an indexed commit |
| `read_files` | Several files, or windows of them, from any repositories and commits in one call |
| `find_files` | Files of an indexed repository whose path contains a query |
| `list_repositories` | What is indexed |
| `list_snapshots` | The indexed commits of a repository, newest first, and which one answers your checkout |
| `find_dependents` | Which repositories' default branches resolve a library at a version or in a range (e.g. a security advisory's), in which scope, and how many have no dependency list |

When started inside a git checkout, calls about that repository without a `revision` are
answered from its newest indexed ancestor, with line numbers mapped to your checkout.
Symbols are SCIP symbol strings, and lines and columns are 1-based. The tools are defined
in [`horizon-tools.smithy`](modules/mcp/src/main/smithy/horizon-tools.smithy). Their doc
comments there are the descriptions the model reads.

### 6. In the browser

A Chrome/Firefox extension makes GHE's file view navigable from the same index
([ADR 0035](docs/adr/0035-browser-extension-for-ghe-file-views.md)). Hover a token for its
signature and documentation, Ctrl/⌘-click it to go to its definition (in whichever
repository that is), or open its references across repositories in a side panel. It works
on files at a commit Horizon indexed; other commits show a "not indexed" note.

A location GHE has no page for, such as a generated source or a file of a Maven artifact
Horizon indexed, opens in Horizon's own viewer instead, at
`/view/<owner>/<name>/<commit>/<path>`, where hover, go-to-definition and references keep
working ([ADR 0047](docs/adr/0047-locations-open-on-their-code-host-or-in-horizon.md)).

```sh
sbt browserExtension/packageExtension   # unpacked under target/out/sjs1/scala-3.9.0/horizon-browser-extension/extension/, plus a zip
nix build .#browser-extension           # unpacked extension directory (`.#browser-extension.zip` for the zip)
nix build .#firefox-extension           # Firefox XPI under share/mozilla/extensions/{ec8030f7-c20a-464f-9b0e-13a3a9e97384}/
```

Load the unpacked directory (Chrome: `chrome://extensions` → "Load unpacked", or Chromium
`--load-extension=<store-path>`; Firefox: `about:debugging` → "Load Temporary Add-on", pick
`manifest.json`). On Nix / home-manager, `inputs.horizon.packages.<system>.firefox-extension`
can be passed to `programs.firefox.profiles.<name>.extensions.packages` (or `pkgs.wrapFirefox`);
because the XPI is unsigned, Firefox needs `xpinstall.signatures.required = false` (Developer
Edition, Nightly, ESR, LibreWolf, Zen, …). In its options, enter Horizon's and GHE's addresses,
grant access to those two sites, and sign in. That is the same device flow `horizon login` uses,
so GHE's OAuth app needs device flow enabled. The session is kept in the extension, and GHE pages
never see it.

### 7. The GraphQL API

`/api/graphql` serves navigation (repositories, snapshots, file trees and text,
occurrences, definition/references/implementations/hover by position, symbol search,
unprovided packages, a package's dependents) and the ingest control plane. `/graphiql` is the explorer. The
schema is described in [spec §6](docs/spec.md#6-graphql-api).

Only signed-in users may send ad-hoc queries, and those are rate-limited. Everything else
must be a persisted query, and CI tokens may only call the upload fields. Query depth,
field count and cost are limited.

### Access control

Every query checks access in SQL, including the counts, so a reference count never
reveals that a hidden repository exists. Everyone sees `public` repositories. A
signed-in user also sees every `internal` repository, as GHE shows them to every member of
the enterprise, and the `private` repositories GHE lets them read. Anonymous callers and CI
tokens see `public` repositories only, so `horizon lsp` and `horizon mcp` need
`horizon login` first.
Horizon asks GHE (`/user/repos`) as that user and caches the answer for 5 minutes, so a
revoked grant can stay visible that long. If GHE can't be reached, private repositories
are hidden. CI tokens see only the jobs of the repository they upload for, and only their
progress: not the snapshot, and so none of its files (ADR 0020).

A login lasts 24 hours, in the browser and for `horizon login` alike (ADR 0022). Horizon
does not ask GHE about a session again while it lives, so someone removed from GHE keeps
its `internal` repositories for at most that long.

Horizon records a repository's visibility as GHE reports it, on every upload: from the
Actions OIDC token's `repository_visibility` claim, or by asking GHE with the uploader's
GHE token or login session. The uploader cannot set it (ADR 0018). `horizon repo register`
creates a repository as `private` until its first upload.

The repository's default branch comes from the same answer when GHE is asked, with an
upload token or a login session. An Actions token has no claim for it, so an Actions
upload records what `--default-branch` says (ADR 0027).

Between uploads, [GHE's webhook](#ghe-webhook) keeps that from going stale: a repository
made private or deleted on GHE is hidden at once (ADR 0021), and one renamed or moved to
another owner keeps everything Horizon indexed for it, under its new name (ADR 0023).

Horizon knows a repository by GHE's own id for it, which every upload brings, not by its
name. So a rename loses nothing, and a new repository created under a name an old one gave
up starts empty: the old one's snapshots are hidden, not inherited. A private repository is
shown to whoever GHE grants *that repository*, whatever it is called now.

## Deployment

### Container image

One image serves both roles, and the command picks one. Configuration is the
`HORIZON_*` environment variables below.

```sh
podman build -t horizon .                     # or docker build (uses BuildKit cache mounts)
podman build --build-arg HORIZON_VERSION=1.2.3 -t horizon:1.2.3 .

podman run -d --env-file horizon.env -p 8080:8080 horizon api
podman run -d --env-file horizon.env horizon worker
podman run --rm --env-file horizon.env horizon token issue --name ci --repo org/name
```

- Both roles are stateless: everything lives in Postgres and the bucket, so there is no
  volume to mount and either role can run as several replicas.
- The base is distroless's Java 21 image (`java21-debian12`), Temurin's whole JRE.
  There is no shell, so `podman exec … sh` won't work. JVM flags go in
  `JDK_JAVA_OPTIONS` (default `-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError`).
  The JVM echoes them as a `NOTE: Picked up …` line on startup.
- The image runs as distroless's `nonroot` user, uid/gid `65532`.
- If your GHE uses a private CA, mount a truststore with its certificate into the
  container and add `-Djavax.net.ssl.trustStore=…` to `JDK_JAVA_OPTIONS`.
- Probes: `GET /healthz` (liveness) and `GET /readyz` (Postgres reachable) on the api.
  Every response carries an `X-Request-Id`, the caller's own when it sent a plain one,
  which names the request in every line the api logs for it.
  The image has no `HEALTHCHECK`, so leave that to the orchestrator.
- Both roles exit promptly on SIGTERM.
- Outside a container, `sbt cli/stage` builds a launcher with the same classpath at
  `target/out/jvm/scala-3.9.0/horizon-cli/universal/stage/bin/horizon`.

### Configuration

| Variable | Role | Default |
|---|---|---|
| `HORIZON_DB_HOST`, `HORIZON_DB_PORT`, `HORIZON_DB_NAME`, `HORIZON_DB_USER`, `HORIZON_DB_PASSWORD` | `api`, `worker`, admin | `localhost:5432` / `horizon` |
| `HORIZON_DB_AUTH`, `HORIZON_DB_IAM_REGION` | `api`, `worker`, admin | `password` (`HORIZON_DB_PASSWORD`); `iam` for RDS IAM authentication, in the database's region |
| `HORIZON_DB_SSL_MODE` | `api`, `worker`, admin | `verify-full` (TLS, certificate and hostname checked); `disable` for plain TCP |
| `HORIZON_DB_SSL_ROOT_CERT` | `api`, `worker`, admin | unset: the JVM trust store. A PEM file of authorities, e.g. the RDS bundle |
| `HORIZON_DB_MAX_SESSIONS` | `api`, `worker`, admin | `20` api, `4` worker, `1` admin |
| `HORIZON_DB_READ_TIMEOUT` | `api`, `worker`, admin | `60s`; `5m` worker. How long a request may wait for Postgres to answer before its connection is dropped, so it bounds a hang on a database that vanished (a failover). An idle connection has no limit |
| `HORIZON_S3_BUCKET`, `HORIZON_S3_REGION`, `HORIZON_S3_ENDPOINT`, `HORIZON_S3_ACCESS_KEY_ID`, `HORIZON_S3_SECRET_ACCESS_KEY` | `api`, `worker` | region `garage`; without keys, the SDK's default credentials chain |
| `HORIZON_S3_PATH_STYLE` | `api`, `worker` | `true` when `HORIZON_S3_ENDPOINT` is set, `false` otherwise (AWS default) |
| `HORIZON_S3_RAW_UPLOAD_RETENTION_DAYS` | `worker` | `30` |
| `HORIZON_S3_PROVISION_BUCKET` | `worker` | `true`: create the bucket and its lifecycle rule at startup |
| `HORIZON_HTTP_PORT`, `HORIZON_CORS_ALLOWED_ORIGINS`, `HORIZON_INSECURE_COOKIES` | `api` | `8080`, empty (disabled), `false` |
| `HORIZON_ADHOC_RATE_LIMIT_PER_MINUTE`, `HORIZON_ADHOC_RATE_LIMIT_BURST` | `api` | `60`, `20` |
| `HORIZON_ADMIN_LOGINS` | `api` | empty: nobody. The GHE logins, comma-separated, that may approve [third-party libraries](#3-third-party-libraries) for indexing and see which libraries every repository uses |
| `HORIZON_GHE_HOST`, `HORIZON_GHE_OAUTH_*` | `api` | required |
| `HORIZON_SESSION_CIPHER_KMS_KEY_ID`, `HORIZON_SESSION_CIPHER_KMS_REGION` | `api`, `session-key` | the AWS KMS key (id, ARN or alias) that wraps the session cipher's keys; the region defaults to the instance's. See [Session cipher keys](#session-cipher-keys) |
| `HORIZON_SESSION_CIPHER_KEY` | `api`, `session-key` | without KMS: the master key itself, base64 of 32 bytes (`openssl rand -base64 32`). Exactly one of this and the KMS key is required |
| `HORIZON_GHE_OIDC_ISSUER`, `HORIZON_GHE_OIDC_JWKS_URI` | `api` | required; see [Actions OIDC](#actions-oidc) |
| `HORIZON_GHE_OIDC_AUDIENCE` | `api` | `horizon`, what `horizon upload --oidc-audience` asks for by default |
| `HORIZON_GHE_API_BASE` | `api` | `$HORIZON_GHE_HOST/api/v3`; set `https://api.github.com` for github.com |
| `HORIZON_GHE_WEBHOOK_SECRET` | `api` | unset: no webhook endpoint. The secret of the [GHE webhook](#ghe-webhook) |
| `HORIZON_GHE_SYNC_APP_ID`, `HORIZON_GHE_SYNC_APP_PRIVATE_KEY`, `HORIZON_GHE_READER_APP_ID`, `HORIZON_GHE_READER_APP_PRIVATE_KEY` | `api` | unset: no [sync repositories](#sync-repositories). Each of Horizon's two GHE Apps' numeric id, and the PEM private key GHE issued for it; all four or none |
| `HORIZON_WORKER_ID`, `HORIZON_WORKER_LEASE_TIMEOUT`, `HORIZON_WORKER_MAINTENANCE_INTERVAL` | `worker` | `15m`, `5m` |
| `HORIZON_WORKER_MAX_ATTEMPTS`, `HORIZON_WORKER_MIN_POLL_INTERVAL`, `HORIZON_WORKER_MAX_POLL_INTERVAL` | `worker` | `5`, `2s`, `30s` |
| `HORIZON_GC_DEFAULT_BRANCH_RETAIN` | `worker` | `3` |
| `HORIZON_GC_RELEASE_GRACE_PERIOD` | `worker` | `14d`. How long a release is kept at a time. When that time has passed, it is kept another period if a branch head uses a package it would be read for, and dropped otherwise ([ADR 0050](docs/adr/0050-a-snapshot-can-be-a-head-and-a-release.md)) |
| `HORIZON_GC_FAILED_RETENTION`, `HORIZON_GC_SESSION_EXPIRED_RETENTION` | `worker` | `24h`, `7d` |
| `HORIZON_GC_BRANCH_IDLE_RETENTION` | `worker` | `30d`. How long a branch's or pull request's latest snapshot is kept with nothing newer on its ref. Never applies to the default branch, a release, or a ref GHE protects |
| `HORIZON_GC_SOURCE_TEXT_GRACE_PERIOD` | `worker` | `24h`. How long a stored file text no snapshot uses any more is kept before it is deleted. Texts are stored once per repository and content ([ADR 0033](docs/adr/0033-every-tracked-file-stored-once-per-content.md)) |
| `HORIZON_URL` | `upload`, `indexed`, `indexer`, `login`, `logout`, `lsp`, `mcp` | stands in for `--url` |
| `HORIZON_INDEXER_TOKEN`, `JAVA_HOME` | `indexer` | required: the token from `horizon token issue --artifacts`, and a JDK (for `javac`). `scip-java` is found on `PATH`, or named with `--scip-java`, and must have `index-artifact` ([ADR 0043](docs/adr/0043-artifacts-indexed-by-scip-java-index-artifact.md)) |
| `HORIZON_LOG_LEVEL` | all | `INFO` |
| `HORIZON_LOG_FORMAT` | all | `text`; `json` for one JSON object per line. Either way a request's lines carry `request_id`, `trace_id` and `span_id`, an ingest job's `job_id`, `upload_id`, `repo` and `commit`, and an artifact job's `claim_id`, `artifact` and `attempt` ([ADR 0032](docs/adr/0032-logging-context-and-telemetry.md)) |
| `HORIZON_OTEL_ENABLED` | `api`, `worker`, `indexer` | `false`. `true` sends traces and metrics through the OpenTelemetry SDK, configured by the standard `OTEL_*` variables (`OTEL_EXPORTER_OTLP_ENDPOINT`, `OTEL_TRACES_SAMPLER`, ...). It exports OTLP over `http/protobuf`, the only protocol it ships a sender for. The service name is `horizon-api`, `horizon-worker` or `horizon-indexer` unless `OTEL_SERVICE_NAME` says otherwise |

### Actions OIDC

An Actions upload's token must have been issued by `HORIZON_GHE_OIDC_ISSUER`, exactly, and
signed by a key from `HORIZON_GHE_OIDC_JWKS_URI`:

| GHE | `HORIZON_GHE_OIDC_ISSUER` | `HORIZON_GHE_OIDC_JWKS_URI` |
|---|---|---|
| GHE Server | `https://<ghe-host>/_services/token` | `https://<ghe-host>/_services/token/.well-known/jwks` |
| github.com | `https://token.actions.githubusercontent.com` | `https://token.actions.githubusercontent.com/.well-known/jwks` |

The issuer's `/.well-known/openid-configuration` names its `jwks_uri`. To see what your GHE
actually puts in a token, run this once from any repository; `iss` is the issuer to set,
and `repository_visibility` and `repository_id` must be present, since Horizon records
them as the repository's visibility and identity and refuses a token without either. So
must `sha` and `ref`, which an upload's commit and ref are held to. `event_name` is how
a pull request's job is told apart, and `ref_protected` is what keeps a snapshot from being
replaced by a branch's upload of the same commit:

```yaml
on: workflow_dispatch
permissions: { id-token: write, contents: read }
jobs:
  claims:
    runs-on: ubuntu-latest
    steps:
      - run: |
          token=$(curl -sSf -H "Authorization: bearer $ACTIONS_ID_TOKEN_REQUEST_TOKEN" \
            "$ACTIONS_ID_TOKEN_REQUEST_URL&audience=horizon" | jq -r .value)
          payload=$(echo "$token" | cut -d. -f2 | tr '_-' '/+')
          while [ $(( ${#payload} % 4 )) -ne 0 ]; do payload="$payload="; done
          echo "$payload" | base64 -d | jq '{iss, aud, repository, repository_id, repository_visibility, sha, ref, ref_protected, event_name}'
```

It prints the token's claims, not the token.

### Sync repositories

Sync repositories ([above](#from-a-sync-repository)) need Horizon to have two GHE Apps
of its own: a **sync App**, whose installation says which repository is the sync
repository, and a **reader App**, through which Horizon reads what the repositories it
uploads for are. Two, because an App is installed once per organization, and the two
installations cover different repositories. Create both (organization or enterprise
settings → Developer settings → GitHub Apps) the same way:

- **Repository permissions**: `Metadata: read-only`, and nothing else;
- no webhook, no callback URL, no user authorization;
- **Where can this GitHub App be installed?**: any account, if more than one organization
  will have a sync repository.

Generate a private key on each one's settings page, and set `HORIZON_GHE_SYNC_APP_ID` /
`HORIZON_GHE_SYNC_APP_PRIVATE_KEY` and `HORIZON_GHE_READER_APP_ID` /
`HORIZON_GHE_READER_APP_PRIVATE_KEY` to the Apps' numeric ids and downloaded PEMs. Then
each organization's owner installs

- the sync App on the organization's sync repository, with "Only select repositories".
  An installation on all repositories designates none;
- the reader App on all repositories. Installed on selected repositories only, it limits
  the sync repository to uploading for those.

Horizon asks GHE, as the sync App, whether an upload's token comes from a sync repository,
and keeps the answer five minutes: uninstalling the App, or removing the repository from
the installation, takes effect within that. It asks as the reader App on every upload.

### Session cipher keys

Horizon keeps each signed-in user's GHE token, encrypted, because it asks GHE as that user.
The keys that encrypt them are stored in Postgres, wrapped by a master key Horizon does not
store (ADR 0024):

- **AWS KMS**: set `HORIZON_SESSION_CIPHER_KMS_KEY_ID`. Nothing secret is configured; the
  api asks KMS with the instance's own credentials, once at startup and when a key changes.
- **No KMS**: set `HORIZON_SESSION_CIPHER_KEY`. The tokens are then as safe as the place
  that key is kept.

The api makes the first key when it starts. After that:

```sh
horizon session-key list            # which key seals new sessions, which only open old ones
horizon session-key rotate          # a new key; sessions sealed under older keys keep working
horizon session-key retire --id 1   # delete a key: every session sealed under it is signed out
```

These read the same `HORIZON_DB_*` and `HORIZON_SESSION_CIPHER_*` as the api. A rotation or
a retirement reaches every running api within 5 minutes, with no restart. A key is no
longer in use once the last session sealed under it has expired, 24 hours after the
rotation that replaced it. Changing the master key itself (another KMS key, or the same one
under another name) signs everyone out.

### GHE webhook

A repository's visibility is recorded when it uploads. The webhook is what tells Horizon
about a change in between: without it, a repository made private on GHE stays visible in
Horizon until its next upload, which for one that has stopped building is never.

1. Choose a secret and set it as `HORIZON_GHE_WEBHOOK_SECRET` on the `api`.
2. In GHE, add a webhook: on GHE Server a global one (*Site admin → Hooks*) covers every
   organization; otherwise one per organization.
   - Payload URL: `https://<horizon>/webhooks/ghe`
   - Content type: `application/json`
   - Secret: the same secret
   - Events: *Repositories*, *Pull requests* and *Branch or tag deletion* (the
     `repository`, `pull_request` and `delete` events). Horizon ignores the rest
3. GHE sends a `ping`; the delivery should show a `200`.

A delivery does three things to the repository it names, found by GHE's id for it: one
GHE made more private is tightened to match, one GHE deleted is hidden, and one GHE renamed
or transferred takes its new name, keeping its history. It never makes a repository more
visible and never changes who may read a private one, so replaying an old delivery, or
forging one with a stolen secret, can at worst hide a repository or mislabel it until its
next upload. Deliveries without a valid `X-Hub-Signature-256` get a `403`.

A repository that has not uploaded since Horizon began recording ids is known by name
only: for it, a rename or transfer hides the old name, as there is nothing to follow it by.

The webhook also tells Horizon when a ref is finished: a pull request closed, merged or
not, or a branch deleted. That ref's snapshot is then dropped instead of being kept as the
last one its ref ever uploaded (ADR 0028). The default branch's snapshot and releases are
never dropped this way. Without these events, such a snapshot goes after
`HORIZON_GC_BRANCH_IDLE_RETENTION` with nothing newer.

GHE does not retry a failed delivery by itself. One lost while Horizon was down leaves
that repository as it was until its next upload; redeliver it from the webhook's *Recent
Deliveries* in GHE.

### On AWS

- **The session cipher's master key: KMS.** Create a symmetric KMS key, set
  `HORIZON_SESSION_CIPHER_KMS_KEY_ID` to its id, ARN or alias, and leave
  `HORIZON_SESSION_CIPHER_KEY` unset. Allow the api's role `kms:GenerateDataKey` and
  `kms:Decrypt` on it; the worker needs neither. Both calls carry the encryption context
  `horizon:purpose = session-cipher-key`, so the policy can be limited to it with a
  `kms:EncryptionContext:horizon:purpose` condition.
- **Postgres (RDS or Aurora).** RDS requires TLS by default, which `verify-full` gives.
  Mount AWS's CA bundle (`global-bundle.pem`) and point `HORIZON_DB_SSL_ROOT_CERT` at
  it, and use the instance's DNS endpoint as `HORIZON_DB_HOST`: the certificate names
  the endpoint, so an IP address or a CNAME of your own fails the hostname check.
- **No database password: RDS IAM authentication.** Set `HORIZON_DB_AUTH=iam` and
  `HORIZON_DB_IAM_REGION`, and leave `HORIZON_DB_PASSWORD` unset. Each new connection
  then signs in with a 15-minute token made from the instance profile's credentials.
  Once, on the AWS side:
  1. Turn on IAM database authentication for the instance or cluster.
  2. Create the database user and let it sign in with IAM, as the master user:
     `CREATE ROLE horizon LOGIN; GRANT rds_iam TO horizon;`, and make it the owner of
     the `horizon` database, since the worker runs the migrations.
  3. Allow the instance profile's role `rds-db:connect` on
     `arn:aws:rds-db:<region>:<account>:dbuser:<DbiResourceId or cluster resource id>/horizon`.
- **S3.** Set `HORIZON_S3_REGION` to the bucket's region and leave `HORIZON_S3_ENDPOINT`,
  `HORIZON_S3_PATH_STYLE`, and the keys unset. Path style defaults to `false` without a
  custom endpoint, and credentials come from the instance profile of the EC2 instance
  Horizon runs on (or an ECS task role).
- **The bucket.** Either let the worker create it at startup, or create it yourself (with
  Terraform, say) and set `HORIZON_S3_PROVISION_BUCKET=false`. Without provisioning, add
  the rule it would have added: expire objects under `uploads/expiring/` after 30 days.
  Provisioning keeps any other lifecycle rules the bucket has.
- **IAM.** Both roles need `s3:GetObject`, `s3:PutObject`, `s3:DeleteObject` on the
  bucket's objects and `s3:ListBucket` on the bucket. The api signs the CI's upload URLs
  with its own credentials, which is why it needs `PutObject`. A provisioning worker also
  needs `s3:CreateBucket`, `s3:GetLifecycleConfiguration` and
  `s3:PutLifecycleConfiguration`.
- **Network.** The api serves plain HTTP and sets `Secure` cookies, so terminate TLS in
  front of it (an ALB). CI runners upload straight to S3 through presigned URLs, so they
  need to reach the bucket. The api needs your GHE, for login, `/user/repos` and the
  Actions OIDC keys.

## Development

```sh
nix develop          # sbt + JDK 21 + PostgreSQL 16 + Garage
sbt test             # unit, schema (Postgres 16), S3 (Garage v2) and end-to-end suites
sbt formatAll        # scalafmt + scalafix (run before committing)
```

The devShell is required. The schema suites boot a throwaway PostgreSQL 16 cluster with
`initdb`/`pg_ctl`, and the object-store suite boots a throwaway Garage v2 server. They
fail rather than skip when the binaries are missing.

To run Horizon locally, start Postgres and Garage with [compose.yaml](compose.yaml)
(`docker compose up -d`), then inside `nix develop`. The compose Postgres has no TLS, so
set `HORIZON_DB_SSL_MODE=disable` (and `HORIZON_INSECURE_COOKIES=true` to log in over
plain HTTP):

```sh
sbt "cli/run worker"
sbt "cli/run api"
sbt "cli/run repo register --repo org/name"
sbt "cli/run token issue --name local --repo org/name --expires-in 1d"
sbt "cli/run upload --url http://localhost:8080 --index index.scip --repo org/name --commit $SHA --ref refs/heads/main --ghe-token $GHE_TOKEN --wait"
```

### How it is built

Every navigation query is a one-hop index lookup, so storage is PostgreSQL plus object
storage, with no graph database. For each symbol, Postgres holds the definitions and one
row per (symbol, file). Each file's full list of occurrences sits in S3 as a
zstd-compressed blob that is fetched only when the file is opened. The worker streams an
uploaded index one document at a time, so memory grows with the largest file, not with
the index. It makes the finished snapshot visible in a single transaction, so readers
never see a half-written one. File contents come from the upload itself: `horizon upload`
fills each document's text in from the CI checkout, and the worker stores it in S3 next
to the occurrences ([ADR 0014](docs/adr/0014-source-text-from-upload.md)).

| Module | What it is |
|---|---|
| `modules/scip` | The SCIP wire vocabulary: symbol parsing, descriptors, package coordinates, and `symbol_hash` / `symbol_key` ([spec §2](docs/spec.md#2-domain-model)) |
| `modules/telemetry` | What the api, worker and indexer roles log and trace with: the per-request and per-job log context copied into the MDC, request ids, and otel4s backed by the OpenTelemetry SDK when enabled ([ADR 0032](docs/adr/0032-logging-context-and-telemetry.md)) |
| `modules/scip-index` | Streaming reader for an aggregated `index.scip`, one document at a time, never the whole file *(notes §1, §6)* |
| `modules/db` | Flyway schema migrations, surrogate IDs, Skunk codecs, and session plumbing ([spec §3](docs/spec.md#3-storage)) |
| `modules/occurrence-blob` | The stored format for a file's occurrences: per-document symbol dictionary, delta-encoded ranges, zstd *(spec §3)* |
| `modules/object-store` | Occurrence blobs and raw uploads over S3 (tested against a real Garage), including presigned PUTs and bucket lifecycle provisioning *(spec §3, §6)* |
| `modules/ingest` | Streaming snapshot ingest, Postgres `SKIP LOCKED` job queue, retry backoff, heartbeats, stale-job reaper, and `SnapshotGc` *(spec §4)* |
| `modules/resolution` | Definition resolution (local → sentinel stop → exact `symbol_hash` → approximate `symbol_key` ranked by `VersionOrder` → ACL predicate) *(spec §2)* |
| `modules/auth` | GHE OAuth + PKCE + AES-256-GCM sessions, GHE Actions OIDC JWKS verification, Argon2id scoped upload tokens, and GHE webhook signatures *(spec §5)* |
| `modules/api-queries` | The GraphQL documents `horizon lsp` and `horizon mcp` send by hash. The api registers them and checks them against the schema *(ADR 0010, 0011)* |
| `modules/api-client` | The client side of the API: persisted-query requests, the stored `hzs_` session, and the user's checkout read with JGit *(ADR 0010, 0011)* |
| `modules/api` | Caliban GraphQL API with ZQuery batching, depth/field/cost limits, persisted queries, per-user ad-hoc rate limiting, CORS, the editor device-flow login, and `/healthz` / `/readyz` probes *(spec §6)* |
| `modules/lsp` | The language server: cross-repository navigation over the GraphQL API, next to the language's own server, with the LSP model from lsp-smithy *(ADR 0010, 0012)* |
| `modules/mcp` | The MCP server: the same navigation as tools for coding agents, defined in Smithy *(ADR 0011)* |
| `modules/cli` | The single `horizon` binary (`api`, `worker`, `indexer`, `upload`, `repo register`, `token issue\|list\|revoke`, `session-key rotate\|list\|retire`, `login`, `logout`, `lsp`, `mcp`) *(spec §4, §5, §6)* |

## Documents

| | |
|---|---|
| [docs/spec.md](docs/spec.md) | The specification: architecture, data model, API, auth, ingest, risks |
| [docs/scip-notes.md](docs/scip-notes.md) | What `scip-java` *actually* emits, verified against its source |
| [docs/adr/README.md](docs/adr/README.md) | Architecture Decision Records (ADRs) |
| [docs/agent-eval.md](docs/agent-eval.md) | Scenarios for testing whether Horizon helps a coding agent (designed, not yet run) |

[scip]: https://github.com/sourcegraph/scip
[scip-java]: https://github.com/sourcegraph/scip-java
