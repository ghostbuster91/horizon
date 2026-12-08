package horizon.browser

import scala.concurrent.duration.*
import scala.scalajs.js

import cats.effect.std.{Dispatcher, Supervisor}
import cats.effect.{Deferred, FiberIO, IO, Ref, Resource, SyncIO}
import cats.syntax.all.*
import io.circe.Json
import io.circe.parser.decode
import io.circe.syntax.*
import org.scalajs.dom

import horizon.queries.{BrowserQueries, LspQueries, PersistedQuery}

/** The content script on GHE's pages (ADR 0035): finds the file a page shows, asks Horizon
  * for its tokens once, then answers the pointer: a highlight on the token under it, after
  * a pause a card with its hover text, Ctrl/Cmd-click to its definition, and its references
  * in a side panel.
  *
  * DOM listeners are synchronous and some must decide on the spot (a Ctrl-click on a token
  * is the extension's, so the browser's default is prevented before the listener returns).
  * So the state is a `Ref[SyncIO, _]`, each listener is a `SyncIO` step run to completion,
  * and what it starts that takes time — a query, a delay — is an `IO` handed to a
  * sequential dispatcher, which runs them in the order the events came. Anything slow in
  * there is started under the supervisor, so the next event is not held up behind it.
  */
object Content {

  private val HoverDelay: FiniteDuration = 350.millis
  private val HideDelay: FiniteDuration  = 300.millis
  private val NoteFor: FiniteDuration    = 4.seconds
  private val PollEvery: FiniteDuration  = 400.millis
  private val PageSize: Int              = 50

  enum Page {
    case Off
    case Loading(file: PageFile)
    case Ready(file: PageFile, index: OccurrenceIndex)
  }

  /** Where the references panel left off, for "Load more". */
  final case class Paging(file: PageFile, span: Span, cursor: String, entries: List[PanelEntry])

  final case class State(
      page: Page,
      badge: Badge,
      /** The token under the pointer. */
      hovered: Option[Span],
      /** The token the card shows, which its buttons act on. */
      card: Option[Span],
      /** Ctrl or Cmd held: the hovered token is drawn as a link. */
      modifier: Boolean,
      paging: Option[Paging]
  )

  private val initial: State = State(Page.Off, Badge.Hidden, None, None, false, None)

  type Step = SyncIO[Option[IO[Unit]]]

  val run: IO[Nothing] = program.useForever

  private def program: Resource[IO, Unit] =
    for {
      dispatcher <- Dispatcher.sequential[IO]
      supervisor <- Supervisor[IO]
      state      <- Resource.eval(Ref.in[IO, SyncIO, State](initial))
      pending    <- Resource.eval(Ref[IO].of(Option.empty[FiberIO[Unit]]))
      controller <- Resource.eval(Deferred[IO, Controller])
      overlay    <- Overlay.create(action =>
                   dispatcher.unsafeRunAndForget(controller.get.flatMap(_.act(action)))
                 )
      ready = new Controller(state, overlay, pending, supervisor)
      _    <- Resource.eval(controller.complete(ready))
      _    <- listeners(ready, dispatcher)
      _    <- supervisor.supervise(ready.watchLocation).toResource
    } yield ()

  private def listeners(controller: Controller, dispatcher: Dispatcher[IO]): Resource[IO, Unit] = {
    def on[E <: dom.Event](target: dom.EventTarget, kind: String, capture: Boolean)(
        step: E => Step
    ): Resource[IO, Unit] = {
      val listener: js.Function1[E, Unit] =
        event => step(event).unsafeRunSync().foreach(dispatcher.unsafeRunAndForget)
      Resource.make(IO(target.addEventListener(kind, listener, capture)))(_ =>
        IO(target.removeEventListener(kind, listener, capture))
      )
    }
    List(
      on[dom.MouseEvent](dom.document, "mousemove", capture = false)(controller.pointerMoved),
      on[dom.MouseEvent](dom.window, "click", capture = true)(controller.clicked),
      on[dom.KeyboardEvent](dom.window, "keydown", capture = true)(controller.keyChanged),
      on[dom.KeyboardEvent](dom.window, "keyup", capture = true)(controller.keyChanged),
      on[dom.Event](dom.window, "blur", capture = false)(_ => controller.released),
      on[dom.Event](dom.document, "scroll", capture = true)(_ => controller.scrolled)
    ).sequence_
  }

