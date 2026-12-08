package horizon.api

import java.time.Instant

import zio.query.ZQuery

/** The leaf and connection types of spec §6's schema that carry no resolution logic of
  * their own — everything with real behaviour (`Symbol`, `Document`, `Snapshot`,
  * `Repository`, the ingest control plane) gets its own file next to the reads it does.
  */
final case class User(login: String)

final case class ToolInfo(name: String, version: String)

final case class Package(name: String, version: String)

/** 0-based lines, 0-based characters, end-exclusive (notes §6, spec §6). */
final case class Range(startLine: Int, startCharacter: Int, endLine: Int, endCharacter: Int)

/** `commitSha`/`ref` are the revision this location was resolved against — carried so a
  * client jumping across repos (e.g. into a dependency's definition) can open the exact
  * commit or release tag the location came from, rather than guessing at the target
  * repo's default branch.
  *
  * Built by [[Links.location]], which fills in where it opens on the web (ADR 0047).
  */
final case class Location(
    repoOwner: String,
    repoName: String,
    path: String,
    range: Range,
    commitSha: String,
    ref: Option[String],
    /** The line's page on the repository's code host. Null when there is none: a file git
      * does not track at the commit (a generated source, ADR 0046), or a repository on no
      * host (a Maven artifact, ADR 0037).
      */
    hostUrl: Option[String],
    /** The line in Horizon's own viewer, which shows every location Horizon has. */
    horizonUrl: String
)

final case class LocationConnection(
    nodes: List[Location],
    pageInfo: PageInfo
)

final case class Hover(
    displayName: Option[String],
    signature: Option[String],
    documentation: List[String]
)

final case class SnapshotWarning(kind: String, detail: String)

final case class Relationship(
    symbol: ZQuery[ViewerContext, Throwable, Symbol],
    isReference: Boolean,
    isImplementation: Boolean,
    isTypeDefinition: Boolean,
    isDefinition: Boolean
)

final case class TreeEntry(path: String, isDirectory: Boolean)

/** One directory's `tree`, under the path it was asked by. */
final case class TreeListing(path: String, entries: List[TreeEntry])

/** Tier-1 postings, grouped (spec §6): cheap, from Postgres, no blob decode. */
final case class FileReferenceGroup(repoOwner: String, repoName: String, path: String, count: Int)

final case class ReferenceConnection(
    totalCount: Int,
    groups: List[FileReferenceGroup],
    nodes: ZQuery[ViewerContext, Throwable, List[Location]],
    pageInfo: PageInfo
)

final case class RepositoryConnection(nodes: List[Repository], pageInfo: PageInfo)

final case class SnapshotConnection(nodes: List[Snapshot], pageInfo: PageInfo)

final case class SymbolConnection(nodes: List[Symbol], pageInfo: PageInfo)

/** One match returned by `searchText` (ADR 0039). `line` and `column` are 0-based, matching
  * Horizon's GraphQL `Range` convention.
  */
final case class TextMatch(
    repoOwner: String,
    repoName: String,
    path: String,
    commitSha: String,
    line: Int,
    column: Int,
    snippet: String
)

final case class TextSearchResult(
    matches: List[TextMatch],
    truncated: Boolean,
    fileCount: Int
)

final case class UnprovidedPackage(
    @caliban.schema.Annotations.GQLName("package") pkg: Package,
    consumerSnapshots: Int,
    consumerRepos: Int
)

final case class UnprovidedPackageConnection(nodes: List[UnprovidedPackage], pageInfo: PageInfo)

/** One version of the package a build resolves, and where the build put it: `scope` is
  * null when the build tool did not say, which is not "only tests use it".
  */
final case class ResolvedVersion(version: String, scope: Option[GqlDependencyScope])

/** A repository whose default branch's build resolves a package at a version asked about
  * (ADR 0036): the snapshot that says so, and which of the asked-about versions its list
  * names. A build of several projects can resolve more than one.
  */
final case class PackageDependent(
    repoOwner: String,
    repoName: String,
    commitSha: String,
    ref: String,
    indexedAt: Option[Instant],
    resolved: List[ResolvedVersion]
)

final case class PackageDependentConnection(
    nodes: List[PackageDependent],
    pageInfo: PageInfo,
    /** Every page's repositories together. */
    repositoryCount: Int,
    /** Repositories you can see whose default branch has no ready snapshot with a
      * dependency list: not known to be unaffected, only not known.
      */
    repositoriesWithoutDependencyList: Int
)

// ---------------------------------------------------------------------------------------
// Field arguments. Caliban represents `field(arg: T): X` as `ArgsCaseClass => X` on the
// parent type, with `ArgBuilder` derived the same way `Schema` is for output types.
// ---------------------------------------------------------------------------------------

