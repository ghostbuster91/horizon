package horizon.occurrence

/** Aborts a test from a position that needs a value rather than an expectation — a
  * `getOrElse`, or a match branch whose other side produces data.
  *
  * Weaver reports a thrown assertion as a failed test, so this loses nothing except the
  * ability to combine the failure with other expectations, which is not useful when the
  * fixture itself is not what the test assumed.
  */
def unexpected(message: String): Nothing = throw AssertionError(message)
