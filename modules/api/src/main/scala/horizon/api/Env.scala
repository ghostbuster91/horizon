package horizon.api

import zio.query.DataSource

import horizon.api.datasources.{
  DefinitionRequest,
  DocumentBlobRequest,
  DocumentMetaRequest,
  DocumentTextRequest,
  SymbolDefinitionsRequest,
  SymbolImplementationsRequest,
  SymbolMetaRequest,
  SymbolReferencesRequest,
  SymbolRelationshipsRequest
}

/** Everything a resolver closes over that does not vary per request: [[AppResources]]
  * plus the `ZQuery` `DataSource`s built once from its pool. Threaded as a plain
  * constructor argument, not as Caliban's `R` environment — `R` carries exactly
  * [[ViewerContext]], the one thing that *does* vary per request (see `ViewerContext`'s
  * own scaladoc for why that split is drawn there).
  */
final case class Env(
    resources: AppResources,
    symbolMetaDataSource: DataSource[Any, SymbolMetaRequest],
    definitionDataSource: DataSource[Any, DefinitionRequest],
    documentMetaDataSource: DataSource[Any, DocumentMetaRequest],
    documentTextDataSource: DataSource[Any, DocumentTextRequest],
    documentBlobDataSource: DataSource[Any, DocumentBlobRequest],
    symbolDefinitionsDataSource: DataSource[Any, SymbolDefinitionsRequest],
    symbolRelationshipsDataSource: DataSource[Any, SymbolRelationshipsRequest],
    symbolReferencesDataSource: DataSource[Any, SymbolReferencesRequest],
    symbolImplementationsDataSource: DataSource[Any, SymbolImplementationsRequest]
)

object Env {
  def live(resources: AppResources): Env = {
    given cats.effect.std.Dispatcher[cats.effect.IO] = resources.dispatcher
    Env(
      resources,
      horizon.api.datasources.SymbolMetaDataSource.live(resources.pool),
      horizon.api.datasources.DefinitionDataSource.live(resources.pool),
      horizon.api.datasources.DocumentMetaDataSource.live(resources.pool),
      horizon.api.datasources.DocumentTextDataSource.live(resources.objects),
      horizon.api.datasources.DocumentBlobDataSource.live(resources.objects),
      horizon.api.datasources.SymbolDefinitionsDataSource.live(resources.pool),
      horizon.api.datasources.SymbolRelationshipsDataSource.live(resources.pool),
      horizon.api.datasources.SymbolReferencesDataSource.live(resources.pool),
      horizon.api.datasources.SymbolImplementationsDataSource.live(resources.pool)
    )
  }
}
