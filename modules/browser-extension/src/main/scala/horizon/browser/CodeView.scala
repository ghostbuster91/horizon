package horizon.browser

import scala.annotation.tailrec

import cats.effect.{IO, SyncIO}
import org.scalajs.dom

/** GHE's code view, read but never written (ADR 0035): the view is React's, which would
  * undo or trip over any node the extension put among the lines. Tokens are found by
  * geometry instead. Each line is an element `#LC{n}` whose text is the file's line `n`
  * (1-based) as it is, highlighted in spans; a transparent textarea lies over all of
  * them, which is why the elements under a point are asked for, not the topmost one.
  */
object CodeView {

  private val LineId = "^LC([0-9]+)$".r

  /** The code view's own account of what it shows, if this is a code view: the address it
    * rendered for (`initial-path`) and its embedded JSON payload.
    */
  def embedded(document: dom.Document): Option[(String, String)] =
    for {
      app     <- Option(document.querySelector("react-app[app-name$='code-view']"))
      initial <- Option(app.getAttribute("initial-path"))
      script  <- Option(app.querySelector("script[data-target='react-app.embeddedData']"))
    } yield (initial, script.textContent)

  /** The file the tab shows, at `pathname`. From the page itself while it describes this
    * address, otherwise from a fresh copy of the page: after GHE's in-page navigation the
    * payload still describes the address the tab first loaded.
    */
  def pageFile(pathname: String): IO[Option[PageFile]] =
    if GitHubPage.blobAddress(pathname).isEmpty then IO.pure(None)
    else
      IO(embedded(dom.document)).flatMap {
        case Some((initial, payload)) if GitHubPage.file(pathname, initial, payload).isDefined =>
          IO.pure(GitHubPage.file(pathname, initial, payload))
        case _ => fetchPage(pathname)
      }

  /** The address is absolute and the cookies are asked for: a Firefox content script does
    * not fetch as the page does, and a private repository's page needs GHE's session.
    */
  private def fetchPage(pathname: String): IO[Option[PageFile]] =
    IO.fromPromise(
      IO(
        dom.fetch(
          s"${dom.window.location.origin}$pathname",
          new dom.RequestInit { credentials = dom.RequestCredentials.include }
        )
      )
    ).flatMap(response => IO.fromPromise(IO(response.text())))
      .map { html =>
        embedded(new dom.DOMParser().parseFromString(html, dom.MIMEType.`text/html`)).flatMap {
          case (initial, payload) => GitHubPage.file(pathname, initial, payload)
        }
      }

  /** The token under a point, with the boxes it occupies on screen. */
  def hit(x: Double, y: Double, index: OccurrenceIndex): SyncIO[Option[(Span, List[dom.DOMRect])]] =
    SyncIO {
      lineAt(x, y).flatMap { case (line, element) =>
        val nodes = textNodes(element)
        val hits  = index
          .onLine(line)
          .map(span => span -> rects(nodes, span))
          .filter((_, boxes) => boxes.exists(contains(_, x, y)))
        OccurrenceIndex.narrowest(hits.map(_._1)).flatMap(span => hits.find(_._1 == span))
      }
    }

  /** Where a token is on screen now, or nothing when its line is not rendered. */
  def boxes(span: Span): SyncIO[List[dom.DOMRect]] =
    SyncIO(
      Option(dom.document.getElementById(s"LC${span.line + 1}"))
        .fold(Nil)(line => rects(textNodes(line), span))
    )

  /** The line under a point: among the elements there, or — should a GHE version take
    * the lines out of hit testing (`pointer-events: none`, the textarea doing the work) —
    * by height among the rendered lines, once the point is over the code at all.
    */
  private def lineAt(x: Double, y: Double): Option[(Int, dom.Element)] = {
    val under = dom.document.asInstanceOf[PointHitTesting].elementsFromPoint(x, y).toList
    under
      .flatMap(element => Option(element.closest("[id^='LC']")))
      .collectFirst(Function.unlift(element => lineNumber(element).map(_ -> element)))
      .orElse(
        Option
          .when(under.exists(_.closest(".react-code-lines, textarea") != null))(())
          .flatMap(_ => lineByHeight(y))
      )
  }

  private def lineByHeight(y: Double): Option[(Int, dom.Element)] = {
    val found = dom.document.querySelectorAll(".react-code-lines [id^='LC']")
    @tailrec
    def search(low: Int, high: Int): Option[dom.Element] =
      if low > high then None
      else {
        val middle = (low + high) >>> 1
        val line   = found(middle).asInstanceOf[dom.Element]
        val box    = line.getBoundingClientRect()
        if y < box.top then search(low, middle - 1)
        else if y > box.bottom then search(middle + 1, high)
        else Some(line)
      }
    search(0, found.length - 1).flatMap(line => lineNumber(line).map(_ -> line))
  }

  private def lineNumber(element: dom.Element): Option[Int] =
    element.id match {
      case LineId(n) => n.toIntOption.map(_ - 1)
      case _         => None
    }

  private def contains(rect: dom.DOMRect, x: Double, y: Double): Boolean =
    x >= rect.left && x <= rect.right && y >= rect.top && y <= rect.bottom

  /** The screen boxes of `[span.start, span.end)` in a line's text. */
  private def rects(nodes: List[(dom.Node, Int)], span: Span): List[dom.DOMRect] =
    (position(nodes, span.start, isEnd = false), position(nodes, span.end, isEnd = true)) match {
      case (Some((startNode, startOffset)), Some((endNode, endOffset))) =>
        val range = dom.document.createRange()
        range.setStart(startNode, startOffset)
        range.setEnd(endNode, endOffset)
        val list = range.getClientRects()
        (0 until list.length).map(list(_)).filter(r => r.width > 0 && r.height > 0).toList
      case _ => Nil
    }

  /** The line's text nodes, each with the offset in the line its text starts at. */
  private def textNodes(line: dom.Element): List[(dom.Node, Int)] = {
    val walker = dom.document.createTreeWalker(line, dom.NodeFilter.SHOW_TEXT, null, false)
    @tailrec
    def collect(acc: List[(dom.Node, Int)], offset: Int): List[(dom.Node, Int)] =
      Option(walker.nextNode()) match {
        case None       => acc.reverse
        case Some(node) => collect((node, offset) :: acc, offset + node.textContent.length)
      }
    collect(Nil, 0)
  }

  /** The text node and offset in it of a character offset in the line. A start belongs to
    * the node it begins, an end to the node it closes.
    */
  private def position(
      nodes: List[(dom.Node, Int)],
      offset: Int,
      isEnd: Boolean
  ): Option[(dom.Node, Int)] =
    nodes.collectFirst {
      case (node, start)
          if offset >= start &&
            (if isEnd then offset <= start + node.textContent.length
             else offset < start + node.textContent.length) =>
        (node, offset - start)
    }
}
