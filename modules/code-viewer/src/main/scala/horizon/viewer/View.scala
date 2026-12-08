package horizon.viewer

import org.scalajs.dom

/** Builds DOM nodes; text is always a text node, never parsed as markup. */
private[viewer] object Html {

  type Child = dom.Node | String

  def el(tag: String, classes: String = "")(children: Child*): dom.HTMLElement = {
    val element = dom.document.createElement(tag).asInstanceOf[dom.HTMLElement]
    if classes.nonEmpty then element.className = classes
    children.foreach {
      case text: String => element.append(dom.document.createTextNode(text))
      case node         => element.append(node.asInstanceOf[dom.Node])
    }
    element
  }

  def link(href: String, classes: String = "")(children: Child*): dom.HTMLAnchorElement = {
    val element = el("a", classes)(children*).asInstanceOf[dom.HTMLAnchorElement]
    element.href = href
    element
  }

  def button(label: String, classes: String = "")(onClick: => Unit): dom.HTMLButtonElement = {
    val element = el("button", classes)(label).asInstanceOf[dom.HTMLButtonElement]
    element.`type` = "button"
    element.addEventListener("click", (_: dom.Event) => onClick)
    element
  }

  def hidden(element: dom.Element, hide: Boolean): Unit =
    if hide then element.setAttribute("hidden", "") else element.removeAttribute("hidden")

  def replace(parent: dom.Element, children: dom.Node*): Unit = {
    parent.textContent = ""
    children.foreach(parent.append(_))
  }
}

/** The page: its fixed parts built once by [[View.mount]], and [[render]] bringing them in
  * line with a [[State]].
  *
  * The file's text is drawn once, when it arrives: a large file is tens of thousands of
  * nodes, and nothing about it changes afterwards. A render after that moves the chosen
  * line's and the selected token's marks, and draws the panel anew.
  */
