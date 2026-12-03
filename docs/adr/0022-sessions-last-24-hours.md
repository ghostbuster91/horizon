# 0022: A session lasts 24 hours

- **Status**: Accepted
- **Supersedes**: the session lifetimes of [0007](0007-auth-and-acl-model.md) (7 days in a
  browser) and [0010](0010-lsp-server.md) (30 days for `horizon login`)

## Context

A session is checked against GHE once, when it is made. After that Horizon trusts it until
it expires or is revoked: ADR 0015 chose not to ask GHE again, and recorded the cost, that
"a user removed from GHE keeps [internal access] until their Horizon session expires".

How long that is was set by two lifetimes chosen for convenience. A browser session lasted
7 days (`LoginFlow`). A session from `horizon login` lasted 30 (`DeviceFlow`), because
logging in again from a terminal is more friction than clicking a link. So someone who
left the enterprise could keep reading its internal repositories from their editor for a
month.

Private repositories were never part of this. Their grants are asked of GHE every 5
minutes with the session's own token (ADR 0013), and a token GHE no longer accepts gets no
grants.

## Decision

1. **Every session lasts 24 hours** (`UserSessions.Lifetime`), however it was made. The
   browser's cookie `Max-Age` is the same value.
2. **One lifetime, not two.** What bounds the exposure is the longest lifetime any session
   can have, so a longer one for the CLI would set the bound for everyone.
3. **No check against GHE while a session lives.** Asking GHE about each live session
   every few minutes (`GET /user/orgs`: is the token still accepted, is its owner still in
   an organization) was built and taken out again. It closes the same gap in minutes
   rather than a day, and tells outside collaborators apart, but it makes GHE a dependency
   of every signed-in request, where today only private repositories depend on it, and it
   adds a cache, a failure mode and a setting to get wrong. A day was judged enough.

## Consequences

- Someone removed from GHE loses Horizon's internal repositories within 24 hours, and its
  private ones within 5 minutes, as before. A revoked Horizon session is still immediate.
- **`horizon login` is a daily step.** An editor or agent whose stored session has expired
  is answered as anonymous: public repositories only, with nothing saying why. Telling the
  user is the client's job and is not done yet.
- ADR 0015's other gap is unchanged: an outside collaborator who can sign in sees every
  internal repository Horizon has indexed, though GHE would not show them those.
- Sessions made before this change keep the expiry they were given, up to 30 days. Revoke
  them (`UPDATE session SET revoked_at = now() WHERE revoked_at IS NULL`) to make the new
  bound hold from day one.
- Any new way of making a session takes `UserSessions.Lifetime`, not a lifetime of its own.
