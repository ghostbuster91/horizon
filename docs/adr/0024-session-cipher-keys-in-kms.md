# 0024: Session cipher keys wrapped by KMS, versioned, and bound to their row

- **Status**: Accepted
- **Supersedes**: [0007](0007-auth-and-acl-model.md) item 1, as far as where the session
  cipher's key comes from and what a sealed token is bound to

## Context

Horizon retains each signed-in user's GHE OAuth token, sealed with AES-256-GCM, because it
asks GHE as that user (ADR 0007, 0013, 0018). That token carries the `repo` scope: read and
write on everything its user can reach. Three things about how it was sealed made a leak
of it worse than it had to be.

1. **The key was an environment variable.** `HORIZON_SESSION_CIPHER_KEY` held the key
   itself. Whoever could read the deployment's configuration (the env file, the unit, the
   task definition, `/proc/<pid>/environ`) and a copy of the database had every user's
   token. ADR 0017 had already removed the database password for the same reason.
2. **The key could not be rotated.** A sealed token did not say which key sealed it, so
   there was one key, and changing it signed everyone out at once.
3. **A sealed token was bound to nothing.** It decrypted wherever it was put. Whoever could
   write to `session` could copy another user's `encrypted_access_token` into a session of
   their own, or point their own row at another `user_id`, and Horizon would ask GHE as the
   wrong person or serve that user's cached grants (`RepoGrants` caches per user).

A call to KMS per token was considered and rejected. A token is opened on every
authenticated request, so that puts KMS's latency, its quota and its availability into
every request.

## Decision

1. **Envelope encryption.** Tokens are sealed with a 256-bit *data key* held in memory.
   Data keys are stored in Postgres (`session_cipher_key`, V9), *wrapped* by a master key
   Horizon does not hold, and unwrapped once per process. `KeyWrapping[F]` is the master:
   make a data key (plain and wrapped), and unwrap one.
2. **AWS KMS is the master.** `HORIZON_SESSION_CIPHER_KMS_KEY_ID` (a key id, ARN or alias;
   `HORIZON_SESSION_CIPHER_KMS_REGION` optionally) selects it. A data key is made with
   `GenerateDataKey` and unwrapped with `Decrypt`, under the AWS credentials of the
   instance Horizon runs on, as S3 and RDS already are (ADR 0016, 0017). Both calls carry
   the encryption context `horizon:purpose = session-cipher-key`, which a key policy can
   require, and `Decrypt` names the key, so KMS refuses a blob that another key wrapped.
3. **Without KMS, the environment key is the master.** `HORIZON_SESSION_CIPHER_KEY` still
   works, for development and for deployments outside AWS. It now wraps data keys rather
   than sealing tokens, so both modes share one code path and rotation works in both.
   Exactly one of the two masters must be configured.
4. **A sealed box names its key.** The layout is `0x01 || key id (4 bytes) || nonce ||
   ciphertext || tag` (`SealedBox`, a scodec codec). The newest key of the configured
   master seals; a box is opened with the key it names. So `horizon session-key rotate` is
   an insert: new sessions use the new key, and sessions sealed under older keys go on
   working until they expire.
5. **A sealed box is bound to where it belongs.** AES-GCM's associated data is the box's
   header plus a `SealContext`. For a session that is the row's `token_hash` and `user_id`;
   for a device-login handle, a label of its own. A token moved to another row, a row
   pointed at another user, or a sealed token offered as a device handle all fail to open,
   and a session that fails to open is not authenticated.
6. **Running processes follow the table.** `CipherKeys.stored` reloads the keyring every 5
   minutes, and at once (at most every 30 seconds) when a box names a key it does not
   have, which is what a rotation seen first by another replica looks like. Keys already
   unwrapped are not unwrapped again, so in a steady state KMS is not called at all. A
   failed reload keeps the keyring in hand; a failed load at startup fails the start.
7. **`horizon session-key rotate | list | retire`** are admin commands like `token`: they
   reach Postgres directly and read the api's `HORIZON_SESSION_CIPHER_*`. `retire` deletes
   a key, and with it every session sealed under it. It refuses the configured master's
   newest key, which every api process is sealing with.
8. **Each master has its own keyring.** A row records what wrapped it
   (`aws-kms:<configured key id>`, or `local:<fingerprint of the key>`). A process loads
   its own master's rows and ignores the rest, and makes the master's first key when it
   has none. Moving from the environment key to KMS, or to another KMS key, therefore
   needs no step of its own: it starts a new keyring.
9. **No transition for existing sessions.** V9 deletes them. They were sealed in the old
   layout and bound to nothing, and reading them would mean keeping a way to open unbound
   boxes. Everyone signs in once more after this is deployed.

## Consequences

- With KMS, nothing secret is in the deployment's configuration. Recovering a GHE token
  takes the database *and* `kms:Decrypt` on the key as Horizon's role, and every unwrap is
  a CloudTrail event.
- The data key is in the api process's memory, as the old key was. KMS protects the key at
  rest, not a compromised process.
- On AWS the api's role needs `kms:GenerateDataKey` and `kms:Decrypt` on the key (README,
  "On AWS"). The worker does not use the cipher and needs neither.
- The api now needs KMS reachable when it starts, and when it first sees a new key. Not
  per request.
- A rotation or a retirement reaches every api process within 5 minutes, with no restart.
  Until then a retired key still opens its sessions in a process that has not reloaded.
- Rotating does not re-seal anything. A session keeps the key it was sealed with, so a key
  is unused only once the sessions sealed under it have expired: one session lifetime (24
  hours, ADR 0022) after the rotation that replaced it. Old keys are not deleted
  automatically.
- Retiring a key is the way to cut off every session sealed under it. It does not revoke
  the GHE tokens themselves; that is done on GHE, for the OAuth app.
- Changing the master (the environment key's value, the KMS key, or only how the KMS key
  is spelled: an alias instead of its ARN) signs everyone out, since the new master has a
  new keyring. The old master's rows stay until they are retired.
- Two api processes starting together on an empty table each make a key. Both stay usable
  and the newer becomes the primary everywhere at the next reload.
- KMS cannot be run locally. The keyring is tested against a real Postgres with the local
  master, and the KMS adapter by pointing the real SDK client at a server that speaks KMS's
  JSON protocol for these two calls and enforces key and context as KMS does
  (`KeyWrappingSuite`). Whether KMS itself accepts them, and the IAM side, is for the first
  real deployment to show, as with RDS IAM (ADR 0017).
- Any new secret sealed with `TokenCipher` needs a `SealContext` of its own. There is no
  way to seal without one.