final class View private (
    title: dom.HTMLElement,
    host: dom.HTMLElement,
    notice: dom.HTMLElement,
    code: dom.HTMLElement,
    panel: dom.HTMLElement,
    dispatch: Action => Unit
) {
  import Html.*

  def render(previous: Option[State], state: State): Unit = {
    if !previous.exists(_.file == state.file) then drawFile(state)
    if !previous.exists(p => p.file == state.file && p.line == state.line) then
      mark("chosen", state.line.flatMap(line => Option(code.querySelector(s"#L${line + 1}"))))
    if !previous.exists(p => p.file == state.file && p.selection == state.selection) then {
      mark("selected", state.selection.flatMap(selection => tokenElement(selection.token)))
      drawPanel(state)
    }
  }

  /** Moves the mark `name` to `element`: one element carries it at a time. */
  private def mark(name: String, element: Option[dom.Element]): Unit = {
    code.querySelectorAll(s".$name").foreach(_.classList.remove(name))
    element.foreach(_.classList.add(name))
  }

  private def tokenElement(token: Token): Option[dom.Element] =
    Option(
      code.querySelector(
        s"""span.tok[data-line="${token.line}"][data-start="${token.start}"]"""
      )
    )

  private def drawFile(state: State): Unit = {
    val address = state.address
    replace(
      title,
      el("span", "repo")(address.repository),
      el("span", "at")(
        " @ " + state.file.toOption.flatten.fold(address.commit.take(12))(file =>
          file.commitSha.take(12) + file.ref.fold("")(ref => s" ($ref)")
        )
      ),
      el("span", "path")(address.path)
    )
    dom.document.title = s"${address.path.split('/').last} · ${address.repository} · Horizon"
    state.file match {
      case Remote.Loading =>
        hidden(host, hide = true)
        say("Loading…", "quiet")
        replace(code)
      case Remote.Failed(message) =>
        hidden(host, hide = true)
        say(message, "problem")
        replace(code)
      case Remote.Loaded(None) =>
        hidden(host, hide = true)
        say(
          s"Horizon has no ${address.path} in ${address.repository} at ${address.commit}, " +
            "or you may not read it.",
          "problem"
        )
        replace(code)
      case Remote.Loaded(Some(file)) =>
        file.hostUrl match {
          case Some(url) =>
            replace(host, link(url)("Open on the code host"))
            hidden(host, hide = false)
          case None => hidden(host, hide = true)
        }
        file.tracked match {
          case Some(false) =>
            say(
              "The build wrote this file: git does not track it at this commit, so only " +
                "Horizon shows it.",
              "quiet"
            )
          case _ => hidden(notice, hide = true)
        }
        drawCode(file)
    }
  }

  private def say(message: String, kind: String): Unit = {
    notice.className = s"notice $kind"
    notice.textContent = message
    hidden(notice, hide = false)
  }

  private def drawCode(file: File): Unit = {
    val tokens = Tokens.byLine(file.occurrences)
    val rows   = Tokens.lines(file.text).zipWithIndex.map { (text, line) =>
      val number = link(s"#L${line + 1}", "num")((line + 1).toString)
      val body   = el("span", "text")(
        Tokens.segments(text, tokens.getOrElse(line, Vector.empty)).map {
          case Left(plain)          => plain
          case Right((token, text)) =>
            val span = el("span", "tok")(text)
            span.setAttribute("data-line", token.line.toString)
            span.setAttribute("data-start", token.start.toString)
            span.setAttribute("data-end", token.end.toString)
            span
        }*
      )
      val row = el("div", "line")(number, body)
      row.id = s"L${line + 1}"
      row
    }
    replace(code, rows*)
  }

  private def drawPanel(state: State): Unit =
    state.selection match {
      case None            => hidden(panel, hide = true)
      case Some(selection) =>
        val close = button("Close", "small")(dispatch(Action.Dismiss))
        replace(
          panel,
          (el("div", "panel-head")(close) +: symbol(selection) ++: references(selection))*
        )
        hidden(panel, hide = false)
    }

  private def symbol(selection: Selection): List[dom.Node] =
    selection.symbol match {
      case Remote.Loading         => List(el("p", "quiet")("Looking it up…"))
      case Remote.Failed(message) => List(el("p", "problem")(message))
      case Remote.Loaded(info)    =>
        val hover = info.hover.toList.flatMap { hover =>
          hover.displayName.map(name => el("h2")(name)).toList ++
            hover.signature.map(signature => el("pre", "signature")(signature)).toList ++
            hover.documentation.map(paragraph => el("p", "doc")(paragraph))
        }
        val definitions =
          if info.definitions.isEmpty then List(el("p", "quiet")("No definition found."))
          else
            List(
              el("h3")("Definition"),
              el("ul", "locations")(info.definitions.map(location)*)
            )
        val find = button("Find references")(dispatch(Action.FindReferences))
        hover ++ definitions ++ Option.when(selection.references.isEmpty)(find).toList
    }

  private def references(selection: Selection): List[dom.Node] =
    selection.references.toList.flatMap { references =>
      val heading = references.totalCount.fold("References")(total =>
        if total == 1 then "1 reference" else s"$total references"
      )
      val more = references.cursor
        .filter(_ => !references.loading)
        .map(_ => button("Load more")(dispatch(Action.MoreReferences)))
      List(el("h3")(heading), el("ul", "locations")(references.nodes.map(location)*)) ++
        Option.when(references.loading)(el("p", "quiet")("Loading…")).toList ++
        references.problem.map(problem => el("p", "problem")(problem)).toList ++
        more.toList
    }

  /** A location opens in this viewer, where navigation goes on, and on its code host too
    * when that has a page for it.
    */
  private def location(location: Location): dom.Node =
    el("li")(
      link(location.horizonUrl)(
        el("span", "repo")(location.repository),
        " ",
        el("span", "path")(location.describe)
      ),
      location.hostUrl.fold[Html.Child]("")(url => link(url, "external")("code host"))
    )
}

object View {

  /** Builds the page's fixed parts in `root`, and hands every click and key to `dispatch`. */
  def mount(root: dom.Element)(dispatch: Action => Unit): View = {
    import Html.*
    val title  = el("h1", "where")()
    val host   = el("nav", "host")()
    val notice = el("p", "notice")()
    val code   = el("div", "code")()
    val panel  = el("aside", "panel")()
    hidden(host, hide = true)
    hidden(notice, hide = true)
    hidden(panel, hide = true)
    code.addEventListener(
      "click",
      (event: dom.MouseEvent) =>
        event.target match {
          case target: dom.Element =>
            Option(target.closest("span.tok")).foreach { token =>
              val jump = event.ctrlKey || event.metaKey
              if jump then event.preventDefault()
              dispatch(
                Action.TokenClicked(
                  Token(
                    token.getAttribute("data-line").toInt,
                    token.getAttribute("data-start").toInt,
                    token.getAttribute("data-end").toInt
                  ),
                  jump
                )
              )
            }
          case _ => ()
        }
    )
    dom.document.addEventListener(
      "keydown",
      (event: dom.KeyboardEvent) => if event.key == "Escape" then dispatch(Action.Dismiss)
    )
    replace(
      root,
      el("header", "bar")(link("/", "home")("Horizon"), title, host),
      notice,
      el("div", "layout")(code, panel)
    )
    new View(title, host, notice, code, panel, dispatch)
  }
}