final case class RepositoryArgs(owner: String, name: String)

/** `packageDependents`: `name` is `maven/<group>/<artifact>` or `<group>:<artifact>`.
  * `version` asks for one version; `atLeast` (inclusive) and `below` (exclusive) for a
  * range, either end open; none of them for every version. `excludeScopes` leaves out a
  * dependency the build put in one of those scopes, never one it gave no scope.
  */
final case class PackageDependentsArgs(
    name: String,
    version: Option[String],
    atLeast: Option[String],
    below: Option[String],
    excludeScopes: Option[List[GqlDependencyScope]],
    first: Option[Int],
    after: Option[String]
)
final case class RepositoriesArgs(first: Option[Int], after: Option[String], query: Option[String])
final case class SnapshotArgs(revision: Option[String])
final case class SnapshotsArgs(first: Option[Int], after: Option[String])
final case class TreeArgs(path: Option[String])

/** `Snapshot.trees(paths)`: several directories' `tree`s in one statement, `""` for the root,
  * as an editor showing a file in its repository's tree needs every directory above it. At
  * most [[TreesArgs.MaxPaths]], deeper than any real path.
  */
final case class TreesArgs(paths: List[String])

object TreesArgs {
  val MaxPaths: Int = 64
}
final case class FilesArgs(query: String, first: Option[Int])

object FilesArgs {

  /** Shorter than this matches too much of any repository to be worth answering. */
  val MinQueryLength: Int = 2
}
final case class DocumentArgs(path: String)

/** `Snapshot.documents(paths)`: several files of one snapshot in one request, so their
  * texts batch through one `DocumentTextDataSource` round. At most
  * [[DocumentsArgs.MaxPaths]], so a request cannot ask for a whole repository.
  */
final case class DocumentsArgs(paths: List[String])

object DocumentsArgs {
  val MaxPaths: Int = 100
}
final case class OccurrencesArgs(startLine: Option[Int], endLine: Option[Int])
final case class PositionArgs(line: Int, character: Int)

/** `Document.references(line, character)`: a position-based lookup, so unlike
  * [[SymbolReferencesArgs]] both coordinates are required — there is no symbol to fall
  * back to without them, and defaulting a missing position to `(0, 0)` would silently
  * return references for whatever happens to sit at the document's start instead of a
  * client error.
  */
final case class DocumentReferencesArgs(
    line: Int,
    character: Int,
    first: Option[Int],
    after: Option[String],
    scope: Option[GqlReferenceScope],
    excludeRepository: Option[RepositoryRefInput]
)

/** A repository named by `owner`/`name`, as an argument (matched case-insensitively, as
  * `repository(owner, name)` matches).
  */
final case class RepositoryRefInput(owner: String, name: String)

/** `Repository.nearestSnapshot`: commit SHAs in order of preference. A client sends
  * `HEAD`'s first-parent ancestry to find the newest indexed commit its checkout descends
  * from (ADR 0010), so at most [[NearestSnapshotArgs.MaxCommits]] are accepted.
  */
final case class NearestSnapshotArgs(commits: List[String])

object NearestSnapshotArgs {
  val MaxCommits: Int = 256
}

/** `Document.implementations(line, character)`: like [[DocumentReferencesArgs]], a lookup
  * by position for the symbol found there.
  */
final case class DocumentImplementationsArgs(
    line: Int,
    character: Int,
    first: Option[Int],
    after: Option[String],
    excludeRepository: Option[RepositoryRefInput]
)

/** `Symbol.references`: the symbol is already known from how this `Symbol` value was
  * reached, so — unlike [[DocumentReferencesArgs]] — there is no document position to
  * require.
  */
final case class SymbolReferencesArgs(
    first: Option[Int],
    after: Option[String],
    scope: Option[GqlReferenceScope],
    /** Leaves out every reference inside this repository, in counts and paging alike: an
      * editor that already answers for its own repo asks only for the rest (ADR 0010).
      */
    excludeRepository: Option[RepositoryRefInput] = None
)
final case class ImplementationsArgs(
    first: Option[Int],
    after: Option[String],
    /** Leaves out implementations defined in this repository, before paging. */
    excludeRepository: Option[RepositoryRefInput] = None
)
final case class SymbolArgs(text: String)

/** `includeUndefined` also returns symbols no indexed snapshot defines (the JDK's, a
  * third-party library's) when a snapshot the viewer can read references them. Off unless
  * asked for: the editor's shipped query has no use for a hit without a location.
  */
