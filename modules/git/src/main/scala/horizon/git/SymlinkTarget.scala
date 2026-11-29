package horizon.git

/** Where a symlink committed to git points, as a path from the repository root.
  *
  * Git stores a symlink as a blob holding its target, written relative to the link's own
  * directory. Resolving it is path arithmetic rather than a filesystem call, because the
  * mirror is bare: there is no working tree to ask.
  */
private[git] object SymlinkTarget {

  /** `None` for a target outside the repository: an absolute path, or one whose `..`
    * climbs above the root. Those name something on the machine that committed the link,
    * not anything in the commit.
    */
  def resolve(linkPath: String, target: String): Option[String] =
    if (target.startsWith("/")) None
    else
      target
        .split('/')
        .foldLeft(Option(directoryOf(linkPath))) { (resolved, segment) =>
          resolved.flatMap(stack =>
            segment match {
              case "" | "." => Some(stack)
              case ".."     => stack.headOption.map(_ => stack.tail)
              case name     => Some(name :: stack)
            }
          )
        }
        .map(_.reverse.mkString("/"))
        .filter(_.nonEmpty)

  /** The link's parent directories, innermost first — the stack `..` pops. */
  private def directoryOf(linkPath: String): List[String] =
    linkPath.split('/').toList.dropRight(1).reverse
}
