# 0042: Web clients take persisted-query hashes from the API

- **Status**: Accepted
- **Related**: [0035](0035-browser-extension-for-ghe-file-views.md) (the extension hashed
  with WebCrypto, superseded here), [0041](0041-an-admin-panel-served-by-the-api.md) (the
  admin panel), [0010](0010-lsp-server.md) (persisted queries)

## Context

A client sends a persisted query by the SHA-256 of its text, and the api answers only the
hashes it registered (`Main.PersistedQueries`). The JVM clients hash with `MessageDigest`.
The two web clients each did it their own way:

- The browser extension hashed every query in the background with WebCrypto, which a
  browser offers only to a secure context.
- The admin panel had the api write the hashes into its page.

There were two digests of the same text, one per platform, kept equal only by a test.
The extension also found out it was newer than its Horizon only when a query failed with
`PersistedQueryNotFound`.

## Decision

1. **`GET /api/persisted-queries`** (`PersistedQueryRoutes`, the path is
   `PersistedQuery.CatalogPath`) answers `{"queries": {"<operationName>": "<sha-256>", …}}`
   for every query the api registered (`Main.RegisteredQueries`). The hashes come from the
   same `PersistedQuery.hash` that keys the store. No operation name may stand for two
   queries.

2. **It needs no credential.** The texts are the clients' own, and the store answers no
   hash but these. Whether a caller may run a query is still its resolver's decision. It is
   `Cache-Control: no-cache`, because a deploy may add queries.

3. **Web clients never hash.** The admin panel asks once when it starts (same origin, no
   cookie). It refuses to start if a query it sends is missing, which means a script from
   another deploy, and says to reload. The extension's background keeps each Horizon's
   list for as long as it lives (`QueryHashes`). It asks again for a query the list lacked,
   once per request, since the Horizon may have been upgraded. If the query is still
   missing, or the endpoint answers 404, it says that Horizon needs upgrading.

4. JVM clients (`horizon lsp`, `horizon mcp`) keep hashing locally. They are built from the
   same `api-queries` as the api and have `MessageDigest`.

## Consequences

- One digest for the web. The extension needs no WebCrypto and no secure context, and the
  admin page no longer has hashes written into it.
- A web client costs one extra request: per page load for the panel, and per background
  lifetime per Horizon for the extension.
- An extension newer than its Horizon reports "needs upgrading" before sending anything.
  A Horizon older than this ADR has no endpoint, so the extension says the same thing then
  too.
- A new web query is still added to its `*Queries` object, and so to
  `Main.RegisteredQueries`. The endpoint then lists it without further work.
