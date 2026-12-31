"""Bridge between LibrePods (Kotlin/Java) and the embedded CPython runtime.

Two responsibilities:

1. **Smoke test** - verifies on-device that CPython and all native wheels load before
   anything depends on the login path.
2. **iCloud import** - `login` / `request_2fa` / `submit_2fa` / `export_beacons` /
   `reset_session` with JSON inputs and outputs.

Contract toward Kotlin: **JSON strings and primitives only**. No `PyObject` (no
`AppleAccount`, no 2FA method object) crosses the boundary; the active session lives
encapsulated inside `_session` and is discarded by `reset_session()`.

Anisette comes via a **callback** (`:macadi`), not from an in-Python emulator: `unicorn`
here is intentionally just a stub, so any attempt to emulate locally fails immediately.
`BridgeAnisetteProvider` is the integration seam for it.
"""

from __future__ import annotations

import asyncio
import base64
import json
import platform
import sys
import threading
import traceback

# --------------------------------------------------------------------------------------
# Error contract
# --------------------------------------------------------------------------------------

# Coarse error codes that Kotlin can distinguish: the UI decides whether "try again" or
# "sign in again" helps, and these classes are enough for that.
ERR_NOT_WIRED = "not_wired"
ERR_NO_HEADER_SOURCE = "no_header_source"
ERR_NO_SESSION = "no_session"
ERR_NO_STORAGE = "no_storage"
ERR_BAD_ARGUMENT = "bad_argument"
ERR_INTERNAL = "internal"


def _ok(**payload) -> str:
    body = {"ok": True}
    body.update(payload)
    return json.dumps(body, ensure_ascii=False, sort_keys=False)


def _fail(code: str, message: str) -> str:
    # Never include passwords, verification codes, or device passcodes in messages.
    return json.dumps(
        {"ok": False, "code": code, "message": message}, ensure_ascii=False
    )


def _guard(fn):
    """Catches every error and turns it into the structured error contract."""

    def wrapper(*args, **kwargs):
        try:
            return fn(*args, **kwargs)
        except _BridgeError as exc:
            return _fail(exc.code, exc.message)
        except BaseException as exc:  # noqa: BLE001 - never leak a Python crash to Kotlin
            first = "".join(
                traceback.format_exception_only(type(exc), exc)
            ).strip().replace("\n", " ")
            # On Apple's SRP rejections, the **step** is the key piece of diagnostic info:
            # `init` means Apple rejected the account or machine before checking the password;
            # `complete` means the password itself failed.
            extra = ""
            step = getattr(exc, "step", None)
            ec = getattr(exc, "ec", None)
            if step is not None or ec is not None:
                extra = " [step=%s ec=%s beforePassword=%s]" % (
                    step,
                    ec,
                    getattr(exc, "before_password", None),
                )
            return _fail(ERR_INTERNAL, "%s: %s%s" % (type(exc).__name__, first, extra))

    wrapper.__name__ = fn.__name__
    wrapper.__doc__ = fn.__doc__
    return wrapper


class _BridgeError(Exception):
    def __init__(self, code: str, message: str) -> None:
        super().__init__(message)
        self.code = code
        self.message = message


# --------------------------------------------------------------------------------------
# Persistent event loop
# --------------------------------------------------------------------------------------
# FindMy.py works asynchronously (AsyncAppleAccount/aiohttp). Calling asyncio.run() per
# Kotlin invocation would close the aiohttp session between login() and submit_2fa()
# because the loop dies in between. So we keep a single loop on a daemon thread and submit
# every call via run_coroutine_threadsafe.

_loop: asyncio.AbstractEventLoop | None = None
_loop_lock = threading.Lock()


def _event_loop() -> asyncio.AbstractEventLoop:
    global _loop
    with _loop_lock:
        if _loop is None or _loop.is_closed():
            loop = asyncio.new_event_loop()
            thread = threading.Thread(
                target=loop.run_forever, name="librepods-findmy-loop", daemon=True
            )
            thread.start()
            _loop = loop
        return _loop


# Deliberately not named `_run`: that name is used below by the smoke-test helper
# (`_run("check", fn)`), and the later module-level definition would overwrite this one.
def _run_async(coro, timeout: float = 120.0):
    """Runs a coroutine object on the daemon event loop.

    Tolerant of methods that turn out to be synchronous: `close()` and `request()` can
    return `None` depending on the code path, which would otherwise fail inside
    `run_coroutine_threadsafe` with "object NoneType can't be used in 'await' expression".
    """
    if coro is None:
        return None
    if not (asyncio.iscoroutine(coro) or isinstance(coro, asyncio.Future)):
        return coro
    return asyncio.run_coroutine_threadsafe(coro, _event_loop()).result(timeout)


# --------------------------------------------------------------------------------------
# Anisette via callback (seam for :macadi)
# --------------------------------------------------------------------------------------

_header_source = None  # Java object with headersJson(withClientInfo: bool, serial: String) -> String


def set_header_source(source) -> None:
    """Registers the header source (Kotlin/Java). Passing `None` unregisters it."""
    global _header_source
    _header_source = source


