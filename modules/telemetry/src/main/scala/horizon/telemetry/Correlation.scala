package horizon.telemetry

/** How a request is named in every line it logs (ADR 0032).
  *
  * A caller's own `X-Request-Id` is kept, so a proxy's or CI step's id finds Horizon's
  * lines, but only one that is short and plain: it is written into every line, and a
  * newline or a megabyte in it would be the caller writing Horizon's log. Anything else is
  * replaced by a fresh one. A W3C `traceparent` is otel4s's to read (`Tracer.joinOrRoot`):
  * the request's span joins the caller's trace, and its ids are logged beside this one.
  */
object Correlation {

  val RequestIdHeader: String = "X-Request-Id"

  /** MDC keys, shared by every role so a log query names the same field everywhere. */
  object Fields {
    val RequestId: String  = "request_id"
    val TraceId: String    = "trace_id"
    val SpanId: String     = "span_id"
    val TraceFlags: String = "trace_flags"
    val JobId: String      = "job_id"
    val UploadId: String   = "upload_id"
    val Repo: String       = "repo"
    val Commit: String     = "commit"
    val Attempt: String    = "attempt"
    val Worker: String     = "worker"

    /** The artifact indexer's lease on a job (ADR 0037), new with every attempt. */
    val ClaimId: String = "claim_id"

    /** A Maven artifact's `group:artifact:version`. */
    val Artifact: String = "artifact"
  }

  private val AcceptedRequestId = "[A-Za-z0-9._:-]{1,128}".r

  /** `incoming`, when it is one Horizon will write into its log. */
  def accepted(incoming: Option[String]): Option[String] =
    incoming.filter(AcceptedRequestId.matches)
}
