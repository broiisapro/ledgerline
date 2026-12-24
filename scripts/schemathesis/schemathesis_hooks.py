"""Schemathesis hooks for the Ledgerline contract run (FR-1.27).

Every mutating request gets a fresh Idempotency-Key in the shape the API requires: an RFC 8941 token
beginning with a letter, `ik_` plus 32 hex characters. Reusing one key across generated bodies would
turn every second request into `422 idempotency_key_reused`, which is a legitimate outcome but hides
the server's real behaviour, so the key is generated per request instead.
"""

import uuid

import schemathesis


@schemathesis.hook
def before_call(ctx, case, kwargs):
    if case.method.upper() not in {"POST", "PUT", "PATCH", "DELETE"}:
        return
    headers = dict(case.headers or {})
    if any(name.lower() == "idempotency-key" for name in headers):
        return
    headers["Idempotency-Key"] = "ik_" + uuid.uuid4().hex
    case.headers = headers
