package horizon.api

import caliban.schema.ArgBuilder.auto.*
import caliban.schema.Schema
import caliban.schema.Schema.auto.*

/** Named `given` instances for every object type in spec §6's schema, rather than relying
  * solely on Caliban's automatic nested derivation.
  *
  * Top-level in the package, not nested in an object — a `given` only joins ordinary
  * implicit search automatically when it is directly visible that way; one tucked inside
  * `object GivenSchemas { given ... }` needs an explicit import nothing in this module
  * ever writes, so it would sit here compiling cleanly and simply never be found.
  *
  * Two distinct reasons these exist, both solved the same way — naming the instance, which
  * compiles to a stable reference a recursive or parallel derivation can point at instead
  * of triggering a second, independent round of anonymous derivation:
  *
  *   - `Symbol` and `Relationship` refer to each other (`Relationship.symbol: ZQuery[...,
  *     Symbol]`, `Symbol.relationships: ZQuery[..., List[Relationship]]`) — a genuine
  *     cycle in the GraphQL type graph, which anonymous nested derivation cannot "tie the
  *     knot" on.
  *   - Every other type here is reachable from the root through more than one shape of
  *     path — once as a plain nested field, and again somewhere else as the payload of a
  *     `ZQuery`-wrapped field. In this codebase's Caliban/Scala 3 combination, deriving the
  *     *same* type twice that way, independently, produces two instances the compiler
  *     cannot reconcile at the type that embeds both reachability paths (surfacing as
  *     "method genAuto ... does not match type Schema[R0, Repository]," reported against
  *     whichever outer type happened to be elaborated first — not against the actual
  *     diamond). A named `given` is resolved once and shared, so there is only ever one
  *     instance to find. Verified empirically against a minimal reproduction before
  *     settling on "give every object type one" rather than hunting down each diamond by
  *     hand: `Range`, reachable as a plain `Occurrence.range` and again inside
  *     `Location` behind `Symbol.definition`'s `ZQuery`, was enough on its own to reproduce
  *     this with nothing else in the schema.
  */
given userSchema: Schema[ViewerContext, User]                                               = Schema.gen
given toolInfoSchema: Schema[ViewerContext, ToolInfo]                                       = Schema.gen
given packageSchema: Schema[ViewerContext, Package]                                         = Schema.gen
given rangeSchema: Schema[ViewerContext, Range]                                             = Schema.gen
given locationSchema: Schema[ViewerContext, Location]                                       = Schema.gen
given locationConnectionSchema: Schema[ViewerContext, LocationConnection]                   = Schema.gen
given hoverSchema: Schema[ViewerContext, Hover]                                             = Schema.gen
given snapshotWarningSchema: Schema[ViewerContext, SnapshotWarning]                         = Schema.gen
given relationshipSchema: Schema[ViewerContext, Relationship]                               = Schema.gen
given treeEntrySchema: Schema[ViewerContext, TreeEntry]                                     = Schema.gen
given treeListingSchema: Schema[ViewerContext, TreeListing]                                 = Schema.gen
given fileReferenceGroupSchema: Schema[ViewerContext, FileReferenceGroup]                   = Schema.gen
given referenceConnectionSchema: Schema[ViewerContext, ReferenceConnection]                 = Schema.gen
given repositoryConnectionSchema: Schema[ViewerContext, RepositoryConnection]               = Schema.gen
given snapshotConnectionSchema: Schema[ViewerContext, SnapshotConnection]                   = Schema.gen
given symbolConnectionSchema: Schema[ViewerContext, SymbolConnection]                       = Schema.gen
given unprovidedPackageSchema: Schema[ViewerContext, UnprovidedPackage]                     = Schema.gen
given unprovidedPackageConnectionSchema: Schema[ViewerContext, UnprovidedPackageConnection] =
  Schema.gen
given resolvedVersionSchema: Schema[ViewerContext, ResolvedVersion]                       = Schema.gen
given packageDependentSchema: Schema[ViewerContext, PackageDependent]                     = Schema.gen
given packageDependentConnectionSchema: Schema[ViewerContext, PackageDependentConnection] =
  Schema.gen
given pageInfoSchema: Schema[ViewerContext, PageInfo]                                 = Schema.gen
given packageInputSchema: Schema[ViewerContext, PackageInput]                         = Schema.gen
given packageAliasInputSchema: Schema[ViewerContext, PackageAliasInput]               = Schema.gen
given repoInputSchema: Schema[ViewerContext, RepoInput]                               = Schema.gen
given repositoryRefInputSchema: Schema[ViewerContext, RepositoryRefInput]             = Schema.gen
given createIndexUploadInputSchema: Schema[ViewerContext, CreateIndexUploadInput]     = Schema.gen
given isIndexedInputSchema: Schema[ViewerContext, IsIndexedInput]                     = Schema.gen
given publishedPackageInputSchema: Schema[ViewerContext, PublishedPackageInput]       = Schema.gen
given markReleaseInputSchema: Schema[ViewerContext, MarkReleaseInput]                 = Schema.gen
given indexUploadSchema: Schema[ViewerContext, IndexUpload]                           = Schema.gen
given symbolSchema: Schema[ViewerContext, Symbol]                                     = Schema.gen
given documentSchema: Schema[ViewerContext, Document]                                 = Schema.gen
given occurrenceSchema: Schema[ViewerContext, Occurrence]                             = Schema.gen
given snapshotSchema: Schema[ViewerContext, Snapshot]                                 = Schema.gen
given repositorySchema: Schema[ViewerContext, Repository]                             = Schema.gen
given ingestJobSchema: Schema[ViewerContext, IngestJob]                               = Schema.gen
given unindexedArtifactVersionSchema: Schema[ViewerContext, UnindexedArtifactVersion] =
  Schema.gen
given unindexedArtifactSchema: Schema[ViewerContext, UnindexedArtifact]                     = Schema.gen
given approvedArtifactSchema: Schema[ViewerContext, ApprovedArtifact]                       = Schema.gen
given artifactIndexClaimSchema: Schema[ViewerContext, ArtifactIndexClaim]                   = Schema.gen
given unexpandedArtifactSchema: Schema[ViewerContext, UnexpandedArtifact]                   = Schema.gen
given expandArtifactApprovalInputSchema: Schema[ViewerContext, ExpandArtifactApprovalInput] =
  Schema.gen
given artifactIndexUploadedSchema: Schema[ViewerContext, ArtifactIndexUploaded]                   = Schema.gen
given createArtifactIndexUploadInputSchema: Schema[ViewerContext, CreateArtifactIndexUploadInput] =
  Schema.gen
given artifactIndexFailureInputSchema: Schema[ViewerContext, ArtifactIndexFailureInput] =
  Schema.gen
