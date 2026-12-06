package horizon.browser

import cats.effect.{IO, Resource, SyncIO}
import org.scalajs.dom

/** What the card's and the panel's buttons ask for. */
enum UiAction {
  case GoToDefinition
  case FindReferences
  case LoadMoreReferences
  case ClosePanel
  case OpenOptions
}

/** The status in the corner: whether Horizon answers for this file, and if not why. */
enum Badge {
  case Hidden
  case Loading
  case Ready(tokens: Int, commit: String)

  /** `actionable`: a click opens the options page (to sign in, say). */
  case Note(text: String, actionable: Boolean)
}

final case class CardView(
    displayName: Option[String],
    signature: Option[String],
    documentation: List[String]
)

final case class PanelEntry(group: String, label: String, url: String)

/** Everything the extension draws, in a closed shadow root on a host of its own beside
  * GHE's React root (never inside it): GHE's styles do not reach in, and the extension's
  * do not leak out. GHE's color variables do inherit into the shadow tree, which is how
  * the card follows the page's light or dark theme.
  *
  * Drawing is synchronous DOM work, so every method is a `SyncIO`; what the buttons ask
  * for goes to `onAction`, which the content script turns into an `IO`.
  */
final class Overlay private (
    val host: dom.HTMLElement,
    highlights: dom.HTMLElement,
    card: dom.HTMLElement,
    cardName: dom.HTMLElement,
    cardSignature: dom.HTMLElement,
    cardDocs: dom.HTMLElement,
    cardStatus: dom.HTMLElement,
    panel: dom.HTMLElement,
    panelTitle: dom.HTMLElement,
    panelList: dom.HTMLElement,
    panelMore: dom.HTMLElement,
    badge: dom.HTMLElement
) {
  import Overlay.*

  /** Marks the boxes of the token under the pointer; `link` underlines it as a link, for
    * while Ctrl/Cmd is held.
    */
  def highlight(boxes: List[dom.DOMRect], link: Boolean): SyncIO[Unit] =
    SyncIO {
      highlights.replaceChildren(boxes.map { box =>
        val mark = element("div", if link then "mark link" else "mark")
        mark.style.left = s"${box.left}px"
        mark.style.top = s"${box.top}px"
        mark.style.width = s"${box.width}px"
        mark.style.height = s"${box.height}px"
        mark: dom.Node
      }*)
    }

  def showCard(anchor: dom.DOMRect, view: CardView): SyncIO[Unit] =
    SyncIO {
      setText(cardName, view.displayName)
      setText(cardSignature, view.signature)
      setText(
        cardDocs,
        Option(view.documentation.mkString("\n\n")).filter(_.nonEmpty)
      )
      setText(cardStatus, None)
      card.style.visibility = "hidden"
      card.hiddenIs(false)
      val height = card.getBoundingClientRect().height
      val below  = anchor.bottom + 4 + height <= dom.window.innerHeight
      val top    = if below then anchor.bottom + 4 else (anchor.top - 4 - height).max(4)
      card.style.left = s"${anchor.left.min(dom.window.innerWidth - card.offsetWidth - 8).max(4)}px"
      card.style.top = s"${top}px"
      card.style.visibility = "visible"
    }

  def cardMessage(text: String): SyncIO[Unit] = SyncIO(setText(cardStatus, Some(text)))

  def hideCard: SyncIO[Unit] = SyncIO(card.hiddenIs(true))

  def showPanel(title: String, entries: List[PanelEntry], more: Boolean): SyncIO[Unit] =
    SyncIO {
      panelTitle.textContent = title
      panelList.replaceChildren(groups(entries)*)
      panelMore.hiddenIs(!more)
      panel.hiddenIs(false)
    }

  def hidePanel: SyncIO[Unit] = SyncIO(panel.hiddenIs(true))

  def setBadge(state: Badge): SyncIO[Unit] =
    SyncIO {
      badge.hiddenIs(state == Badge.Hidden)
      state match {
        case Badge.Note(_, true) => badge.classList.add("actionable")
        case _                   => badge.classList.remove("actionable")
      }
      badge.textContent = state match {
        case Badge.Hidden                => ""
        case Badge.Loading               => "Horizon …"
        case Badge.Ready(tokens, commit) => s"Horizon · $tokens tokens @ ${commit.take(7)}"
        case Badge.Note(text, _)         => s"Horizon · $text"
      }
    }

  private def groups(entries: List[PanelEntry]): List[dom.Node] =
    entries
      .foldLeft(List.empty[(String, List[PanelEntry])]) {
        case ((group, inGroup) :: rest, entry) if group == entry.group =>
          (group, entry :: inGroup) :: rest
        case (acc, entry) => (entry.group, List(entry)) :: acc
      }
      .reverse
      .map { case (group, inGroup) =>
        val section = element("section", "group")
        section.append(element("h3", "", group))
        inGroup.reverse.foreach { entry =>
          val link = element("a", "entry", entry.label).asInstanceOf[dom.HTMLAnchorElement]
          link.href = entry.url
          section.append(link)
        }
        section
      }
}