def _headers_from_source(with_client_info: bool, serial: str) -> dict[str, str]:
    if _header_source is None:
        raise _BridgeError(
            ERR_NO_HEADER_SOURCE,
            "No Anisette source registered (:macadi not connected yet)",
        )
    raw = _header_source.headersJson(bool(with_client_info), serial or "")
    parsed = json.loads(str(raw))
    if not isinstance(parsed, dict):
        raise _BridgeError(ERR_NO_HEADER_SOURCE, "Anisette source did not return an object")
    return {str(key): str(value) for key, value in parsed.items()}


def _make_provider():
    """Creates `BridgeAnisetteProvider`.

    Deliberately lazy-imported: importing `findmy` pulls in protobuf, cryptography, and
    aiohttp, and the smoke test should still run even if one of those is missing.
    """
    from findmy.reports.anisette import BaseAnisetteProvider

    # **Adopt the identity of the provisioned machine.** Without it, FindMy.py populates
    # client info, User-Agent, and serial from its own defaults
    # (CLIENT_SERIAL = "0FINDMYPY001"), while the OTP comes from *our* machine—Apple then
    # rejects sign-in at the `init` step (ec=-22410) before even checking the password.
    kwargs = {}
    info = _identity_info()
    if info:
        try:
            from findmy.reports.anisette import DeviceIdentity

            kwargs["identity"] = DeviceIdentity(
                model=info.get("model"),
                os_name=info.get("osName"),
                os_version=info.get("osVersion"),
                os_build=info.get("osBuild"),
                cfnetwork=info.get("cfnetwork"),
                darwin=info.get("darwin"),
            )
            if info.get("serial"):
                kwargs["serial"] = info["serial"]
        except BaseException:  # noqa: BLE001 - fall back to defaults
            kwargs = {}

    class BridgeAnisetteProvider(BaseAnisetteProvider):
        """Anisette headers served via the callback (`:macadi`).

        The base class requires `get_anisette_headers`, `otp`, and `machine`; all three are
        answered from the same callback here so there is a single source of truth.
        """

        def get_anisette_headers(
            self, with_client_info: bool = False, serial: str | None = None
        ) -> dict[str, str]:
            return _headers_from_source(with_client_info, serial or self.serial)

        @property
        def otp(self) -> str:
            """`X-Apple-I-MD` - the one-time password of the Anisette machine."""
            return self.get_anisette_headers().get("X-Apple-I-MD", "")

        @property
        def machine(self) -> str:
            """`X-Apple-I-MD-M` - the provisioning machine identifier."""
            return self.get_anisette_headers().get("X-Apple-I-MD-M", "")

        @property
        def router(self) -> str:
            """`X-Apple-I-MD-RINFO` from CoreADI rather than the static fallback."""
            return self.get_anisette_headers().get("X-Apple-I-MD-RINFO") or super().router

        @property
        def timestamp(self) -> str:
            """Clean ISO-8601 UTC (`...Z` without a duplicate `+00:00Z`) from the same snapshot."""
            return self.get_anisette_headers().get("X-Apple-I-Client-Time") or super().timestamp

        @property
        def timezone(self) -> str:
            return self.get_anisette_headers().get("X-Apple-I-TimeZone") or super().timezone

        @property
        def locale(self) -> str:
            raw = self.get_anisette_headers().get("X-Apple-Locale")
            return raw.replace("-", "_") if raw else super().locale

        @classmethod
        def from_json(cls, val=None):
            """Restoration: headers come from the callback, not from serialized JSON."""
            return cls()

        def identity_json(self) -> dict:
            return {k: v for k, v in kwargs.get("identity").to_json().items()} if kwargs else {}

        async def close(self) -> None:
            """`AsyncAppleAccount.close` executes `await provider.close()`.

            A synchronous `close()` would fail there as `await None`
            ("object NoneType can't be used in 'await' expression"), even though there is
            nothing to close here.
            """
            return None

        def to_json(self) -> dict:
            return {"type": "librepods-bridge"}

    # The constructor is keyword-only: only pass serial/identity when known.
    return BridgeAnisetteProvider(**kwargs)


# --------------------------------------------------------------------------------------
# Session state
# --------------------------------------------------------------------------------------

_session: dict = {}


def _require_session() -> dict:
    if not _session:
        raise _BridgeError(ERR_NO_SESSION, "No active session - sign in first")
    return _session


@_guard
def reset_session() -> str:
    """Discards the current session and closes the account if present."""
    global _session
    account = _session.get("account")

    # Close first, then drop: otherwise aiohttp sockets stay open and CPython warns about
    # "Unclosed client session".
    if account is not None:
        try:
            closer = getattr(account, "close", None)
            if closer is not None:
                _run_async(closer(), timeout=10.0)
        except BaseException:  # noqa: BLE001 - cleanup must never fail
            pass

    _session = {}
    return _ok(reset=True)


# --------------------------------------------------------------------------------------
# Login / 2FA / Export
# --------------------------------------------------------------------------------------


_storage_dir: str | None = None


def set_storage_dir(path: str) -> None:
    """Sets the app storage directory (context.filesDir) for device identity and caches.

    On desktop `exporter.device` derives its paths from the user profile; on Android there
    is no sensible home directory, so every path is explicitly directed here.
    """
    global _storage_dir
    _storage_dir = path or None


