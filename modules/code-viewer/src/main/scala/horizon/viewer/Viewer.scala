package horizon.viewer

/** Something asked of Horizon: on its way, or its answer. */
enum Remote[+A] {
  case Loading
  case Loaded(value: A)
  case Failed(message: String)

  def toOption: Option[A] = this match {
    case Loaded(value) => Some(value)
    case _             => None
  }
}

/** The references of the selected token, as far as they are loaded: pages append. */
final case class References(
    totalCount: Option[Int],
    nodes: List[Location],
    cursor: Option[String],
    loading: Boolean,
    problem: Option[String]
)

object References {
  val loading: References = References(None, Nil, None, loading = true, None)
}

/** The token someone clicked, and what is known of it. */
final case class Selection(
    token: Token,
    symbol: Remote[SymbolInfo],
    references: Option[References]
)

/** The page: which file, whether Horizon has it (`None`: not at that commit), which line
  * the address names, and the selected token.
  */
final case class State(
    address: Address,
    file: Remote[Option[File]],
    line: Option[Int],
    selection: Option[Selection]
)

enum Action {
  case FileLoaded(result: Either[String, Option[File]])

  /** The address's `#L<n>` changed: a line number was clicked, or history moved. */
  case LineChosen(line: Option[Int])

  /** `jump`: go straight to the definition when there is exactly one (Ctrl/Cmd-click). */
  case TokenClicked(token: Token, jump: Boolean)
  case SymbolLoaded(token: Token, result: Either[String, SymbolInfo], jump: Boolean)
  case FindReferences
  case MoreReferences
  case ReferencesLoaded(token: Token, result: Either[String, ReferencesPage])
  case Dismiss
}

enum Effect {
  case LoadFile(address: Address)
  case LoadSymbol(address: Address, token: Token, jump: Boolean)
  case LoadReferences(address: Address, token: Token, after: Option[String])

  /** Leave for another page: a definition elsewhere, in this viewer or not. */
  case Navigate(url: String)

  /** Bring the line into view. */
  case Reveal(line: Int)
}

/** The viewer's whole behavior, without a page: what each action does to the [[State]] and
  * which requests it asks for. [[Loop]] runs the effects; [[View]] draws the state.
  */
object Viewer {

  /** References asked for at once; more come a page at a time. */
  val PageSize: Int = 50

  def initial(address: Address, line: Option[Int]): (State, List[Effect]) =
    (State(address, Remote.Loading, line, None), List(Effect.LoadFile(address)))

  def update(state: State, action: Action): (State, List[Effect]) =
    action match {
      case Action.FileLoaded(Right(file)) =>
        (
          state.copy(file = Remote.Loaded(file)),
          file.flatMap(_ => state.line).map(Effect.Reveal(_)).toList
        )

      case Action.FileLoaded(Left(message)) =>
        (state.copy(file = Remote.Failed(message)), Nil)

      case Action.LineChosen(line) =>
        (state.copy(line = line), line.map(Effect.Reveal(_)).toList)

      case Action.TokenClicked(token, jump) =>
        (
          state.copy(selection = Some(Selection(token, Remote.Loading, None))),
          List(Effect.LoadSymbol(state.address, token, jump))
        )

      case Action.SymbolLoaded(token, result, jump) =>
        selected(state, token) match {
          case None            => (state, Nil)
          case Some(selection) =>
            val symbol = result.fold(Remote.Failed(_), Remote.Loaded(_))
            val go     = result.toOption
              .filter(_ => jump)
              .collect { case SymbolInfo(_, only :: Nil) => Effect.Navigate(only.horizonUrl) }
            (state.copy(selection = Some(selection.copy(symbol = symbol))), go.toList)
        }

      case Action.FindReferences =>
        state.selection match {
          case Some(selection) if !selection.references.exists(_.loading) =>
            (
              state.copy(selection = Some(selection.copy(references = Some(References.loading)))),
              List(Effect.LoadReferences(state.address, selection.token, None))
            )
          case _ => (state, Nil)
        }

      case Action.MoreReferences =>
        state.selection.flatMap(selection =>
          selection.references.collect {
            case references @ References(_, _, Some(cursor), false, _) =>
              (selection, references, cursor)
          }
        ) match {
          case Some((selection, references, cursor)) =>
            val loading = references.copy(loading = true, problem = None)
            (
              state.copy(selection = Some(selection.copy(references = Some(loading)))),
              List(Effect.LoadReferences(state.address, selection.token, Some(cursor)))
            )
          case None => (state, Nil)
        }

      case Action.ReferencesLoaded(token, result) =>
        selected(state, token).flatMap(selection =>
          selection.references.map(selection -> _)
        ) match {
          case None                          => (state, Nil)
          case Some((selection, references)) =>
            val next = result match {
              case Right(page) =>
                References(
                  Some(page.totalCount),
                  references.nodes ++ page.nodes,
                  page.endCursor,
                  loading = false,
                  None
                )
              case Left(message) => references.copy(loading = false, problem = Some(message))
            }
            (state.copy(selection = Some(selection.copy(references = Some(next)))), Nil)
        }

      case Action.Dismiss =>
        (state.copy(selection = None), Nil)
    }

  /** The selection, if it is still of `token`: an answer for a token since left is dropped. */
  private def selected(state: State, token: Token): Option[Selection] =
    state.selection.filter(_.token == token)
}
