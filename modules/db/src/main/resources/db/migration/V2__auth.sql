-- Spec §5: GHE OAuth + server-side sessions for humans, GHE Actions OIDC for CI uploads
-- (verified live against JWKS, nothing of its own to persist), and a scoped-token
-- fallback for non-Actions runners.
--
-- Deliberately absent: a table for the per-user ACL cache. Spec §5 says that cache is
-- in-process (Caffeine), not Postgres — there is nothing here for it to own.

-- ---------------------------------------------------------------------------------------
-- Humans: GHE identity and sessions
-- ---------------------------------------------------------------------------------------

-- One row per GHE account that has ever completed the OAuth flow. Looked up by
-- ghe_user_id (GHE's own numeric id), which survives a username change; ghe_login is
-- kept alongside for display without a round trip back to GHE on every request.
CREATE TABLE app_user (
    id          bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    ghe_user_id bigint      NOT NULL,
    ghe_login   text        NOT NULL,
    created_at  timestamptz NOT NULL DEFAULT now(),
    UNIQUE (ghe_user_id)
);

-- One row per in-flight authorization-code-with-PKCE handshake (spec §5): the state
-- parameter doubles as the CSRF token and the lookup key for the code_verifier the
-- callback needs, because PKCE requires the verifier to survive the redirect round trip
-- and the application is not relying on a client-side cookie to carry it. Short-lived by
-- construction — `expires_at` is minutes out, not the session TTL — and consumed exactly
-- once: LoginFlow deletes the row it reads (handled in application code, not here, since
-- "read and delete atomically" is a single statement either way and does not need a
-- second constraint to express).
CREATE TABLE oauth_attempt (
    state         text        PRIMARY KEY,
    code_verifier text        NOT NULL,
    created_at    timestamptz NOT NULL DEFAULT now(),
    expires_at    timestamptz NOT NULL
);

CREATE INDEX oauth_attempt_expiry ON oauth_attempt (expires_at);

-- Spec §5: "a session is an opaque 256-bit id ... backed by a Postgres session table.
-- Deliberately not a JWT: we need instant revocation." The primary key is a SHA-256 hash
-- of that id rather than the id itself — the cookie carries the raw 256 bits, Postgres
-- never sees it — so that read access to this table (a backup, a replica, an admin
-- query) cannot be turned directly into a live session the way it could if the table held
-- the bearer token verbatim. This is not the Argon2 treatment upload_token gets below:
-- the id is 256 bits of CSPRNG output, not a low-entropy secret, so a fast one-way hash
-- is exactly as hard to invert as a slow one, and does not cost a request a deliberate
-- few hundred milliseconds.
--
-- encrypted_access_token is the GHE OAuth token, AES-256-GCM sealed (nonce || ciphertext
-- || tag) with a key that lives outside Postgres (env/KMS) — retained, not just the
-- session, because evaluating permissions *as that user* is the entire point of mirroring
-- GHE (spec §5).
CREATE TABLE session (
    token_hash             bytea       PRIMARY KEY CHECK (octet_length(token_hash) = 32),
    user_id                bigint      NOT NULL REFERENCES app_user ON DELETE CASCADE,
    encrypted_access_token bytea       NOT NULL,
    scopes                 text        NOT NULL,
    created_at             timestamptz NOT NULL DEFAULT now(),
    expires_at             timestamptz NOT NULL,
    -- Null while live. Set rather than deleted on logout/revocation so "this session
    -- existed and was revoked at T" stays answerable, the same reason index_upload keeps
    -- abandoned rows instead of deleting them.
    revoked_at             timestamptz
);

-- Not named `session_user`: that's a reserved SQL keyword (the SESSION_USER function),
-- and Postgres rejects it as a bare identifier here.
CREATE INDEX session_by_user ON session (user_id);

-- The one query session lookups actually run: an unrevoked, unexpired session by its
-- hash. Partial so a revoked or expired row (which authenticate() must still be able to
-- distinguish, to tell "revoked" from "never existed") doesn't bloat the index that every
-- authenticated request hits.
CREATE INDEX session_live ON session (token_hash) WHERE revoked_at IS NULL;


-- ---------------------------------------------------------------------------------------
-- CI uploads: the scoped-token fallback (spec §5)
-- ---------------------------------------------------------------------------------------

-- GHE Actions OIDC (spec §5's primary path) validates live against GHE's JWKS and has no
-- state of its own to persist. This table is only the fallback "for non-Actions
-- runners": a Horizon-issued secret, bound to an explicit repo set, stored as an Argon2
-- hash because — unlike a session id — the token is a bearer secret with a potentially
-- long lifetime and no issuer to revoke it early the way GHE can revoke an OAuth grant.
--
-- token_lookup is a fast SHA-256 of the raw secret, indexed, so verification is one row
-- lookup plus one Argon2 comparison rather than an Argon2 comparison against every live
-- token — Argon2's cost is the point for the comparison that matters and pure overhead
-- for finding the candidate row.
CREATE TABLE upload_token (
    id           bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    name         text        NOT NULL,
    token_lookup bytea       NOT NULL CHECK (octet_length(token_lookup) = 32),
    -- Argon2id's own salt and output, kept apart rather than packed into one encoded
    -- string: there is no second tool that needs to parse this format, so there is
    -- nothing a PHC-style string buys here that two fixed-width columns don't.
    token_salt   bytea       NOT NULL CHECK (octet_length(token_salt) = 16),
    token_hash   bytea       NOT NULL CHECK (octet_length(token_hash) = 32),
    created_at   timestamptz NOT NULL DEFAULT now(),
    expires_at   timestamptz,
    revoked_at   timestamptz,
    UNIQUE (token_lookup)
);

-- "Bound to an explicit repo set" (spec §5) — a join table rather than an array column,
-- so the binding is a real foreign key and a dropped repo takes its grants with it.
CREATE TABLE upload_token_repo (
    upload_token_id bigint NOT NULL REFERENCES upload_token ON DELETE CASCADE,
    repo_id         bigint NOT NULL REFERENCES repo ON DELETE CASCADE,
    PRIMARY KEY (upload_token_id, repo_id)
);

CREATE INDEX upload_token_repo_by_repo ON upload_token_repo (repo_id);