object Overlay {

  /** The overlay, attached for as long as the resource is held. */
  def create(onAction: UiAction => Unit): Resource[IO, Overlay] =
    Resource.make(IO(build(onAction)))(overlay => IO(overlay.host.remove()))

  private def build(onAction: UiAction => Unit): Overlay = {
    val host = dom.document.createElement("horizon-overlay").asInstanceOf[dom.HTMLElement]
    val root = host.attachShadow(new dom.ShadowRootInit { var mode = dom.ShadowRootMode.closed })

    val style = dom.document.createElement("style")
    style.textContent = Css

    val highlights = element("div", "highlights")

    val card          = element("div", "card")
    val cardName      = element("div", "name")
    val cardSignature = element("pre", "signature")
    val cardDocs      = element("div", "docs")
    val cardActions   = element("div", "actions")
    val cardStatus    = element("span", "status")
    cardActions.append(
      button("Go to definition", UiAction.GoToDefinition, onAction),
      button("Find references", UiAction.FindReferences, onAction),
      cardStatus
    )
    card.append(cardName, cardSignature, cardDocs, cardActions)
    card.hiddenIs(true)

    val panel       = element("aside", "panel")
    val panelHeader = element("header", "")
    val panelTitle  = element("h2", "")
    val panelList   = element("div", "list")
    val panelMore   = button("Load more", UiAction.LoadMoreReferences, onAction)
    panelHeader.append(panelTitle, button("✕", UiAction.ClosePanel, onAction))
    panel.append(panelHeader, panelList, panelMore)
    panel.hiddenIs(true)

    val badge = element("div", "badge")
    badge.hiddenIs(true)
    badge.addEventListener(
      "click",
      (_: dom.Event) =>
        if badge.classList.contains("actionable") then onAction(UiAction.OpenOptions)
    )

    List(style, highlights, card, panel, badge).foreach(root.appendChild)
    dom.document.documentElement.append(host)
    new Overlay(
      host,
      highlights,
      card,
      cardName,
      cardSignature,
      cardDocs,
      cardStatus,
      panel,
      panelTitle,
      panelList,
      panelMore,
      badge
    )
  }

  private def element(tag: String, classes: String, text: String = ""): dom.HTMLElement = {
    val node = dom.document.createElement(tag).asInstanceOf[dom.HTMLElement]
    if classes.nonEmpty then node.className = classes
    if text.nonEmpty then node.textContent = text
    node
  }

  private def button(
      label: String,
      action: UiAction,
      onAction: UiAction => Unit
  ): dom.HTMLElement = {
    val node = element("button", "", label)
    node.addEventListener("click", (_: dom.Event) => onAction(action))
    node
  }