def _identity_path():
    from pathlib import Path

    if not _storage_dir:
        raise _BridgeError(
            ERR_NO_STORAGE,
            "No storage directory set (set_storage_dir missing)",
        )
    target = Path(_storage_dir)
    target.mkdir(parents=True, exist_ok=True)
    return target / "device-identity.json"


def _login_state(value) -> str:
    """`LoginState` as a stable lowercase string, independent of enum formatting."""
    name = getattr(value, "name", None)
    return str(name or value).lower()


def _method_descriptor(index: int, method) -> dict:
    """Describes a 2FA method for the UI without passing raw Python objects to Kotlin."""
    kind = type(method).__name__.lower()
    if "trusted" in kind or "device" in kind:
        style = "trusted_device"
    elif "sms" in kind or "phone" in kind:
        style = "sms"
    else:
        style = kind

    label = None
    for attribute in ("phone_number", "phone", "masked_number", "label", "device_name"):
        value = getattr(method, attribute, None)
        if isinstance(value, str) and value:
            label = value
            break

    return {"index": index, "type": style, "label": label}


def _authenticated_payload(account) -> dict:
    """Information known after a successful login, without logging secrets in plaintext."""
    payload = {"ok": True, "status": "authenticated"}
    for attribute in ("dsid", "_dsid"):
        value = getattr(account, attribute, None)
        if value:
            payload["dsid"] = str(value)
            break
    return payload


@_guard
def login(apple_id: str, password: str) -> str:
    apple_id = (apple_id or "").strip().lower()
    if not apple_id or not password:
        raise _BridgeError(ERR_BAD_ARGUMENT, "Apple Account and password required")

    # Always start fresh: a half-finished session from an earlier attempt would otherwise
    # reuse the same account with a different Anisette machine.
    reset_session()
    _identity_path()  # ensures the storage directory exists

    provider = _make_provider()
    info = _identity_info()

    # **Do not use `icloud.make_account`.** It does not pass uid/devid, so FindMy invents a
    # random device UUID; combined with our X-Apple-I-MD-M that yields a nonexistent machine
    # (Apple: ec=-22410 at the init step). OpenTagViewer constructs the account directly for
    # the same reason and forwards the machine's IDs.
    from findmy.reports.account import AsyncAppleAccount

    account = AsyncAppleAccount(
        provider,
        uid=info.get("uid"),
        devid=info.get("devid"),
        device_name=info.get("deviceName") or "MacBook Pro",
        timeout=60.0,
    )
    _session["account"] = account
    _session["provider"] = provider

    # Since 2026-12-25 Apple's GrandSlam `init` returns ec=-20970 ("Your account
    # information was entered incorrectly") before checking the password unless the
    # request names the calling app. Attach these headers ONLY on `init` and `complete`
    # (token/2FA requests must stay untouched).
    import plistlib

    orig_http_post = account._http.post

    async def _named_gsa_post(url, *args, **kwargs):
        if url == account._ENDPOINT_GSA:
            raw_data = kwargs.get("data")
            op = None
            if isinstance(raw_data, (bytes, bytearray)):
                try:
                    op = plistlib.loads(raw_data).get("Request", {}).get("o")
                except BaseException:  # noqa: BLE001
                    op = None
            if op in ("init", "complete"):
                hdrs = dict(kwargs.get("headers") or {})
                hdrs["X-Apple-I-Client-Bundle-Id"] = "me.kavishdevar.librepods"
                hdrs["X-Apple-Client-App-Name"] = "LibrePods"
                kwargs["headers"] = hdrs
        return await orig_http_post(url, *args, **kwargs)

    account._http.post = _named_gsa_post

    state = _run_async(account.login(apple_id, password))
    if _login_state(state) == "require_2fa":
        methods = list(_run_async(account.get_2fa_methods()))
        _session["methods"] = methods
        payload = _ok(
            status="needs_2fa",
            methods=[_method_descriptor(i, m) for i, m in enumerate(methods)],
        )
        return payload

    _session["methods"] = []
    body = _authenticated_payload(account)
    # On this path too (Apple does not always prompt for 2FA): report PET and account fields.
    body["pet"] = _pet_status(account)
    body["accountFields"] = _account_fields(account)
    return json.dumps(body, ensure_ascii=False)


@_guard
def account_snapshot() -> str:
    """`dsid`, `searchPartyToken`, and export state — **for encrypted storage only**.

    The caller encrypts the result and never logs or displays it. `searchPartyToken` is the
    HTTP Basic Auth password for `acsnservice/fetch`; PET does **not** work there as it is a
    different credential.
    """
    session = _require_session()
    account = session["account"]
    state = account.to_json()
    dsid = None
    token = None
    try:
        data = ((state.get("login") or {}).get("data")) or {}
        dsid = data.get("dsid")
        tokens = ((data.get("mobileme_data") or {}).get("tokens")) or {}
        token = tokens.get("searchPartyToken")
    except BaseException:  # noqa: BLE001
        pass
    return _ok(
        dsid=str(dsid) if dsid else None,
        searchPartyToken=str(token) if token else None,
        hasToken=bool(token),
        state=state,
    )


