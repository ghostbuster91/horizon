# 0035: A browser extension makes GHE's file view navigable

- **Status**: Accepted

## Context

Most code is read in GHE's file view, not in an editor: in a review, from a link in a chat,
on a repository nobody has checked out. GHE's own code navigation stops at the repository
boundary and knows nothing of Horizon's cross-repository join, so the answers ADR 0010 gives
an editor are missing exactly where people read most.

GHE's page is not an API. The file view is a React application: it renders the lines it
needs, lays a transparent textarea over them for selection, and navigates between files
without loading a page. Anything the extension adds among the lines, React may remove or
trip over.

## Decision

### A Scala.js WebExtension, a client of the GraphQL API only

`modules/browser-extension` is a Manifest V3 extension for Chrome and Firefox, written in
Scala.js on cats-effect, circe and scalajs-dom. It has no other runtime library and no UI
framework: the WebExtension API is a hand-declared facade covering only the calls it makes.
Like `lsp`, it depends on no server module.

It is linked into one classic script (`NoModule`), because a content script cannot be an ES
module. The background, the content script and the options page each load that script and
call their own top-level export.

### The extension's queries are persisted queries, shared as text

`modules/api-queries` is built for both platforms. `BrowserQueries` lives there next to
`LspQueries`. It adds `BrowserOccurrences`, every token of a file at one commit, and reuses
the editor's `Definition`, `Hover`, `References` and `Viewer`. The api registers all of them
and checks them against the schema, and the end-to-end suite runs `BrowserOccurrences` by
hash. Once shipped, a query is never edited (ADR 0010).

The hash is each platform's own. On the JVM, `PersistedQuery.hash` stays a companion
extension over `MessageDigest`. The extension hashes with WebCrypto, which answers only
asynchronously. A test pins WebCrypto's digest to the standard one over UTF-8.

### The page is read, never written

`CodeView` reads GHE's code view without modifying it:

- **Which file, at which commit.** The address alone cannot say: a branch's slashes cannot
  be told from the path's, and a branch moves. The code view embeds the commit it rendered
  (`refInfo.currentOid`) and the path in a JSON payload, and `react-app`'s `initial-path`
  says which address that payload describes. After GHE navigates within the page, the
  payload is stale, and the page is fetched again. Answers come only for that exact commit,
  through `snapshot(revision: <sha>)`. A commit with no snapshot of its own gets no answers.
  Lining up an unindexed commit's lines with an indexed ancestor's (`LineMap`, ADR 0010) is
  left for later.
- **Which token.** Each line is an element `#LC{n}` whose text is that line of the file.
  The point under the pointer is hit-tested against the screen boxes of that line's
  tokens, which a DOM `Range` gives from Horizon's UTF-16 offsets (scip-notes §6), the units
  JavaScript strings use. Lines are found among `elementsFromPoint`, falling back to
  searching the rendered lines by height. The page's own elements are never wrapped or
  annotated.
- **What is drawn** is a closed shadow root on a host of the extension's own, beside
  React's root: a highlight over the token, a card with its hover text, a side panel of
  references, and a status badge. GHE's color variables inherit into the shadow tree, so it
  follows the page's theme. Hover text is set as text, never as markup.

Ctrl/Cmd-click on a token goes to its definition: the GHE address of the file at the commit
Horizon indexed it from, so navigation carries on from there, across repositories.

### Credentials stay in the extension

The options page names Horizon and GHE. It asks for host permission for those two origins
only, as optional host permissions, and registers the content script for GHE at run time.
A browser may keep that registration and never act on it (a company-managed Chrome did:
registered, permitted, injectable on request, never injected on load). So the background
also injects the same files into a GHE tab once it has loaded (`tabs.onUpdated`), unless a
probe finds the content script already running there, and `content-start.js` starts it at
most once, whichever way it arrived. Neither needs a permission beyond GHE's host.
It signs in through the device flow `horizon login` uses (ADR 0010) and keeps the `hzs_`
session in extension storage, which no page script can read.

Only the background sends queries. A content script names an operation from
`BrowserQueries`, never query text, and the background refuses a message unless it comes
from the configured GHE origin. Requests carry the bearer and no cookies. With host
permission they need no CORS (`HORIZON_CORS_ALLOWED_ORIGINS` stays unset).

## Consequences

- The DOM contract is the fragile part: `react-app[app-name$='code-view']`, its
  `initial-path`, the embedded payload's `refInfo.currentOid` and `path`, and `#LC{n}`
  lines. All of it lives in `CodeView` and `GitHubPage`. The payload's shape is searched
  for rather than walked, so it can move between GHE versions. The page-free parts are
  tested; hit-testing and drawing need a real GHE page.
- A session that has run out reads as "not indexed", since Horizon then answers as it would
  anyone. On that answer the extension asks `viewer`, and offers to sign in again.
- `scala.lock.json` covers the Scala.js modules too, which needs a `scn` that suffixes a
  cross-versioned dependency with its sbt 2 platform (`scalajs-dom_sjs1_3`). sbt 2's task
  cache does not key the link on `scalaJSLinkerConfig`: after changing it, relink with a
  fresh `Global / localCacheDirectory`.
- The linked script is 2.5 MB (about 400 KB zipped), loaded on every GHE page. Scala.js
  1.21 deprecated Closure, which would shrink it.
