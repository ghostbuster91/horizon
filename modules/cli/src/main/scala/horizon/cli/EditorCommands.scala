package horizon.cli

import scala.concurrent.duration.*

import cats.effect.std.Console
import cats.effect.{ExitCode, IO, Resource}
import cats.syntax.all.*
import io.circe.Json
import io.circe.syntax.*
import modelcontextprotocol.ContentBlock
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.client.Client
import org.http4s.ember.client.EmberClientBuilder
import org.http4s.headers.Authorization
import org.http4s.{AuthScheme, Credentials as HttpCredentials, Method, Request, Uri}
import smithy4s.Document

import horizon.client.{Credentials, GraphQLClient}
import horizon.lsp.{HorizonApi, LspServer}
import horizon.mcp.AgentServer

/** The editor- and agent-facing commands: `horizon login` and `logout` manage the `hzs_`
  * session bearer kept in [[Credentials]] (ADR 0010); `horizon lsp` runs the language
  * server with it and `horizon mcp` the agent's MCP server (ADR 0011). Everything prints to
  * stderr except the protocol of `lsp` and `mcp` on stdout.
  */
object EditorCommands {

  private def client: Resource[IO, Client[IO]] =
    EmberClientBuilder.default[IO].withMaxResponseHeaderSize(64 * 1024).build

  def login(url: Uri): IO[ExitCode] =
    (client, Resource.eval(Credentials.default)).tupled.use { (http, credentials) =>
      for {
        start <- http.expect[Json](Request[IO](Method.POST, url / "auth" / "device" / "start"))
        c      = start.hcursor
        code  <- IO.fromEither(c.get[String]("user_code"))
        uri   <- IO.fromEither(c.get[String]("verification_uri"))
        every <- IO.fromEither(c.get[Long]("interval"))
        ttl   <- IO.fromEither(c.get[Long]("expires_in"))
        hdl   <- IO.fromEither(c.get[String]("handle"))
        _     <- Console[IO].errorln(s"Open $uri and enter the code: $code")
        exit  <- poll(
                  http,
                  url,
                  hdl,
                  clampInterval(every),
                  ttl.max(1L).min(3600L).seconds
                ).flatMap {
                  case Right((token, who)) =>
                    credentials.put(url.renderString, token) *>
                      Console[IO]
                        .errorln(
                          s"Logged in to ${url.renderString} as $who (saved to ${credentials.file})."
                        )
                        .as(ExitCode.Success)
                  case Left(reason) =>
                    Console[IO].errorln(s"Login failed: $reason").as(ExitCode.Error)
                }
      } yield exit
    }

  private def clampInterval(seconds: Long): FiniteDuration =
    seconds.max(1L).min(60L).seconds

  /** RFC 8628's client side: wait `interval` between polls, longer when told to slow down,
    * and give up when the code expires.
    */
  private def poll(
      http: Client[IO],
      url: Uri,
      handle: String,
      interval: FiniteDuration,
      remaining: FiniteDuration
  ): IO[Either[String, (String, String)]] = {
    val wait = interval.max(1.second)
    if remaining <= Duration.Zero then IO.pure(Left("the code expired before it was entered"))
    else
      IO.sleep(wait) *>
        http
          .expect[Json](
            Request[IO](Method.POST, url / "auth" / "device" / "poll")
              .withEntity(Json.obj("handle" -> handle.asJson))
          )
          .flatMap { json =>
            val c = json.hcursor
            c.get[String]("status").getOrElse("failed") match {
              case "pending"   => poll(http, url, handle, wait, remaining - wait)
              case "slow_down" =>
                val next = c
                  .get[Long]("interval")
                  .toOption
                  .fold((wait + 5.seconds).min(60.seconds))(clampInterval)
                poll(http, url, handle, next, remaining - wait)
              case "granted" =>
                IO.fromEither((c.get[String]("token"), c.get[String]("login")).tupled).map(Right(_))
              case "expired" => IO.pure(Left("the code expired before it was entered"))
              case "denied"  => IO.pure(Left("access was denied in the browser"))
              case _         => IO.pure(Left(c.get[String]("error").getOrElse("unknown error")))
            }
          }
  }