  /** Text, never markup: hover text comes from the indexed sources, written by anyone. */
  private def setText(node: dom.HTMLElement, text: Option[String]): Unit = {
    node.textContent = text.getOrElse("")
    node.hiddenIs(text.isEmpty)
  }

  private val Css: String =
    """:host { all: initial; }
      |* { box-sizing: border-box; }
      |[hidden] { display: none !important; }
      |.highlights { position: fixed; inset: 0; pointer-events: none; z-index: 2147483646; }
      |.mark { position: fixed; border-radius: 3px;
      |  background: var(--bgColor-accent-muted, var(--color-accent-subtle, rgba(84, 174, 255, 0.2))); }
      |.mark.link { background: none; border-radius: 0;
      |  border-bottom: 1px solid var(--fgColor-accent, var(--color-accent-fg, #0969da)); }
      |.card, .panel, .badge {
      |  font: 12px/1.5 -apple-system, BlinkMacSystemFont, "Segoe UI", "Noto Sans", Helvetica, Arial, sans-serif;
      |  color: var(--fgColor-default, var(--color-fg-default, #1f2328));
      |  background: var(--overlay-bgColor, var(--bgColor-default, var(--color-canvas-overlay, #ffffff)));
      |  border: 1px solid var(--borderColor-default, var(--color-border-default, #d1d9e0));
      |  z-index: 2147483647; }
      |.card { position: fixed; max-width: 560px; max-height: 320px; overflow: auto; padding: 8px 10px;
      |  border-radius: 6px; box-shadow: var(--shadow-floating-large, 0 8px 24px rgba(66, 74, 83, 0.2)); }
      |.name { font-weight: 600; margin-bottom: 4px; }
      |pre, .entry { font-family: var(--fontStack-monospace, ui-monospace, SFMono-Regular, "SF Mono", Menlo, Consolas, monospace); }
      |pre { margin: 0 0 6px; white-space: pre-wrap; word-break: break-word; }
      |.docs { white-space: pre-wrap; margin-bottom: 6px;
      |  color: var(--fgColor-muted, var(--color-fg-muted, #59636e)); }
      |.actions { display: flex; gap: 6px; align-items: center; }
      |.status { color: var(--fgColor-muted, var(--color-fg-muted, #59636e)); }
      |button { font: inherit; color: inherit; cursor: pointer; padding: 2px 8px; border-radius: 6px;
      |  background: var(--button-default-bgColor-rest, var(--color-btn-bg, #f6f8fa));
      |  border: 1px solid var(--button-default-borderColor-rest, var(--color-btn-border, #d1d9e0)); }
      |button:hover { background: var(--button-default-bgColor-hover, var(--color-btn-hover-bg, #eff2f5)); }
      |.panel { position: fixed; top: 0; right: 0; bottom: 0; width: min(440px, 90vw); overflow: auto;
      |  padding: 0 12px 12px; border-width: 0 0 0 1px; box-shadow: var(--shadow-floating-large, 0 8px 24px rgba(66, 74, 83, 0.2)); }
      |header { position: sticky; top: 0; display: flex; justify-content: space-between; align-items: center;
      |  padding: 10px 0; background: inherit; }
      |h2 { font-size: 14px; margin: 0; }
      |h3 { font-size: 12px; margin: 12px 0 4px; }
      |.entry { display: block; padding: 2px 6px; border-radius: 4px; text-decoration: none; overflow-wrap: anywhere;
      |  color: var(--fgColor-accent, var(--color-accent-fg, #0969da)); }
      |.entry:hover { background: var(--bgColor-muted, var(--color-canvas-subtle, #f6f8fa)); }
      |.list + button { margin-top: 10px; }
      |.badge { position: fixed; right: 12px; bottom: 12px; padding: 2px 10px; border-radius: 12px; opacity: 0.85;
      |  color: var(--fgColor-muted, var(--color-fg-muted, #59636e)); }
      |.badge.actionable { cursor: pointer; color: var(--fgColor-accent, var(--color-accent-fg, #0969da)); }
      |""".stripMargin
}