  private final class Controller(
      state: Ref[SyncIO, State],
      overlay: Overlay,
      pending: Ref[IO, Option[FiberIO[Unit]]],
      supervisor: Supervisor[IO]
  ) {

    private val nothing: Step = SyncIO.pure(None)

    private def get: IO[State]                      = state.get.to[IO]
    private def modify(f: State => State): IO[Unit] = state.update(f).to[IO]
    private def background(io: IO[Unit]): IO[Unit]  = supervisor.supervise(io).void

    /** Replaces whatever the card was about to do (appear, or go) with `next`. */
    private def schedule(next: IO[Unit]): IO[Unit] =
      supervisor
        .supervise(next)
        .flatMap(fiber => pending.getAndSet(Some(fiber)))
        .flatMap(
          _.traverse_(_.cancel)
        )

    private val cancelPending: IO[Unit] = pending.getAndSet(None).flatMap(_.traverse_(_.cancel))

    // --- the pointer ---------------------------------------------------------------

    def pointerMoved(event: dom.MouseEvent): Step =
      // Over the card or the panel: leave everything as it is, and keep the card up.
      if event.target == overlay.host then SyncIO.pure(Some(cancelPending))
      else
        state.get.flatMap { current =>
          current.page match {
            case Page.Ready(_, index) =>
              CodeView.hit(event.clientX, event.clientY, index).flatMap { hit =>
                val token = hit.map(_._1)
                if token == current.hovered then nothing
                else
                  state.update(_.copy(hovered = token)) >>
                    overlay.highlight(hit.fold(Nil)(_._2), current.modifier) >>
                    SyncIO.pure(Some(hoverChanged(current, token)))
              }
            case _ => nothing
          }
        }

    private def hoverChanged(before: State, token: Option[Span]): IO[Unit] =
      token match {
        case Some(span) if before.card.contains(span) => cancelPending
        case Some(span)                               => schedule(IO.sleep(HoverDelay) >> showCard(span))
        case None                                     =>
          schedule(IO.sleep(HideDelay) >> overlay.hideCard.to[IO] >> modify(_.copy(card = None)))
      }

    private def showCard(span: Span): IO[Unit] =
      stillHovered(span).flatMap(_.traverse_ { file =>
        ask(LspQueries.Hover, position(file, span)).flatMap { answer =>
          val (view, note) = dataOf(answer).flatMap(Answers.hover) match {
            case Right(Some(hover)) =>
              (CardView(hover.displayName, hover.signature, hover.documentation), None)
            case Right(None)   => (CardView(None, None, Nil), None)
            case Left(message) => (CardView(None, None, Nil), Some(message))
          }
          stillHovered(span).flatMap(_.traverse_ { _ =>
            CodeView.boxes(span).to[IO].flatMap {
              case anchor :: _ =>
                (overlay.showCard(anchor, view) >> state.update(_.copy(card = Some(span))) >>
                  note.traverse_(overlay.cardMessage)).to[IO]
              case Nil => IO.unit
            }
          })
        }
      })

    /** The page's file, while `span` is still the token under the pointer. */
    private def stillHovered(span: Span): IO[Option[PageFile]] =
      get.map(current =>
        current.page match {
          case Page.Ready(file, _) if current.hovered.contains(span) => Some(file)
          case _                                                     => None
        }
      )

    def clicked(event: dom.MouseEvent): Step =
      if !(event.ctrlKey || event.metaKey) || event.button != 0 || event.target == overlay.host then
        nothing
      else
        state.get.flatMap { current =>
          current.page match {
            case Page.Ready(file, index) =>
              CodeView.hit(event.clientX, event.clientY, index).flatMap {
                case Some((span, _)) =>
                  SyncIO {
                    event.preventDefault()
                    event.stopImmediatePropagation()
                  }.as(Some(background(goToDefinition(file, span))))
                case None => nothing
              }
            case _ => nothing
          }
        }

    // --- the keyboard, focus and scrolling ------------------------------------------

    def keyChanged(event: dom.KeyboardEvent): Step =
      if event.`type` == "keydown" && event.key == "Escape" then SyncIO.pure(Some(dismiss))
      else modifierIs(event.ctrlKey || event.metaKey)

    def released: Step = modifierIs(false)

    private def modifierIs(held: Boolean): Step =
      state.getAndUpdate(_.copy(modifier = held)).flatMap { before =>
        before.hovered
          .filter(_ => before.modifier != held)
          .traverse_(span => CodeView.boxes(span).flatMap(overlay.highlight(_, held)))
          .as(None)
      }

    /** The card and the highlight are placed where the token was: a scroll moves the token,
      * so both go until the pointer moves again.
      */
    def scrolled: Step =
      state.getAndUpdate(_.copy(hovered = None, card = None)).flatMap { before =>
        if before.hovered.isEmpty && before.card.isEmpty then nothing
        else overlay.highlight(Nil, link = false) >> overlay.hideCard.as(Some(cancelPending))
      }

    private val dismiss: IO[Unit] =
      cancelPending >> (overlay.hideCard >> overlay.hidePanel).to[IO] >>
        modify(_.copy(card = None, paging = None))

    // --- what the card and the panel ask for ----------------------------------------

    def act(action: UiAction): IO[Unit] =
      action match {
        case UiAction.GoToDefinition =>
          background(cardTarget.flatMap(_.traverse_(goToDefinition.tupled)))
        case UiAction.FindReferences =>
          background(
            cardTarget.flatMap(_.traverse_((file, span) => references(file, span, None, Nil)))
          )
        case UiAction.LoadMoreReferences =>
          background(
            get.flatMap(
              _.paging.traverse_(at => references(at.file, at.span, Some(at.cursor), at.entries))
            )
          )
        case UiAction.ClosePanel  => overlay.hidePanel.to[IO] >> modify(_.copy(paging = None))
        case UiAction.OpenOptions => background(send(ToBackground.OpenOptions).void)
      }

    private def cardTarget: IO[Option[(PageFile, Span)]] =
      get.map(current =>
        (current.page, current.card) match {
          case (Page.Ready(file, _), Some(span)) => Some((file, span))
          case _                                 => None
        }
      )

    private def goToDefinition(file: PageFile, span: Span): IO[Unit] =
      ask(BrowserQueries.WebDefinition, position(file, span)).flatMap(answer =>
        dataOf(answer).flatMap(Answers.definitions) match {
          case Left(message)      => note(message)
          case Right(Nil)         => note("no definition found")
          case Right(only :: Nil) => IO(dom.window.location.assign(only.url(origin)))
          case Right(many)        =>
            overlay.showPanel("Definitions", many.map(entry), more = false).to[IO]
        }
      )

    private def references(
        file: PageFile,
        span: Span,
        after: Option[String],
        earlier: List[PanelEntry]
    ): IO[Unit] = {
      val variables =
        position(file, span).deepMerge(
          Json.obj("first" -> PageSize.asJson, "after" -> after.asJson)
        )
      ask(BrowserQueries.WebReferences, variables).flatMap(answer =>
        dataOf(answer).flatMap(Answers.references) match {
          case Left(message)      => note(message)
          case Right(None)        => note("no symbol here")
          case Right(Some(found)) =>
            val entries = earlier ++ found.nodes.map(entry)
            val paging  = found.pageInfo.endCursor
              .filter(_ => found.pageInfo.hasNextPage)
              .map(Paging(file, span, _, entries))
            val title =
              if found.totalCount == 1 then "1 reference" else s"${found.totalCount} references"
            modify(_.copy(paging = paging)) >>
              overlay.showPanel(title, entries, more = paging.isDefined).to[IO]
        }
      )
    }

    private def entry(location: Location): PanelEntry =
      PanelEntry(
        s"${location.repoOwner}/${location.repoName}",
        s"${location.path}:${location.range.startLine + 1}",
        location.url(origin)
      )

    /** A message in the open card, and for a while in the badge. */
    private def note(message: String): IO[Unit] =
      overlay.cardMessage(message).to[IO] >>
        overlay.setBadge(Badge.Note(message, actionable = false)).to[IO] >>
        background(
          IO.sleep(NoteFor) >> get.flatMap(current => overlay.setBadge(current.badge).to[IO])
        )

    // --- the page ------------------------------------------------------------------

    /** GHE navigates without loading a page, and a content script sees no event for it in
      * every browser, so the address is polled; a new one drops what the last page had.
      */
    def watchLocation: IO[Unit] = {
      def loop(seen: Option[String], loading: Option[FiberIO[Unit]]): IO[Unit] =
        IO(dom.window.location.pathname).flatMap { now =>
          if seen.contains(now) then IO.sleep(PollEvery) >> loop(seen, loading)
          else
            loading.traverse_(_.cancel) >> dismiss >> overlay.highlight(Nil, link = false).to[IO] >>
              modify(_ => initial) >> supervisor
                .supervise(load(now))
                .flatMap(fiber => IO.sleep(PollEvery) >> loop(Some(now), Some(fiber)))
        }
      loop(None, None)
    }

    private def load(pathname: String): IO[Unit] =
      CodeView
        .pageFile(pathname)
        .flatMap {
          case None       => show(Page.Off, Badge.Hidden)
          case Some(file) =>
            show(Page.Loading(file), Badge.Loading) >>
              ask(BrowserQueries.Occurrences, fileVariables(file)).flatMap {
                case Answer.NotSignedIn     => show(Page.Off, signIn)
                case Answer.Failed(message) =>
                  show(Page.Off, Badge.Note(message, actionable = false))
                case Answer.Data(data) =>
                  Answers.indexing(data) match {
                    case Left(message)                  => show(Page.Off, Badge.Note(message, actionable = false))
                    case Right(Indexing.Indexed(index)) =>
                      show(Page.Ready(file, index), Badge.Ready(index.size, file.commit))
                    case Right(Indexing.FileNotIndexed)   => briefly("this file is not indexed")
                    case Right(Indexing.CommitNotIndexed) =>
                      // A session that has run out reads as "not indexed", since Horizon
                      // then answers as it would anyone: so ask who is asking.
                      ask(LspQueries.Viewer, Json.obj()).flatMap {
                        case Answer.Data(viewer) if Answers.viewer(viewer).isDefined =>
                          briefly("this commit is not indexed")
                        case _ => show(Page.Off, signIn)
                      }
                  }
              }
        }
        .handleErrorWith(error =>
          show(
            Page.Off,
            Badge.Note(s"could not read this page: ${error.getMessage}", actionable = false)
          )
        )

    private val signIn: Badge = Badge.Note("sign in", actionable = true)

    private def show(page: Page, badge: Badge): IO[Unit] =
      modify(_.copy(page = page, badge = badge)) >> overlay.setBadge(badge).to[IO]

    private def briefly(text: String): IO[Unit] =
      show(Page.Off, Badge.Note(text, actionable = false)) >> IO.sleep(NoteFor) >>
        show(Page.Off, Badge.Hidden)
  }