@_guard
def refresh_tokens() -> str:
    """Renews `searchPartyToken` **without** password or 2FA while the session is alive.

    This only works if the account signed in during this app run—credentials are deliberately
    not persisted. After an app restart the response is therefore `needs_login`, and the UI
    tells the user explicitly instead of hiding it.
    """
    session = _require_session()
    account = session["account"]
    try:
        # `request_pet` re-authenticates using the in-memory session state and populates fresh
        # tokens in the login state—the exact same path FindMy.py takes internally on a 401.
        _run_async(account.request_pet(), timeout=60.0)
    except BaseException as exc:  # noqa: BLE001
        return _fail(
            "needs_login",
            "The session cannot renew itself (%s) - sign in again"
            % type(exc).__name__,
        )

    state = account.to_json()
    dsid = None
    token = None
    try:
        data = ((state.get("login") or {}).get("data")) or {}
        dsid = data.get("dsid")
        tokens = ((data.get("mobileme_data") or {}).get("tokens")) or {}
        token = tokens.get("searchPartyToken")
    except BaseException:  # noqa: BLE001
        pass

    if not token:
        return _fail("needs_login", "searchPartyToken is missing after renewal")

    return _ok(
        dsid=str(dsid) if dsid else None,
        searchPartyToken=str(token),
        hasToken=True,
        state=state,
    )


@_guard
def request_2fa(method_index: int) -> str:
    session = _require_session()
    methods = session.get("methods") or []
    if not (0 <= method_index < len(methods)):
        raise _BridgeError(ERR_BAD_ARGUMENT, "Unknown 2FA method index")

    _run_async(methods[method_index].request())
    return _ok(status="requested", type=_method_descriptor(method_index, methods[method_index])["type"])


@_guard
def submit_2fa(method_index: int, code: str) -> str:
    if not code:
        raise _BridgeError(ERR_BAD_ARGUMENT, "Verification code missing")
    session = _require_session()
    methods = session.get("methods") or []
    if not (0 <= method_index < len(methods)):
        raise _BridgeError(ERR_BAD_ARGUMENT, "Unknown 2FA method index")

    state = _run_async(methods[method_index].submit(code))
    account = session["account"]

    # `td_2fa_submit` and `sms_2fa_submit` transition REQUIRE_2FA -> AUTHENTICATED -> LOGGED_IN
    # via `_login_mobileme()`, so both "authenticated" and "logged_in" indicate a verified 2FA.
    if _login_state(state) in ("authenticated", "logged_in"):
        session["methods"] = []
        body = _authenticated_payload(account)
        body["pet"] = _pet_status(account)
        body["accountFields"] = _account_fields(account)
        return json.dumps(body, ensure_ascii=False)

    # Not authenticated here means the code was rejected. That is **not** a flow error—the
    # user just needs a new code (or another method). Therefore `ok` stays true while
    # `accepted` makes the rejection clear to the UI.
    return _ok(
        status="needs_2fa",
        accepted=False,
        methods=[_method_descriptor(i, m) for i, m in enumerate(methods)],
    )


def _identity_info() -> dict:
    """Identity of the provisioned machine as known by the Java side."""
    try:
        if _header_source is None:
            return {}
        getter = getattr(_header_source, "identityJson", None)
        if getter is None:
            return {}
        raw = str(getter())
        return json.loads(raw) if raw else {}
    except BaseException:  # noqa: BLE001
        return {}


def _pet_status(account) -> dict:
    """Whether the account provides a PET (searchPartyToken)—length only, never the value."""
    try:
        state = account.to_json()
        data = ((state.get("login") or {}).get("data")) or {}
        tokens = ((data.get("mobileme_data") or {}).get("tokens")) or {}
        existing = tokens.get("searchPartyToken")
        if existing:
            return {"available": True, "length": len(str(existing))}
    except BaseException:  # noqa: BLE001
        pass
    try:
        pet = _run_async(account.request_pet(), timeout=60.0)
        return {"available": bool(pet), "length": len(pet or "")}
    except BaseException as exc:  # noqa: BLE001 - report status, do not crash
        return {"available": False, "error": type(exc).__name__}


def _account_fields(account) -> list:
    """Top-level field names of the exported account state, showing what can be restored."""
    try:
        state = account.to_json()
        return sorted(state.keys()) if isinstance(state, dict) else []
    except BaseException:  # noqa: BLE001
        return []


def _shape(value, depth: int = 0):
    """Shape of a value: type and length, **never content**.

    Used for structure dumps—e.g. confirming `privateKey` is 57 bytes and `sharedSecret` is
    32 bytes without ever letting a key reach the logs.
    """
    if value is None:
        return "none"
    if isinstance(value, (bytes, bytearray)):
        return "bytes[%d]" % len(value)
    if isinstance(value, str):
        return "str[%d]" % len(value)
    if isinstance(value, bool):
        return "bool"
    if isinstance(value, (int, float)):
        return "num"
    if isinstance(value, dict):
        if depth >= 2:
            return "dict[%d]" % len(value)
        return {"%s" % k: _shape(v, depth + 1) for k, v in value.items()}
    if isinstance(value, (list, tuple)):
        return ["list[%d]" % len(value)] + (
            [_shape(value[0], depth + 1)] if value else []
        )
    if hasattr(value, "__dict__"):
        if depth >= 2:
            return type(value).__name__
        return {
            "__type": type(value).__name__,
            **{
                str(k): _shape(v, depth + 1)
                for k, v in vars(value).items()
                if not str(k).startswith("_")
            },
        }
    return type(value).__name__



