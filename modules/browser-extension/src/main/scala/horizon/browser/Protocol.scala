package horizon.browser

import io.circe.{Codec, Json}

/** What a content script asks the background for. Messages cross as JSON text, so both
  * ends go through these codecs rather than through structured-clone objects.
  *
  * A content script names a query by its operation and never sends query text: the
  * background sends only [[horizon.queries.BrowserQueries]], so a GHE page cannot borrow
  * the session for anything else.
  */
enum ToBackground derives Codec.AsObject {
  case Query(operation: String, variables: Json)
  case OpenOptions
}

/** The background's answer to [[ToBackground.Query]]. */
enum Answer derives Codec.AsObject {

  /** GraphQL's `data`, with no `errors`. */
  case Data(data: Json)

  /** No Horizon address or no session yet: the options page has to be visited first. */
  case NotSignedIn
  case Failed(message: String)
}
