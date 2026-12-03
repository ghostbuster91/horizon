-- ADR 0024: the key that seals `session.encrypted_access_token` is no longer one value
-- read from the environment. It is a data key kept here, wrapped by a master key Horizon
-- does not store: AWS KMS, or without one the key in HORIZON_SESSION_CIPHER_KEY.
--
-- One row per data key. The newest row of the configured master seals; every row of that
-- master opens, so rotating is an insert and the sessions sealed under an older key go on
-- working until they expire or their key's row is deleted. `id` is in every sealed box,
-- which is why it is an `integer`: four bytes, not eight.
--
-- `master` names what wrapped the key (`aws-kms:<key id>`, `local:<fingerprint>`). Rows of
-- any other master are ignored rather than failed on, so pointing Horizon at a different
-- master starts a new keyring instead of refusing to start on the old one's rows.
--
-- `wrapped_key` is useless without the master: for KMS it is the `CiphertextBlob` of
-- `GenerateDataKey`, which only `kms:Decrypt` on that key turns back into the data key.
CREATE TABLE session_cipher_key (
    id          integer GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    master      text        NOT NULL,
    wrapped_key bytea       NOT NULL,
    created_at  timestamptz NOT NULL DEFAULT now()
);

-- Every existing session was sealed in the old layout (nonce || ciphertext || tag, bound
-- to nothing). The new one names its key and is bound to its row, so none of them can be
-- opened again: their users sign in once more either way, and deleting the rows says so,
-- where keeping them would leave a table of sessions that fail to decrypt until they
-- expire.
DELETE FROM session;