final case class SearchSymbolsArgs(
    query: String,
    first: Option[Int],
    includeUndefined: Option[Boolean] = None
)
final case class SearchTextArgs(
    query: String,
    regex: Option[Boolean] = None,
    caseSensitive: Option[Boolean] = None,
    repository: Option[RepositoryRefInput] = None,
    excludeRepository: Option[RepositoryRefInput] = None,
    path: Option[String] = None,
    first: Option[Int] = None
)
final case class UnprovidedPackagesArgs(first: Option[Int], after: Option[String])
final case class IngestJobArgs(id: String)

/** No `visibility`: the uploader does not say how visible a repository is, GHE does
  * (ADR 0018).
  */
final case class RepoInput(
    org: String,
    name: String,
    defaultBranch: String
)

final case class CreateIndexUploadInput(
    repo: RepoInput,
    commitSha: String,
    ref: String,
    kind: GqlSnapshotKind,
    sizeBytes: Long,
    toolName: String,
    /** A GHE token that can read the repository, for an upload-token upload: GHE is asked
      * with it how visible the repository is, and it is neither stored nor used for
      * anything else. OIDC and human uploads carry their own answer and ignore it.
      */
    gheToken: Option[String] = None,
    /** The build's resolved dependencies (ADR 0036), transitive ones included. Omitted,
      * the snapshot has no list, which is not the same as an empty one.
      */
    dependencies: Option[List[PackageInput]] = None,
    /** The indexed files git does not track at the commit, as the index names them: the
      * build wrote them, so no code host has a page for them (ADR 0046). Omitted, which
      * files are tracked is not known; an empty list says every one is.
      */
    untrackedPaths: Option[List[String]] = None
)

/** A package as `Package` names it: `maven/<group>/<artifact>` and a version. */
final case class PackageInput(
    name: String,
    version: String,
    /** Where the build put it; omitted when the build tool does not say. */
    scope: Option[GqlDependencyScope] = None
)

final case class CreateIndexUploadArgs(input: CreateIndexUploadInput)

/** `isIndexed`: an upload's own description, less its size (ADR 0030). Asked by whoever
  * could upload it, it says whether that upload would find its snapshot already there.
  */
final case class IsIndexedInput(
    repo: RepositoryRefInput,
    commitSha: String,
    ref: String,
    kind: GqlSnapshotKind,
    toolName: String,
    /** As for `createIndexUpload`: an upload token's way for GHE to say which repository
      * this is.
      */
    gheToken: Option[String] = None
)

final case class IsIndexedArgs(input: IsIndexedInput)
final case class FinalizeIndexUploadArgs(uploadId: String)

final case class IndexUpload(uploadId: String, presignedPutUrl: String, expiresAt: Instant)

// ---- Maven artifacts (ADR 0037) ----

/** One version of a library that indexed code uses and no snapshot provides. `detail` says
  * why a `FAILED` or `UNSUPPORTED` one ended.
  */
final case class UnindexedArtifactVersion(
    version: String,
    consumerRepos: Int,
    state: GqlArtifactState,
    detail: Option[String]
)

/** A library with at least one such version. `consumerRepos` is its most used version's. */
final case class UnindexedArtifact(
    groupId: String,
    artifactId: String,
    approved: Boolean,
    approvedBy: Option[String],
    consumerRepos: Int,
    versions: List[UnindexedArtifactVersion]
)

final case class ApprovedArtifact(
    groupId: String,
    artifactId: String,
    approvedBy: String,
    approvedAt: Instant
)

final case class UnindexedArtifactsArgs(query: Option[String], first: Option[Int])
final case class ArtifactArgs(groupId: String, artifactId: String)
final case class ArtifactVersionArgs(groupId: String, artifactId: String, version: String)

/** A job an indexer holds until `leaseExpiresAt`. `claimId` is what it uploads and reports
  * under.
  */
final case class ArtifactIndexClaim(
    claimId: String,
    groupId: String,
    artifactId: String,
    version: String,
    attempt: Int,
    leaseExpiresAt: Instant
)

/** The upload a claimed job makes. Which repository, ref and kind it is for come from the
  * claim, not from the indexer. `commitSha` is the SHA-256 of the version and the jars
  * that were indexed: a published artifact has no commit, and this makes indexing the same
  * version and bytes again replace the same snapshot without two versions colliding.
  */
final case class CreateArtifactIndexUploadInput(
    claimId: String,
    commitSha: String,
    sizeBytes: Long,
    toolName: String
)

final case class CreateArtifactIndexUploadArgs(input: CreateArtifactIndexUploadInput)
final case class FinalizeArtifactIndexUploadArgs(claimId: String)

final case class ArtifactIndexFailureInput(
    claimId: String,
    outcome: GqlArtifactOutcome,
    detail: String
)

final case class FailArtifactIndexArgs(input: ArtifactIndexFailureInput)

/** The ingest job an artifact's upload became. */
final case class ArtifactIndexUploaded(ingestJobId: String)
