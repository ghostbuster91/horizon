-- ADR 0031: an occurrence range that describes no text is dropped, not fatal, and kept here.
--
-- The reader drops an occurrence whose range has a negative position or ends before it
-- starts (or keeps the occurrence without an enclosing range that does), unless it is the
-- backwards span scalac writes for a right-associative call, which it decodes instead
-- (scip-notes §6). What it drops costs navigation at that position. One `malformed_range`
-- snapshot_warning per document says so in words; this table keeps every one of them as
-- data, so that which indexer writes what, and where, can be looked into later without
-- re-reading the index, which is gone by then.
--
-- One row per dropped range. The ranges are stored as the wire had them, 0-based and
-- end-exclusive, without any CHECK: being impossible is why they are here. `symbol_text`
-- is the symbol string as written, not a `symbol` id: a dropped occurrence interned
-- nothing, and a local (`local N`) never reaches `symbol` at all.
--
-- Owned by its document, so it goes with the snapshot's GC. `snapshot_id` is denormalized
-- from `document`, as on `definition`, so that a snapshot's rows are one index lookup.
CREATE TABLE rejected_range (
    id               bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    snapshot_id      bigint  NOT NULL REFERENCES snapshot ON DELETE CASCADE,
    document_id      bigint  NOT NULL REFERENCES document ON DELETE CASCADE,
    -- The occurrence's position in the wire document's occurrence list.
    occurrence_index integer NOT NULL CHECK (occurrence_index >= 0),
    symbol_text      text    NOT NULL,
    -- true: the occurrence's enclosing range, dropped while the occurrence was kept.
    -- false: the occurrence's own range, and the occurrence with it.
    enclosing        boolean NOT NULL,
    start_line       integer NOT NULL,
    start_character  integer NOT NULL,
    end_line         integer NOT NULL,
    end_character    integer NOT NULL,
    created_at       timestamptz NOT NULL DEFAULT now(),
    UNIQUE (document_id, occurrence_index, enclosing)
);

CREATE INDEX rejected_range_by_snapshot ON rejected_range (snapshot_id);
