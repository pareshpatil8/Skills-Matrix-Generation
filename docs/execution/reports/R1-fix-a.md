# R1-fix-a: backend security fixes from R1 (agent-a3)

Task: R1-fix-a / Parent: R1 / Status: DONE pending lead gate / Acceptance 7/7

1. **Sev2 #1**: binding an alias to a URL (create with alias, URL change, alias change) needs `secret` in the same request. The secret is re-encrypted into that alias and audited as `CREDENTIAL_ROTATED`. Sending only the alias id now gets 400. `SourceUrlPolicy` stops startup when the allowlist is empty, except in the dev and test profiles. Prod reads `SMG_SOURCES_ALLOWED_HOSTS`. *Wider than the brief:* create and alias change are covered too, because they have the same exfiltration path.
2. **Sev3 #1**: `loginSucceeded` runs `UPDATE … WHERE status='ACTIVE'`. If no row changes, the caller gets a 401 and the audit row says "account not active".
3. **Sev3 #2**: `refuseSelf` returns 403 and writes `SELF_CHANGE_DENIED` for status, unlock, grant and revoke.
4. **Sev3 #3**: each changed source field gets its own audit row, old -> new. Rotation records `keyId old -> new`, never the secret.
5. **Sev3 #4**: `ClientThrottle` is a Caffeine token bucket per client IP (`SMG_CLIENT_RATE_LIMIT`, default 30/min). It covers login and anonymous 403s. Over the limit: 429, with at most one `RATE_LIMITED` row per minute. Behind a proxy, set `server.forward-headers-strategy`.
6. **Sev4 #2**: the GCM AAD is `credential_alias:<id>`. Old blobs without AAD no longer open. There are none in prod, so no migration (see the `SecretCipher` javadoc).
7. **Sev4 #4**: `loginFailed` uses `SELECT … FOR UPDATE` and the update in one transaction. `ACCOUNT_LOCKED` is audited once (tested with 8 parallel threads).

No migration was needed. **Frontend follow-up**: the sources UI must send `secret` when binding an alias.
