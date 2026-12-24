"""Schemathesis hooks for the Ledgerline contract run (FR-1.27).

Every mutating request gets a fresh Idempotency-Key in the shape the API requires: an RFC 8941 token
beginning with a letter, `ik_` plus 32 hex characters. Reusing one key across generated bodies would
turn every second request into `422 idempotency_key_reused`, which is a legitimate outcome but hides
the server's real behaviour, so the key is generated per request instead.

The contract also lists operations that are agreed on but not built yet. They answer `501` with the
code `not_implemented`, which `no_unplanned_server_error` accepts. Every other server error fails.
"""

import uuid

import schemathesis
from schemathesis.checks import not_a_server_error


@schemathesis.hook
def before_call(ctx, case, kwargs):
    if case.method.upper() not in {"POST", "PUT", "PATCH", "DELETE"}:
        return
    headers = dict(case.headers or {})
    if any(name.lower() == "idempotency-key" for name in headers):
        return
    headers["Idempotency-Key"] = "ik_" + uuid.uuid4().hex
    case.headers = headers


@schemathesis.check
def no_unplanned_server_error(ctx, response, case):
    """The built-in `not_a_server_error`, except for the 501 of an operation whose contract lists it."""
    if response.status_code == 501 and _lists_501(case.operation) and _says_not_implemented(response):
        return None
    return not_a_server_error(ctx, response, case)


def _lists_501(operation):
    # The exact status only: `5XX` or `default` does not announce an operation that is still missing.
    return "501" in {str(status) for status in operation.definition.raw.get("responses", {})}


def _says_not_implemented(response):
    try:
        problem = response.json()
    except ValueError:
        return False
    return isinstance(problem, dict) and problem.get("code") == "not_implemented"