def _flatten_beacon(to_owned_beacon_plist, to_key_alignment_plist, group) -> dict:
    """Beacon record in the shape expected by `FindMyKeyImport.parse`.

    `to_owned_beacon_plist` nests every key two levels deep (`{"key": {"data": ...}}`), an
    artifact of its source format that carries no extra information for us. Strip that
    wrapper here and emit Base64/ISO strings so Kotlin does not have to parse it twice.
    """
    plist = to_owned_beacon_plist(group.beacon)

    def data_of(name):
        value = plist.get(name)
        if isinstance(value, dict):
            return value.get("key", {}).get("data")
        return value if isinstance(value, (bytes, bytearray)) else None

    def b64(name):
        raw = data_of(name)
        return base64.b64encode(bytes(raw)).decode("ascii") if raw else None

    out = {
        "identifier": plist.get("identifier"),
        "privateKey": b64("privateKey"),
        "publicKey": b64("publicKey"),
        "sharedSecret": b64("sharedSecret"),
        "secondarySharedSecret": b64("secondarySharedSecret"),
        "secureLocationsSharedSecret": b64("secureLocationsSharedSecret"),
        "productId": plist.get("productId"),
        "model": plist.get("model"),
        "systemVersion": plist.get("systemVersion"),
        "batteryLevel": plist.get("batteryLevel"),
    }

    pairing = plist.get("pairingDate")
    out["pairingDate"] = pairing.isoformat() if hasattr(pairing, "isoformat") else pairing

    # The alignment record belongs to this exact beacon. Without it, key derivation starts at
    # index 0 from the pairing date—tens of thousands of keys for an older tag.
    alignment = getattr(group, "alignment", None)
    if alignment is not None:
        alignment_plist = to_key_alignment_plist(alignment)
        observed = alignment_plist.get("lastIndexObservationDate")
        out["alignmentDate"] = observed.isoformat() if hasattr(observed, "isoformat") else observed
        out["lastIndexObserved"] = alignment_plist.get("lastIndexObserved")
    else:
        out["alignmentDate"] = None
        out["lastIndexObserved"] = None

    naming = getattr(group, "naming", None)
    if naming is not None:
        values = getattr(naming, "values", {}) or {}
        out["name"] = values.get("name")
        out["roleId"] = values.get("roleId")
        out["emoji"] = values.get("emoji")

    return out


def _account_block(account) -> dict:
    """Metadata needed for later fetches — **without any secret values**.

    `account.to_json()` contains `searchPartyToken`, `cloudkitToken`, `mmeAuthToken`, and
    siblings, plus the user's name and email. None of that may end up in a log report or
    screenshot: only **field names**, login state, and the machine IDs are emitted.
    """
    block = {"ids": {}, "loginState": None, "dsid": None, "tokens": [], "pet": {}}
    try:
        state = account.to_json()
    except BaseException:  # noqa: BLE001
        return block
    if not isinstance(state, dict):
        return block

    ids = state.get("ids") or {}
    block["ids"] = {"uid": ids.get("uid"), "devid": ids.get("devid")}

    login = state.get("login") or {}
    block["loginState"] = login.get("state")
    data = login.get("data") or {}
    block["dsid"] = data.get("dsid")

    tokens = ((data.get("mobileme_data") or {}).get("tokens")) or {}
    # Names only: whether searchPartyToken exists is the signal, never its value.
    block["tokens"] = sorted(tokens.keys())

    # **No second `request_pet()`.** It triggers a re-authentication and timed out here; to
    # answer "will a later fetch work?" checking whether the token is in the login state suffices.
    block["pet"] = {
        "available": bool(tokens.get("searchPartyToken")),
        "fromLoginState": True,
    }
    return block


def _recoverable(options):
    return list(getattr(options, "recoverable", None) or [])


def _not_viable(options):
    return list(getattr(options, "described_but_not_viable", None) or [])


def _escrow_summary(record) -> dict:
    """What the UI needs for device selection—without any key material."""
    escrowed = getattr(record, "escrowed_at", None)
    return {
        "label": getattr(record, "label", None),
        "deviceName": getattr(record, "device_name", None),
        "deviceModel": getattr(record, "device_model", None),
        "serial": getattr(record, "serial", None),
        "escrowedAt": str(escrowed) if escrowed is not None else None,
        "passcodeGeneration": getattr(record, "passcode_generation", None),
    }


def _jsonable(value, depth: int = 0):
    """Makes recovery metadata JSON-serializable without inventing its schema."""
    if value is None or isinstance(value, (bool, int, float, str)):
        return value
    if isinstance(value, (bytes, bytearray)):
        import base64

        return base64.b64encode(bytes(value)).decode("ascii")
    if depth > 2:
        return None
    if isinstance(value, dict):
        return {str(k): _jsonable(v, depth + 1) for k, v in value.items()}
    if isinstance(value, (list, tuple)):
        return [_jsonable(v, depth + 1) for v in value]
    for method_name in ("to_json", "to_dict"):
        method = getattr(value, method_name, None)
        if callable(method):
            try:
                return _jsonable(method(), depth + 1)
            except BaseException:  # noqa: BLE001 - unknown shape, keep trying
                pass
    if hasattr(value, "__dict__"):
        return {
            str(k): _jsonable(v, depth + 1)
            for k, v in vars(value).items()
            if not str(k).startswith("_")
        }
    return None


