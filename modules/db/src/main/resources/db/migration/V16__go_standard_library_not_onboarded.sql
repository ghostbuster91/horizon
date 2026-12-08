-- ADR 0044: the Go standard library joins the JDK outside the onboarding queue.
--
-- scip-go names it `github.com/golang/go/src`, at the version of the consumer's `go`
-- directive (`go1.15`), so every Go repository consumes it, under as many versions as
-- there are `go` directives. Like the JDK it is unprovided by construction: it is not a
-- repository of the instance, and nothing indexes it, so it would sit at the top of a
-- queue that exists to be acted on. `PackageResolver`'s query keeps the same two names.
CREATE OR REPLACE VIEW unprovided_package AS
SELECT p.id                                AS package_id,
       p.name,
       p.version,
       count(DISTINCT consumer.id)         AS consumer_snapshots,
       count(DISTINCT consumer.repo_id)    AS consumer_repos
  FROM package p
  JOIN package_consumed_by pc ON pc.package_id = p.id
  JOIN snapshot consumer     ON consumer.id = pc.snapshot_id AND consumer.status = 'ready'
 WHERE p.name NOT IN ('jdk', 'github.com/golang/go/src')
   AND NOT EXISTS (
       SELECT 1
         FROM package_provided_by pp
         JOIN snapshot provider ON provider.id = pp.snapshot_id AND provider.status = 'ready'
        WHERE pp.package_id = p.id
   )
 GROUP BY p.id, p.name, p.version;
