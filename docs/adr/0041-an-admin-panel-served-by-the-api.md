# 0041: An admin panel, in Scala.js, served by the api from its own jar

- **Status**: Accepted
- **Related**: [0037](0037-maven-artifacts-indexed-from-what-they-published.md) (what an
  admin approves), [0035](0035-browser-extension-for-ghe-file-views.md) (the other Scala.js
  client), [0010](0010-lsp-server.md) (persisted queries)

## Context

ADR 0037 made an admin's approval the gate on which Maven libraries get indexed, and gave
the admin GraphQL fields for it (`unindexedArtifacts`, `approvedArtifacts`,
`approveArtifact`, `revokeArtifactApproval`, `retryArtifactIndex`) and nothing else. In
practice that meant typing a mutation into GraphiQL for every library, one at a time, with
the list in another tab. On a code base with hundreds of dependencies the list *is* the
work queue, and working through it in GraphiQL is tedious enough that it does not happen.

There were two ways to give it a page:

- **Server-rendered HTML with forms**, from http4s: no script at all, a POST and a
  redirect per change.
- **A Scala.js page sending GraphQL**, like the browser extension: filtering, sorting and
  selecting in the page, many libraries approved with one click.

## Decision

1. **A Scala.js page, `modules/admin-panel`, at `/admin`.** It depends on `api-queries`
   (JS) and on scalajs-dom, cats-effect and circe, the extension's own stack. No UI
   framework. Its behavior is one pure function, `Panel.update(State, Action) → (State,
   List[Effect])`. `View` draws a `State` into the DOM, and `Loop` runs the effects, with
   one fiber folding actions in turn, so the state has a single writer. A search's answer
   is numbered and dropped if a newer search was asked for since.

2. **It is a client of the GraphQL API only, by persisted query** (`AdminQueries`,
   registered by the api like `LspQueries`). It sends the browser's own session cookie to
   the API on the page's origin.
   **The hashes come from the server.** `AdminRoutes` writes `{operationName: hash}` into
   the page, from the same `PersistedQuery.hash` the api registered the queries by, as a
   JSON data block. The browser does not execute a data block, so the CSP has nothing to
   allow. So the page never hashes anything: there is one digest and nothing to drift
   from it, and the page needs no WebCrypto, which a browser offers only to a secure
   context. The extension hashes its own queries, because no page of Horizon's serves it.
   A script that asks for a query its page did not name says to reload. Every one of those fields already refuses anyone but an
   admin (ADR 0037), and that is the only guard: the page holds no data. A query that
   has shipped is never edited, as with every other client's.

3. **It ships inside the api.** The api's `Compile / resourceGenerators` copies the
   panel's `fullLinkJS` output and its static files (`src/main/resources`: `index.html`,
   `admin.css`) into `horizon/admin/` in the api's jar. `AdminRoutes` reads them once at
   startup, and fails startup if they are missing. Nothing else is deployed, and the
   panel's version is always the API's.

4. **`/admin` is shown to an admin only**, as a courtesy: not signed in → `/login`, signed
   in but not in `HORIZON_ADMIN_LOGINS` → 403. Its script and stylesheet are served to
   anyone. The page's CSP allows scripts, styles and requests to its own origin only.

5. **Cross-site requests cannot change anything.** The session cookie is `SameSite=Lax`, so
   a cross-site POST arrives without it. Caliban refuses a mutation sent over GET (its
   default, `allowMutationsOverGetRequests = false`), so a link cannot change anything
   either. Anything new that a cookie session may change must keep both true.

## Consequences

- Approving is a filter, a few ticks and one click. Approving many libraries sends one
  mutation per library, four at a time: a persisted query has fixed text, so it cannot
  alias a variable number of fields.
- The api build now links Scala.js: `api/compile` runs the panel's `fullLinkJS`, and so
  does `nix build .#cli`. `scala.lock.json` locks the panel like any module, so `scn
  lock-sbt` has to run again when its dependencies or sources change.
- A new admin task is a new tab: a field on the API with its admin check, a query in
  `AdminQueries`, and an `Action`/`Effect` pair in `Panel`.
- `nix build` builds `cli` with the dependencies of its `dependsOn` closure, and the api
  reaches the panel through a task, not `dependsOn`. So `derivation.nix` names
  `adminPanel` in `extraModules`, which adds its dependencies to the sandbox's cache. The
  linker that sbt-scalajs resolves at link time is the panel's `scalaJSLinkerModules`,
  which `scala.lock.json` scans as a scan key.
