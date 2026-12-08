# 0047: A location opens on its code host when that has a page for it, and in Horizon's viewer always

- **Status**: Accepted

## Context

The browser extension (ADR 0035) turned every location into GHE's page for its file at
its commit. Two kinds of location have no such page, and a jump into either landed on a
404:

- **A file the build wrote**, a generated source: Horizon has its text and its
  occurrences (ADR 0014), git does not track it (ADR 0046), so no code host shows it.
- **A Maven artifact's file** (ADR 0037): its `repo` row is `maven:<group>/<artifact>`,
  which GHE knows nothing about.

An editor opens both through `horizon:` URIs. A browser needs a page to go to.

Libraries will not all come from one GHE. A boolean "is on GHE" would have been wrong as
soon as a second host (github.com, Bitbucket, GitLab) held one, and each host lays its file
pages out differently (`/blob/<sha>/<path>#L<n>`, `/browse/<path>?at=<sha>#<n>`,
`/-/blob/<sha>/<path>#L<n>`). Building those URLs in every client (the extension, the
viewer, later the editor) would repeat each layout in each.

## Decision

**Every `Location` says where it opens, both of them: `hostUrl`, its line on its
repository's code host, null when that host has no page for it; and `horizonUrl`, its line
in Horizon's own viewer, which every location has. The server builds both. Horizon serves
the viewer at `/view/<owner>/<name>/<commit>/<path>`.**

1. **A code host is a page layout, decided per repository** (`Links`, `CodeHost`). Today
   every repository is GHE's, the one Horizon signs in with (`HORIZON_GHE_HOST`), except a
   Maven artifact, which is on no host. `CodeHost.GitHub` is GHE's and github.com's layout
   alike. A repository from another host becomes a fact of its `repo` row, and a layout a
   new `CodeHost` case, when something ingests one; nothing does yet, and a column with one
   value would have recorded nothing.
2. **No `hostUrl` for an untracked file.** `document.tracked = false` (ADR 0046) is no
   page on any host. Unknown tracking (snapshots from before ADR 0046) counts as tracked,
   which is what every link assumed before.
3. **`horizonUrl` from Horizon's own address**, taken from where GHE sends a login back to
   (`HORIZON_GHE_OAUTH_REDIRECT_URI`), the address people reach Horizon by. `Document`
   carries a line-less `hostUrl` too, for a page showing the whole file.
4. **The viewer is a page of the api**, built and served like the admin panel (ADR
   0041): the `codeViewer` Scala.js module, linked into the api's jar, one HTML page for
   every `/view/…` path, a client of the GraphQL API only. It reads the file with
   `BrowserQueries.WebFile`, asks about a clicked token with `WebSymbolAt` and lists its
   references with `WebReferences`, all by the hashes the api lists (ADR 0042), with the
   session cookie. Every field it asks filters by the viewer's access (ADR 0013); the page
   itself guards nothing. Its behavior is `Viewer.update`, a pure `(State, Action) →
   (State, List[Effect])`, tested in Node. It shows a file's text with its tokens, the
   addressed line, and for a clicked token its hover, its definitions and its references,
   each a link into the viewer, with the code host's page beside it when there is one.
   Ctrl/Cmd-click goes straight to a single definition.
5. **Signing in comes back.** Someone not signed in is sent to `/login?next=<path>`;
   `/callback` lands on that path afterwards. `next` is kept in a cookie scoped to
   `/callback` for the one login attempt, and only `/admin` and `/view/…` paths are taken
   (`LoginRoutes.safeNext`), so it is no open redirect.
6. **A web client sends people where navigation carries on.** The extension takes
   `hostUrl` when it is on the GHE origin of the page it decorates, and `horizonUrl`
   otherwise: a generated source, a Maven artifact's file, a repository on another host.
   The viewer always links into itself, with the code host beside. Both send
   `WebDefinition` and `WebReferences`, the editor's queries with the two URLs added; the
   editor's own are unchanged (a shipped query is never edited).

## Consequences

- A jump into generated code or a library's jar lands on a page that shows it and keeps
  navigating, from GHE or from anywhere a `horizonUrl` is pasted.
- URL layouts live in one place, the server. A client never builds a code host's URL.
- An extension with this needs an api with the `Web*` queries; against an older api, its
  definition and references say that Horizon has no such query.
- The viewer does not highlight syntax: that needs a grammar per language, and the tokens
  Horizon knows are what navigation needs.
- Anything new that produces a `Location` builds it with `Links.location`, from the
  document's `tracked`, so that it says where it opens.
