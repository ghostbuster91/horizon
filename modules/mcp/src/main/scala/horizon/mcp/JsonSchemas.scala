package horizon.mcp

import scala.collection.immutable.ListMap

import cats.syntax.all.*
import modelcontextprotocol.ToolSchema
import smithy.api.{Default, Documentation, JsonName}
import smithy4s.schema.*
import smithy4s.{Bijection, Document, Hints, Lazy, Refinement, ShapeId}

/** The JSON Schema of a smithy4s schema, as MCP's `inputSchema`/`outputSchema` carry it —
  * the schema the model writes its tool arguments against, so the parts it reads are kept:
  * documentation becomes `description`, `@default` becomes `default`, and members appear
  * in the order the model declares them.
  *
  * Shapes with no faithful JSON Schema here (unions, recursive shapes) are an error at
  * startup, when the tools are compiled, rather than a schema the arguments then fail to
  * decode against.
  */
object JsonSchemas {

  /** A JSON Schema object, as its fields in order: keeping it a list until the end is what
    * lets a member add its `description` and `default` next to its type.
    */
  type Fields = Vector[(String, Document)]

  /** A tool's input or output: MCP requires both to be JSON objects. */
  def toolSchema[A](schema: Schema[A]): Either[String, ToolSchema] =
    schema.compile(Visitor).flatMap { fields =>
      val asMap = fields.toMap
      Either.cond(
        asMap.get("type").contains(Document.fromString("object")),
        ToolSchema(
          properties = asMap.get("properties"),
          required = asMap.get("required").collect { case Document.DArray(names) =>
            names.toList.collect { case Document.DString(name) => name }
          }
        ),
        s"${schema.shapeId.show} is not a structure, but tool inputs and outputs must be objects"
      )
    }

  /** A documentation comment as one paragraph per blank-line-separated block: Smithy keeps
    * the source's line wrapping, which is noise to a model reading it.
    */
  def unwrap(text: String): String =
    text.split("\n\\s*\n").map(_.linesIterator.map(_.trim).mkString(" ")).mkString("\n\n").trim

  def describe(hints: Hints): Option[String] = hints.get(Documentation).map(d => unwrap(d.value))

  private def typed(name: String, more: (String, Document)*): Fields =
    ("type" -> Document.fromString(name)) +: more.toVector

  /** A `ListMap`, not `Document.obj`: that builds a plain `Map`, which past four entries no
    * longer keeps the order the members were declared in.
    */
  private def obj(fields: Fields): Document = Document.DObject(ListMap.from(fields))

  private type Out[A] = Either[String, Fields]

  private object Visitor extends SchemaVisitor[Out] {

    def primitive[P](shapeId: ShapeId, hints: Hints, tag: Primitive[P]): Out[P] =
      Right(tag match {
        case Primitive.PString | Primitive.PUUID              => typed("string")
        case Primitive.PBlob                                  => typed("string", "contentEncoding" -> Document.fromString("base64"))
        case Primitive.PTimestamp | Primitive.POffsetDateTime =>
          typed("string", "format" -> Document.fromString("date-time"))
        case Primitive.PLocalDate => typed("string", "format" -> Document.fromString("date"))
        case Primitive.PLocalTime => typed("string", "format" -> Document.fromString("time"))
        case Primitive.PDuration  => typed("string", "format" -> Document.fromString("duration"))
        case Primitive.PBoolean   => typed("boolean")
        case Primitive.PByte | Primitive.PShort | Primitive.PInt | Primitive.PLong |
            Primitive.PBigInt =>
          typed("integer")
        case Primitive.PFloat | Primitive.PDouble | Primitive.PBigDecimal => typed("number")
        // Any JSON value: the empty schema.
        case Primitive.PDocument => Vector.empty
      })

    def collection[C[_], A](
        shapeId: ShapeId,
        hints: Hints,
        tag: CollectionTag[C],
        member: Schema[A]
    ): Out[C[A]] =
      member.compile(this).map(items => typed("array", "items" -> obj(items)))

    def map[C[_, _], K, V](
        shapeId: ShapeId,
        hints: Hints,
        tag: MapTag[C],
        key: Schema[K],
        value: Schema[V]
    ): Out[C[K, V]] =
      value.compile(this).map(values => typed("object", "additionalProperties" -> obj(values)))

    def enumeration[E](
        shapeId: ShapeId,
        hints: Hints,
        tag: EnumTag[E],
        values: List[EnumValue[E]]
    ): Out[E] =
      Right(tag match {
        // An open enum (`unknown` defined) accepts values beyond the listed ones, so
        // listing them would forbid what the decoder allows.
        case EnumTag.StringEnum(_, Some(_)) => typed("string")
        case EnumTag.IntEnum(_, Some(_))    => typed("integer")
        case EnumTag.StringEnum(_, None)    =>
          typed(
            "string",
            "enum" -> Document.array(values.map(v => Document.fromString(v.stringValue)))
          )
        case EnumTag.IntEnum(_, None) =>
          typed("integer", "enum" -> Document.array(values.map(v => Document.fromInt(v.intValue))))
      })

    def struct[S](
        shapeId: ShapeId,
        hints: Hints,
        fields: Vector[Field[S, ?]],
        make: IndexedSeq[Any] => S
    ): Out[S] =
      fields.traverse(property).map { properties =>
        val required = fields.filter(f => f.isRequired && !f.hasDefaultValue).map(jsonName)
        typed(
          "object",
          "properties" -> obj(properties),
          "required"   -> Document.array(required.map(Document.fromString))
        )
      }

    private def property[S, A](field: Field[S, A]): Either[String, (String, Document)] =
      field.schema.compile(this).map { schema =>
        val description = describe(field.memberHints).orElse(describe(field.schema.hints))
        val default     = field.memberHints.get(Default).map(_.value)
        jsonName(field) -> obj(
          schema ++ description.map("description" -> Document.fromString(_)) ++
            default.map("default" -> _)
        )
      }

    private def jsonName(field: Field[?, ?]): String =
      field.memberHints.get(JsonName).fold(field.label)(_.value)

    def union[U](
        shapeId: ShapeId,
        hints: Hints,
        alternatives: Vector[Alt[U, ?]],
        dispatch: Alt.Dispatcher[U]
    ): Out[U] =
      Left(s"${shapeId.show} is a union, which tool schemas do not support")

    def biject[A, B](schema: Schema[A], bijection: Bijection[A, B]): Out[B] = schema.compile(this)

    def refine[A, B](schema: Schema[A], refinement: Refinement[A, B]): Out[B] =
      schema.compile(this)

    // A missing optional member is expressed by `required`, on the struct.
    def option[C[_], A](tag: OptionalTag[C], schema: Schema[A]): Out[C[A]] =
      schema.compile(this)

    def lazily[A](suspend: Lazy[Schema[A]]): Out[A] =
      Left(s"${suspend.value.shapeId.show} is recursive, which tool schemas do not support")
  }
}