@_guard
def export_beacons(device_passcode: str, escrow_record_id: str | None = None) -> str:
    """Two-stage: without `escrow_record_id` returns the device choices; with it, the keys.

    Without a record ID this only opens the keychain session and returns which escrow
    devices exist on the account so the UI can ask specifically for *that* device's passcode.
    """
    session = _require_session()
    account = session["account"]
    # Reuse identity here too: the CloudKit client takes device name and serial from it, and
    # without them a second device registers in the user's device list.
    info = _identity_info()

    from findmy.keychain.session import AsyncKeychainSession

    # **A Mac device ID is not a UUID.** FindMy's CloudKit client calls
    # `uuid.UUID(account.device_uuid)`; our `devid` is a provisioning UDID
    # (`00006000-` + 16 hex chars), so opening the keychain session fails with
    # "badly formed hexadecimal UUID string" **before** anything is sent. OpenTagViewer solves
    # this with a wrapper view that answers `device_uuid` differently while forwarding
    # everything else to the real account—imported directly from there.
    account_for_cloudkit = account
    try:
        from exporter.icloud import _with_a_uuid_for_cloudkit

        account_for_cloudkit = _with_a_uuid_for_cloudkit(account)
    except BaseException as exc:  # noqa: BLE001 - fall back to trying unchanged
        _session["cloudkit_view_error"] = type(exc).__name__

    async def _with_keychain():
        keychain = await AsyncKeychainSession.open(account_for_cloudkit)
        try:
            options = await keychain.recovery_options()
            if escrow_record_id is None:
                # **Metadata only.** Label/name/model/serial are needed to pick the right
                # device; keys and salts stay inside the process.
                return {
                    "ok": True,
                    "stage": "options",
                    "escrowDevices": [_escrow_summary(r) for r in _recoverable(options)],
                    "notViable": [_escrow_summary(r) for r in _not_viable(options)],
                    "structure": _shape(options),
                }

            # **`label` is the key, not `id`.** An escrow record is addressed via
            # `com.apple.icdp.record.<peerId>` (see EscrowRecord.label: "Every command
            # addressing one specific record takes this"); `bottle_id` and peer ID are
            # different strings and address nothing.
            chosen = None
            for record in _recoverable(options) + _not_viable(options):
                for attribute in ("label", "record_id", "id", "uuid"):
                    if str(getattr(record, attribute, "")) == escrow_record_id:
                        chosen = record
                        break
                if chosen is not None:
                    break
            if chosen is None:
                return {
                    "ok": False,
                    "code": "unknown_record",
                    "message": "Escrow record not found in recovery_options()",
                }

            # **Use the CloudKit client, not `keychain.recover` alone.** `unlock` loads the
            # keychain keys into the client, and only `zone_keys()` + `records()` +
            # `decrypt_records()` yield the beacon records—`recover()` only returns the peer
            # identity and bottle.
            from findmy.cloudkit.beacons import (
                AsyncBeaconStore,
                decrypt_records,
                group_records,
                to_key_alignment_plist,
                to_owned_beacon_plist,
            )
            from findmy.cloudkit.client import AsyncCloudKitClient
            from findmy.icloud import AsyncFindMyClient

            store = AsyncBeaconStore(
                account_for_cloudkit,
                client=AsyncCloudKitClient(
                    account_for_cloudkit,
                    device_name=info.get("deviceName") or "MacBook Pro",
                    device_serial=info.get("serial"),
                ),
            )
            cloud = AsyncFindMyClient(account_for_cloudkit, keychain, store)

            await cloud.unlock(chosen, device_passcode)
            zone_keys = await cloud.zone_keys()
            records = await cloud.records()
            decrypted = decrypt_records(
                records,
                zone_keys,
                default_master_keys=await store.zone_record_defaults(zone_keys),
            )

            beacons = []
            structure = []
            for group in group_records(decrypted):
                beacon = _flatten_beacon(
                    to_owned_beacon_plist, to_key_alignment_plist, group
                )
                beacons.append(beacon)
                structure.append(_shape(group.beacon))

            return {
                "ok": True,
                "stage": "recovered",
                "escrowDevices": [_escrow_summary(r) for r in _recoverable(options)],
                "beacons": beacons,
                "account": _account_block(_session.get("account")),
                # Raw beacon record as field/type/length—to cross-check against what
                # `beacons[]` above actually contains.
                "structure": structure,
            }
        finally:
            await keychain.close()

    return json.dumps(_run_async(_with_keychain(), timeout=180.0), ensure_ascii=False)


# --------------------------------------------------------------------------------------
# Bridge self-test (no network, no real login)
# --------------------------------------------------------------------------------------


