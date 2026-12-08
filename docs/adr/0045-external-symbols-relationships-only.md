# 0045: An external symbol's relationships are ingested, and nothing else of it

- **Status**: Accepted

## Context

`Index.external_symbols` describes symbols an index references and does not define. The
reader counted and skipped them (scip-notes §2). Two indexers write them:

- scip-java's Scala 3 path, for every referenced symbol no source defines: display name,
  kind, signature, override relationships (zinc: 2,128 entries; sbt: 4,906).
- scip-go, for a dependency's type that implements one of the module's interfaces: the
  type's symbol and the implementation relationship, nothing else (notes §17).

The two halves of an entry are of different kinds. Its **relationships** can be facts only
the referencing build knows. "`bytes.Buffer` implements my `Writer`" is in no index but
the module's: the standard library's never names the interface. Without the edge, find
implementations of the interface misses every implementation that lives in a library.

Its **description** is the referencing build's account of someone else's symbol. The
`symbol` row is shared by every repository, so a description written into it would let
one repository's upload change what everyone sees for another team's symbol.

## Decision

1. **The reader keeps each entry's symbol and relationships** (`ExternalSymbol`), and
   reads nothing else of it. Entries without relationships are counted, not kept.
2. **They are complete once the documents have been read.** SCIP does not say where among
   the documents they come (both indexers write them last), so `ScipIndexSource` hands
   them over as an `IO` that the stream fills.
3. **At most `ExternalSymbols.MaxRelationships` (200,000) relationships are kept**, since
   they are held until the stream ends. An entry past the bound is counted as dropped,
   and ingest records an `external_symbols_dropped` snapshot warning.
4. **Ingest writes the relationships into `symbol_relationship`** for the snapshot, in one
   transaction after every document's and before the snapshot is ready. They are read,
   ACL-filtered and walked as any other edge. A symbol either end names is interned with
   no metadata, so its row gets only the name its own string gives (`fallbackName`), and
   only where it has none.

## Consequences

- Find implementations of a Go interface lists a dependency's type that implements it,
  wherever a snapshot the viewer can read defines that type. `Symbol.implementations`
  answers with locations, so a type nobody has indexed (the Go standard library's,
  always) is an edge with nothing to show.
- scip-go emits the type's entry but not its methods' (notes §17), so find implementations
  of an interface's *method* still misses a dependency's method. That needs scip-go to
  emit them.
- The Scala 3 path's override edges are ingested too: a library's methods overriding its
  own parents, as the consumer's classpath saw them.
- Descriptions stay unread. Showing one, for a symbol nothing indexed defines (the JDK
  for a Scala 3 consumer), needs storage scoped to the snapshot that carried it and an
  API that says where the text came from: a decision of its own.