  def logout(url: Uri): IO[ExitCode] =
    (client, Resource.eval(Credentials.default)).tupled.use { (http, credentials) =>
      credentials.get(url.renderString).flatMap {
        case None =>
          Console[IO].errorln(s"Not logged in to ${url.renderString}.").as(ExitCode.Success)
        case Some(token) =>
          http
            .status(
              Request[IO](Method.POST, url / "logout")
                .withHeaders(Authorization(HttpCredentials.Token(AuthScheme.Bearer, token)))
            )
            .attempt
            .flatMap { result =>
              credentials.remove(url.renderString) *>
                Console[IO]
                  .errorln(result match {
                    case Right(status) if status.isSuccess =>
                      s"Logged out of ${url.renderString}."
                    case Right(status) =>
                      s"Forgot the session; Horizon answered ${status.code} to the revocation."
                    case Left(failure) =>
                      s"Forgot the local session; could not reach ${url.renderString} to revoke it (${failure.getMessage})."
                  })
                  .as(ExitCode.Success)
            }
      }
    }

  /** Without `--url`, the one Horizon logged in to is used; with none, the server still
    * starts but tells the editor why it answers nothing.
    */
  def lsp(url: Option[Uri]): IO[ExitCode] =
    connect("lsp", url)((http, base, token) =>
      LspServer.run(HorizonApi.instance(http, base, token))
    )

  /** The agent's MCP server (ADR 0011), chosen and authenticated exactly as `lsp` is. */
  def mcp(url: Option[Uri]): IO[ExitCode] =
    connect("mcp", url) { (http, base, token) =>
      AgentServer.run(GraphQLClient.instance(http, base, token), version).as(ExitCode.Success)
    }

  /** One tool call, made as an agent makes it (the working directory's checkout included):
    * the result's JSON on stdout, or the tool's error on stderr with a failing exit. With
    * `jsonl`, each element of that list member instead, one per line.
    */
  def mcpCall(
      url: Option[Uri],
      tool: String,
      arguments: Document,
      jsonl: Option[String]
  ): IO[ExitCode] =
    connect("mcp", url) { (http, base, token) =>
      AgentServer
        .call(GraphQLClient.instance(http, base, token), version, tool, arguments)
        .flatMap { result =>
          val text =
            result.content.collect { case ContentBlock.TextCase(t) => t.text }.mkString("\n")
          val lines = (result.structuredContent, jsonl).mapN(McpToolCommands.jsonLines)
          if result.isError.contains(true) then
            Console[IO].errorln(s"horizon mcp $tool: $text").as(ExitCode.Error)
          else
            lines
              .fold(Console[IO].println(text))(_.traverse_(Console[IO].println))
              .as(ExitCode.Success)
        }
    }

  /** The build's version, from the jar manifest sbt writes; `dev` when run from classes. */
  private def version: String =
    Option(getClass.getPackage).flatMap(p => Option(p.getImplementationVersion)).getOrElse("dev")

  /** The Horizon to talk to and the saved session for it: `--url` when given, otherwise the
    * one Horizon logged in to. Without a session the server answers as anonymous, with
    * public repositories only (ADR 0015), and says so on stderr (stdout is the protocol for both commands).
    */
  private def connect(command: String, url: Option[Uri])(
      serve: (Client[IO], Uri, Option[String]) => IO[ExitCode]
  ): IO[ExitCode] =
    Credentials.default.flatMap(_.all).flatMap { saved =>
      val chosen: Either[String, Uri] = url match {
        case Some(u) => Right(u)
        case None    =>
          saved.keys.toList match {
            case only :: Nil => Uri.fromString(only).left.map(_.details)
            case Nil         => Left("not logged in: run `horizon login --url <horizon>` first")
            case _           => Left("logged in to several Horizons: pass --url or set HORIZON_URL")
          }
      }
      chosen match {
        case Left(reason) => Console[IO].errorln(s"horizon $command: $reason").as(ExitCode.Error)
        case Right(base)  =>
          val token = saved.get(Credentials.normalize(base.renderString))
          Console[IO]
            .errorln(
              s"horizon $command: not logged in to ${base.renderString}; answering as anonymous, public repositories only."
            )
            .whenA(token.isEmpty) *>
            client.use(http => serve(http, base, token))
      }
    }
}