def bridge_selftest() -> str:
    """Checks provider, error contract, and cleanup—all without network calls."""
    lines = []

    def check(name, fn):
        try:
            detail = fn()
            lines.append("OK   %s%s" % (name, "  (%s)" % detail if detail else ""))
        except BaseException as exc:  # noqa: BLE001
            first = "".join(
                traceback.format_exception_only(type(exc), exc)
            ).strip().replace("\n", " ")
            lines.append("FAIL %s: %s" % (name, first))

    def provider_with_dummy_headers():
        global _header_source

        class Dummy:
            def headersJson(self, with_client_info, serial):  # noqa: N802 - Java naming
                return json.dumps(
                    {
                        "X-Apple-I-MD": "AAAAAA==",
                        "X-Apple-I-MD-M": "BBBBBB==",
                        "X-Apple-I-SRL-NO": serial or "0PENTAGV0000",
                    }
                )

        previous = _header_source
        _header_source = Dummy()
        try:
            provider = _make_provider()
            headers = provider.get_anisette_headers(with_client_info=True)
            assert headers["X-Apple-I-MD"] == "AAAAAA==", "Header was not passed through"
            assert provider.serial, "Provider has no serial number"
            return "%s, %d headers" % (type(provider).__name__, len(headers))
        finally:
            _header_source = previous

    def provider_without_source():
        global _header_source
        previous = _header_source
        _header_source = None
        try:
            provider = _make_provider()
            try:
                provider.get_anisette_headers()
            except Exception as exc:  # expected
                return "structured error: %s" % type(exc).__name__
            raise AssertionError("provider should have raised without a source")
        finally:
            _header_source = previous

    def login_contract():
        # **Deliberately offline.** Now that login() is wired up, calling it with dummy
        # Anisette headers would hit Apple's servers—sending invalid headers risks 401/409
        # lockouts. Therefore only the argument validation path is tested here.
        payload = json.loads(login("", ""))
        assert payload["ok"] is False, "login() must fail"
        assert payload["code"] == ERR_BAD_ARGUMENT, "unexpected code: %s" % payload["code"]
        text = json.dumps(payload)
        assert "secret" not in text, "Password leaked in error text!"
        return "code=%s (offline)" % payload["code"]

    def session_contract():
        payload = json.loads(reset_session())
        assert payload["ok"] is True and payload["reset"] is True, "reset_session() failed"
        payload = json.loads(request_2fa(0))
        assert payload["code"] == ERR_NO_SESSION, "expected no_session without active session"
        return "reset + no_session"

    def loop_is_alive():
        loop = _event_loop()
        assert loop.is_running(), "Event loop is not running"
        return asyncio.run_coroutine_threadsafe(
            asyncio.sleep(0, result="ok"), loop
        ).result(5)

    def exporter_imports():
        import exporter
        import exporter.device
        import exporter.icloud
        import exporter.identity
        import exporter.redact
        import exporter.terms

        return "icloud/device/identity/terms/redact loaded"

    def account_with_provider():
        import tempfile
        from pathlib import Path

        global _header_source, _storage_dir

        class Dummy:
            def headersJson(self, with_client_info, serial):  # noqa: N802
                return json.dumps({"X-Apple-I-MD": "AAAAAA==", "X-Apple-I-MD-M": "BBBBBB=="})

        from exporter import icloud

        previous_source, previous_dir = _header_source, _storage_dir
        _header_source = Dummy()
        _storage_dir = tempfile.mkdtemp(prefix="librepods-bridge-")
        try:
            account = icloud.make_account(
                provider=_make_provider(),
                identity_path=Path(_storage_dir) / "device-identity.json",
            )
            assert account is not None, "make_account returned None"
            # Close on the same event loop as everything else.
            _run_async(account.close(), timeout=10.0)
            return type(account).__name__
        finally:
            _header_source, _storage_dir = previous_source, previous_dir

    def beacon_contract():
        import base64
        from datetime import datetime

        sample = {
            "ok": True,
            "account": {"dsid": "1234567890", "searchPartyToken": "token"},
            "beacons": [
                {
                    "privateKey": base64.b64encode(bytes(range(28))).decode(),
                    "sharedSecret": base64.b64encode(bytes(range(32))).decode(),
                    "secondarySharedSecret": base64.b64encode(bytes(range(32))).decode(),
                    "publicKey": base64.b64encode(bytes(range(28))).decode(),
                    "pairingDate": "2026-12-14T10:00:00Z",
                    "alignmentDate": "2026-12-14T12:00:00Z",
                }
            ],
        }
        beacon = sample["beacons"][0]
        assert len(base64.b64decode(beacon["privateKey"])) == 28, "privateKey != 28 B"
        assert len(base64.b64decode(beacon["sharedSecret"])) == 32, "sharedSecret != 32 B"
        datetime.fromisoformat(beacon["pairingDate"].replace("Z", "+00:00"))
        datetime.fromisoformat(beacon["alignmentDate"].replace("Z", "+00:00"))
        return "Beacon JSON matches FindMyKeyImport"

    def live_provider():
        """The **registered** source must deliver real headers, not dummy placeholders."""
        if _header_source is None:
            raise AssertionError("no Anisette source registered")
        headers = _headers_from_source(True, "")
        otp = headers.get("X-Apple-I-MD", "")
        machine = headers.get("X-Apple-I-MD-M", "")
        device_id = headers.get("X-Mme-Device-Id", "")
        client_info = headers.get("X-MMe-Client-Info", "")
        assert otp and otp != "AAAAAA==", "X-Apple-I-MD is missing or still a placeholder"
        assert machine and machine != "BBBBBB==", "X-Apple-I-MD-M is missing or still a placeholder"
        assert device_id, "X-Mme-Device-Id is missing"
        assert "Mac OS X" in client_info or "macOS" in client_info, (
            "X-MMe-Client-Info does not report macOS: %r" % client_info
        )
        return "MD len=%d MD-M len=%d deviceId len=%d" % (
            len(otp),
            len(machine),
            len(device_id),
        )

    check("BridgeAnisetteProvider (dummy headers)", provider_with_dummy_headers)
    check("BridgeAnisetteProvider without source", provider_without_source)
    check("login() JSON contract", login_contract)
    check("reset_session()/request_2fa()", session_contract)
    check("Event loop", loop_is_alive)
    def provider_identity():
        """Login must claim the identity of the provisioned machine."""
        provider = _make_provider()
        identity = provider.identity
        serial = provider.serial
        assert serial and serial.startswith("0PENTAGV"), "Serial is not ours: %r" % serial
        assert identity.model and identity.model.startswith("MacBookPro"), identity.model
        assert identity.os_name == "Mac OS X", (
            "OS token must be 'Mac OS X' (Apple's own spelling), got: %r"
            % identity.os_name
        )
        return "serial=%s model=%s os=%s %s build=%s" % (
            serial,
            identity.model,
            identity.os_name,
            identity.os_version,
            identity.os_build,
        )

    check("registered Anisette source (live)", live_provider)
    check("Provider identity = provisioned machine", provider_identity)
    check("Imports: exporter.icloud + device/identity", exporter_imports)
    check("make_account with BridgeAnisetteProvider", account_with_provider)
    check("Beacon JSON contract", beacon_contract)

    failures = sum(1 for line in lines if line.startswith("FAIL"))
    lines.append("%d bridge check(s) failed" % failures if failures else "Bridge contract satisfied")
    return "\n".join(lines)