  // --- talking to the background ----------------------------------------------------

  private def origin: String = dom.window.location.origin

  private def fileVariables(file: PageFile): Json =
    Json.obj(
      "owner"    -> file.owner.asJson,
      "name"     -> file.repo.asJson,
      "revision" -> file.commit.asJson,
      "path"     -> file.path.asJson
    )

  private def position(file: PageFile, span: Span): Json =
    fileVariables(file).deepMerge(
      Json.obj("line" -> span.line.asJson, "character" -> span.start.asJson)
    )

  private def ask(query: PersistedQuery, variables: Json): IO[Answer] =
    send(ToBackground.Query(query.operationName, variables))

  private def send(message: ToBackground): IO[Answer] =
    IO.fromPromise(IO(WebExtension.api.runtime.sendMessage(message.asJson.noSpaces)))
      .map(reply =>
        (reply: Any) match {
          case text: String => decode[Answer](text).getOrElse(Answer.Failed("unreadable answer"))
          case _            => Answer.Failed("no answer from the extension")
        }
      )
      .handleError(_ => Answer.Failed("the extension was updated: reload the page"))

  private def dataOf(answer: Answer): Either[String, Json] =
    answer match {
      case Answer.Data(data)      => Right(data)
      case Answer.NotSignedIn     => Left("sign in to Horizon from the extension's options")
      case Answer.Failed(message) => Left(message)
    }
}
