import sbt.*

/** Keys `build.sbt` sets that something outside it has to name too: a `.sbt` file sees
  * another's `lazy val`s only when they come in through a plugin's `autoImport`.
  */
object HorizonKeys extends AutoPlugin {

  override def trigger = allRequirements

  object autoImport {

    /** What a Scala.js plugin resolves at task time, outside the project's `update`: the
      * linker (ADR 0041). Read only by `scn lock-sbt`, as a scan key.
      */
    val scalaJSLinkerModules: SettingKey[Seq[ModuleID]] =
      settingKey[Seq[ModuleID]](
        "What sbt-scalajs resolves when it links, for the nix sandbox's lock"
      )
  }
}
