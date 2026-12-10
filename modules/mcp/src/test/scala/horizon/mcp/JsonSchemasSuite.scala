package horizon.mcp

import smithy4s.Document
import weaver.FunSuite

import horizon.mcp.tools.{FindReferencesInput, FindReferencesOutput, HorizonTools, SymbolsAtInput}

object JsonSchemasSuite extends FunSuite {

  private def field(doc: Option[Document], name: String): Option[Document] =
    doc.collect { case Document.DObject(fields) => fields.get(name) }.flatten

  test("an input schema keeps member order, requires only what has no default, and documents") {
    val schema    = JsonSchemas.toolSchema(FindReferencesInput.schema).toOption.get
    val props     = schema.properties.collect { case Document.DObject(fields) => fields }.get
    val limit     = props.get("limit")
    val symbolsAt = JsonSchemas.toolSchema(SymbolsAtInput.schema).toOption.get
    expect.same(List("symbol", "in", "at", "excludeRepository", "limit"), props.keys.toList) and
      expect.same(Some(Nil), schema.required) and
      expect.same(Some(List("repository", "path", "line")), symbolsAt.required) and
      expect.same(Some(Document.fromString("integer")), field(limit, "type")) and
      expect.same(Some(Document.fromLong(100L)), field(limit, "default")) and
      expect.same(
        Some(
          Document.fromString(
            "Leave out references inside this repository (`owner/name`), e.g. the one you are working in, whose references you can search locally."
          )
        ),
        field(props.get("excludeRepository"), "description")
      )
  }

  test("an output schema describes nested lists of structures") {
    val schema    = JsonSchemas.toolSchema(FindReferencesOutput.schema).toOption.get
    val locations =
      schema.properties.collect { case Document.DObject(fields) => fields("locations") }
    val item = field(locations, "items")
    expect.same(Some(Document.fromString("array")), field(locations, "type")) and
      expect.same(Some(Document.fromString("object")), field(item, "type")) and
      expect(field(field(item, "properties"), "endColumn").isDefined)
  }

  test("more members than a small Map holds still come out in declared order") {
    val schema = JsonSchemas.toolSchema(horizon.mcp.tools.Location.schema).toOption.get
    val names  = schema.properties.collect { case Document.DObject(fields) => fields.keys.toList }
    expect.same(
      Some(List("repository", "path", "commit", "line", "column", "endLine", "endColumn")),
      names
    )
  }

  test("documentation is unwrapped into paragraphs") {
    expect.same("one two\n\nthree", JsonSchemas.unwrap("one\n  two\n\nthree\n"))
  }

  test("every Horizon tool compiles, under its declared name") {
    val server = McpServer.instance(
      AgentTools.instance(StubGraphQL.none, None),
      ServerInfo("horizon", "test", None)
    )(using HorizonTools)
    expect(server.isRight, server.left.toOption.getOrElse(""))
  }
}
