-- ADR 0052: approving an artifact approves its other builds.
--
-- A library is published once for each Scala version and platform it is built for
-- (`cats-core_3`, `cats-core_2.13`, `cats-core_sjs1_3`), and each is an artifact of its
-- own: its own line on the admin's list, its own approval, its own `repo` row. An admin
-- who approves one means the library. So an approval is expanded, once: the indexer asks
-- the Maven repositories it reads which artifacts are builds of the same one, by the name
-- they share, and they are approved with it.
--
-- `base_artifact_id` is that shared name, the artifact id without the suffix of its Scala
-- version and platform (`cats-core`). Null for an artifact that has none, a Java library,
-- and for an approval not expanded yet. The builds of one library are the approvals of
-- one group and base: their uploads state that they are one package (ADR 0051), which is
-- what joins a JVM consumer's references with a Scala.js consumer's.
--
-- `expanded_at` is when the repositories were asked. Null is "not asked yet", which is
-- every approval there was before this migration: each is expanded once, like a new one.
-- A build approved through another's expansion is not expanded again. Nor is anything
-- afterwards: a build published later is approved by hand, and an admin may revoke one
-- build without the others coming back.
ALTER TABLE artifact_approval ADD COLUMN base_artifact_id text CHECK (base_artifact_id <> '');
ALTER TABLE artifact_approval ADD COLUMN expanded_at timestamptz;

-- What the indexer asks for before it asks for work.
CREATE INDEX artifact_approval_unexpanded ON artifact_approval (approved_at)
    WHERE expanded_at IS NULL;

-- The builds of one library.
CREATE INDEX artifact_approval_by_base ON artifact_approval (group_id, base_artifact_id)
    WHERE base_artifact_id IS NOT NULL;