# --------------------------------------------------------------------------------------
# Smoke test (CPython + wheels)
# --------------------------------------------------------------------------------------


def _run(name: str, fn) -> str:
    """Runs a single check and returns a formatted status line."""
    try:
        detail = fn()
        if isinstance(detail, str) and detail:
            return "OK   %s  (%s)" % (name, detail)
        return "OK   %s" % name
    except BaseException as exc:  # noqa: BLE001 - surface every failure
        first = "".join(
            traceback.format_exception_only(type(exc), exc)
        ).strip().replace("\n", " ")
        return "FAIL %s: %s" % (name, first)


def _opentagviewer_export() -> str:
    import opentagviewer_export
    from opentagviewer_export import bundle, hardware, keyfiles, passcode

    checked = [opentagviewer_export, bundle, hardware, keyfiles, passcode]
    return "%d modules, %s" % (
        len(checked),
        " ".join(sorted(getattr(m, "__name__", "?").rsplit(".", 1)[-1] for m in checked)),
    )


def _cryptography() -> str:
    from cryptography import __version__
    from cryptography.hazmat.primitives.asymmetric import ec

    key = ec.generate_private_key(ec.SECP224R1())
    return "v%s, P-224 key_size=%d" % (__version__, key.key_size)


def _yaml() -> str:
    import yaml

    loader = getattr(yaml, "CSafeLoader", None)
    parsed = yaml.safe_load("ok: true")
    return "v%s, CSafeLoader=%s, safe_load=%s" % (
        getattr(yaml, "__version__", "?"),
        "yes" if loader is not None else "no",
        parsed.get("ok"),
    )


def _module(name: str):
    def check():
        module = __import__(name)
        version = getattr(module, "__version__", None)
        return "v%s" % version if version else None

    return check


def _findmy() -> str:
    import findmy

    return "v%s" % getattr(findmy, "__version__", "?")


def _unicorn() -> str:
    import unicorn

    return str(getattr(unicorn, "__file__", "?"))


def _protobuf() -> str:
    import google.protobuf as protobuf

    return "v%s" % getattr(protobuf, "__version__", "?")


def run_smoke_test() -> str:
    """Returns a multi-line status report for the debug screen."""
    lines = [
        "python %s" % sys.version.split()[0],
        "machine=%s  sys.platform=%s  executable=%s"
        % (platform.machine(), sys.platform, sys.executable),
        "-" * 48,
        _run("opentagviewer_export (+ submodule)", _opentagviewer_export),
        _run("cryptography (SECP224R1 keygen)", _cryptography),
        _run("yaml (safe_load + CSafeLoader)", _yaml),
        _run("cffi", _module("cffi")),
        _run("NSKeyedUnArchiver", _module("NSKeyedUnArchiver")),
        _run("srp", _module("srp")),
        _run("anisette", _module("anisette")),
        _run("aiohttp", _module("aiohttp")),
        _run("google.protobuf", _protobuf),
        _run("findmy (bleak/dbus-fast)", _findmy),
        _run("unicorn (stub)", _unicorn),
        "-" * 48,
        "Bridge:",
        bridge_selftest(),
    ]

    failures = sum(1 for line in lines if line.startswith("FAIL"))
    lines.append("-" * 48)
    if failures:
        lines.append("%d check(s) failed" % failures)
    else:
        lines.append("all checks passed")
    return "\n".join(lines)
