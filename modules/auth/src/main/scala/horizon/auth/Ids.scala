package horizon.auth

/** This module's own surrogate ids, following `horizon.db.Ids`'s pattern: each is its own
  * opaque type bound to `Long` rather than fully abstract, for the same reason as there —
  * Skunk's `*:` codec composition is a match type that cannot reduce over a fully abstract
  * type.
  */
opaque type UserId <: Long = Long
object UserId {
  def apply(value: Long): UserId         = value
  extension (id: UserId) def value: Long = id
}

opaque type UploadTokenId <: Long = Long
object UploadTokenId {
  def apply(value: Long): UploadTokenId         = value
  extension (id: UploadTokenId) def value: Long = id
}

/** `session_cipher_key.id`: which data key sealed a box (ADR 0024). An `Int`, unlike the
  * ids above, because it is written into every sealed box and four bytes are plenty for a
  * key that is rotated by hand.
  */
opaque type CipherKeyId <: Int = Int
object CipherKeyId {
  def apply(value: Int): CipherKeyId         = value
  extension (id: CipherKeyId) def value: Int = id
}

/** GHE's own id for an account, a user or an organization: what a repository's `owner.id`
  * and an installation's `account.id` name. Like `horizon.db.GheRepoId`, a rename does not
  * change it, so it is what says two repositories belong to the same organization
  * (ADR 0029). Never stored.
  */
opaque type GheAccountId <: Long = Long
object GheAccountId {
  def apply(value: Long): GheAccountId         = value
  extension (id: GheAccountId) def value: Long = id
}
