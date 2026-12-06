package horizon.cli

import cats.data.{NonEmptyList, ValidatedNel}
import cats.syntax.all.*
import com.monovore.decline.Opts
import modelcontextprotocol.{Tool, ToolSchema}
import org.http4s.Uri
import smithy4s.Document
import smithy4s.json.Json

/** `horizon mcp <tool> ...`: every MCP tool as a subcommand, so a person (or a script) can
  * make the same call an agent makes and read the same JSON back. The options come from
  * the tool's input schema, the one the agent writes its arguments against, so a tool added
  * to `horizon-tools.smithy` is a command with no change here:
  *
  *   - each member is `--kebab-case-name`; an integer is parsed as one, a boolean is a flag,
  *     an array or untyped member takes JSON;
  *   - a structure's members are flattened under its name (`at` → `--at-repository`,
  *     `--at-line`, ...);
  *   - the required members are positional, in declared order (`symbols_at <repository>
  *     <path> <line>`); a tool with none required takes its first member positionally
  *     instead, optionally (`find_references <symbol>`). Positional only: allowing the flag
  *     as well multiplies the usage lines decline prints by two per member.
  *
  * The arguments are only shaped here, not checked: the tool's own decoder reports what is
  * missing or wrong, as it does to an agent.
  *
  * A tool whose result holds exactly one list (`read_files`'s `files`, `find_files`'s
  * `paths`, ...) also takes `--jsonl`: each element of that list on its own line, as compact
  * JSON, for a script to read line by line.
  */
object McpToolCommands {

  private type Member = (String, Document)

  def opts(tools: List[Tool], url: Opts[Option[Uri]]): Opts[CliCommand] =
    NonEmptyList.fromList(tools.sortBy(_.name)).fold(Opts.never) { all =>
      all
        .map { tool =>
          Opts.subcommand(tool.name, tool.description.getOrElse(tool.name))(
            (url, arguments(tool.inputSchema), jsonl(tool.outputSchema))
              .mapN(CliCommand.McpCall(_, tool.name, _, _))
          )
        }
        .reduceLeft(_.orElse(_))
    }

  private def jsonl(output: Option[ToolSchema]): Opts[Option[String]] =
    listMember(output).fold(Opts(Option.empty[String]))(member =>
      Opts
        .flag(
          "jsonl",
          s"Print each of the result's $member on its own line, as compact JSON, instead of the whole result."
        )
        .orFalse
        .map(Option.when(_)(member))
    )

  /** `--jsonl`'s lines: each element of `output`'s `member`, as compact JSON. */
  def jsonLines(output: Document, member: String): List[String] =
    field(output, member).toList.flatMap {
      case Document.DArray(elements) =>
        elements.toList.map(element => Json.writeDocumentAsBlob(element).toUTF8String)
      case _ => Nil
    }

  /** The output's one array member, or `None` when it has none or several. */
  def listMember(output: Option[ToolSchema]): Option[String] =
    output.toList.flatMap(schema => members(schema.properties)).collect {
      case (name, prop) if typeOf(prop).contains("array") => name
    } match {
      case only :: Nil => Some(only)
      case _           => None
    }

  def arguments(schema: ToolSchema): Opts[Document] = {
    val props                   = members(schema.properties)
    val required                = schema.required.getOrElse(Nil)
    val positional: Set[String] =
      if required.nonEmpty then required.toSet
      else props.headOption.filter((_, p) => scalar(p)).map(_._1).toSet
    props
      .traverse((name, prop) =>
        member(name, prop, prefix = "", positional(name), required.contains(name))
      )
      .map(fields => Document.obj(fields.flatten*))
  }

  private def member(
      name: String,
      prop: Document,
      prefix: String,
      positional: Boolean,
      required: Boolean
  ): Opts[List[Member]] = {
    val flag = prefix + kebab(name)
    val help = describe(prop)
    typeOf(prop) match {
      case Some("object") if field(prop, "properties").isDefined =>
        members(field(prop, "properties"))
          .traverse((child, p) => member(child, p, s"$flag-", positional = false, required = false))
          .map(_.flatten)
          .map(children => if children.isEmpty then Nil else List(name -> Document.obj(children*)))
      case Some("boolean") =>
        Opts
          .flag(flag, help)
          .orFalse
          .map(set => if set then List(name -> Document.fromBoolean(true)) else Nil)
      case kind =>
        val metavar  = kind.getOrElse("json")
        val supplied =
          if positional then Opts.argument[String](kebab(name))
          else Opts.option[String](flag, help, metavar = metavar)
        val value = if required then supplied.map(Some(_)) else supplied.orNone
        value.mapValidated(_.traverse(read(flag, kind, _)).map(_.map(name -> _).toList))
    }
  }

  private def read(
      flag: String,
      kind: Option[String],
      raw: String
  ): ValidatedNel[String, Document] =
    (kind match {
      case Some("string")  => Right(Document.fromString(raw))
      case Some("integer") =>
        raw.toLongOption.map(Document.fromLong).toRight(s"--$flag: expected an integer, got '$raw'")
      case Some("number") =>
        Either
          .catchOnly[NumberFormatException](BigDecimal(raw))
          .bimap(_ => s"--$flag: expected a number, got '$raw'", Document.fromBigDecimal)
      case _ => Json.readDocument(raw).left.map(e => s"--$flag: expected JSON (${e.getMessage})")
    }).toValidatedNel

  private def describe(prop: Document): String = {
    val text    = field(prop, "description").collect { case Document.DString(s) => s }
    val choices = field(prop, "enum").collect { case Document.DArray(values) =>
      values.collect { case Document.DString(s) => s }.mkString("One of: ", ", ", ".")
    }
    val default =
      field(prop, "default").map(d => s"Default: ${Json.writeDocumentAsPrettyString(d)}.")
    List(text, choices, default).flatten.mkString(" ")
  }

  private def scalar(prop: Document): Boolean =
    typeOf(prop).exists(Set("string", "integer", "number"))

  private def typeOf(prop: Document): Option[String] =
    field(prop, "type").collect { case Document.DString(t) => t }

  private def field(doc: Document, name: String): Option[Document] =
    doc match {
      case Document.DObject(fields) => fields.get(name)
      case _                        => None
    }

  private def members(properties: Option[Document]): List[Member] =
    properties.toList.flatMap {
      case Document.DObject(fields) => fields.toList
      case _                        => Nil
    }

  /** `excludeRepository` → `exclude-repository`. */
  def kebab(name: String): String =
    name.flatMap(c => if c.isUpper then s"-${c.toLower}" else c.toString)
}
