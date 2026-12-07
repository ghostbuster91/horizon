package horizon.api.http

import org.http4s.dsl.Http4sDsl
import org.http4s.headers.`Content-Type`
import org.http4s.{Header, HttpRoutes, MediaType}
import org.typelevel.ci.*
import zio.Task
import zio.interop.catz.*

/** `GET /` — a static landing page. It is what the GHE OAuth app's homepage URL points at,
  * and where `/callback` sends the browser once a login completes, so it must answer
  * without a session and without touching Postgres. It says what Horizon is and links to
  * the routes a person would want next; it holds no data, so there is nothing to filter.
  */
object HomeRoutes {

  private val dsl = Http4sDsl[Task]
  import dsl.*

  /** Inline styles only, nothing fetched: the CSP below forbids everything else. */
  val Page: String =
    """<!doctype html>
      |<html lang="en">
      |<head>
      |<meta charset="utf-8">
      |<meta name="viewport" content="width=device-width, initial-scale=1">
      |<title>Horizon</title>
      |<style>
      |  :root { color-scheme: light dark; }
      |  body { font: 16px/1.5 system-ui, sans-serif; max-width: 40rem; margin: 4rem auto; padding: 0 1.5rem; }
      |  h1 { margin-bottom: 0.25rem; }
      |  p.lede { margin-top: 0; opacity: 0.75; }
      |  code { font-family: ui-monospace, monospace; }
      |  ul { padding-left: 1.25rem; }
      |</style>
      |</head>
      |<body>
      |<h1>Horizon</h1>
      |<p class="lede">Cross-repository code intelligence over SCIP indexes.</p>
      |<p>Go-to-definition, find-references, find-implementations and hover across repository
      |boundaries, for your editor (<code>horizon lsp</code>) and coding agents (<code>horizon mcp</code>).</p>
      |<ul>
      |  <li><a href="/login">Sign in</a> with your GitHub account</li>
      |  <li><a href="/graphiql">GraphiQL</a> — explore the GraphQL API once signed in</li>
      |  <li><a href="/admin">Admin</a> — approve the libraries to index, for Horizon's admins</li>
      |</ul>
      |<p>To use Horizon from an editor or agent, run <code>horizon login</code> in a terminal.</p>
      |</body>
      |</html>
      |""".stripMargin

  private val SecurityPolicy: Header.Raw =
    Header.Raw(
      ci"Content-Security-Policy",
      "default-src 'none'; style-src 'unsafe-inline'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'"
    )

  val routes: HttpRoutes[Task] =
    HttpRoutes.of[Task] { case GET -> Root =>
      Ok(Page, `Content-Type`(MediaType.text.html), SecurityPolicy)
    }
}
