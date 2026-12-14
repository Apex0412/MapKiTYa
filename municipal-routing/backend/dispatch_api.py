"""Local dispatch and executor workflows backed by SQLite."""
from __future__ import annotations

import hmac
import json
import os
import re
import secrets
import sqlite3
import time
from collections.abc import Callable
from contextlib import contextmanager
from dataclasses import dataclass
from datetime import datetime, timedelta, timezone
from functools import wraps
from pathlib import Path
from tempfile import NamedTemporaryFile

from flask import Blueprint, Flask, current_app, jsonify, redirect, request, session, url_for
from werkzeug.exceptions import HTTPException, RequestEntityTooLarge
from werkzeug.security import check_password_hash, generate_password_hash

from dispatch_estimate import EstimateUnavailable, InvalidEstimate, estimate_time
from utils import DATA_DIR


dispatch_blueprint = Blueprint("dispatch_api", __name__, url_prefix="/api/dispatch")
worker_blueprint = Blueprint("worker_api", __name__, url_prefix="/api/worker")
pages_blueprint = Blueprint("dispatch_pages", __name__)

CODE_ALPHABET = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ"
USERNAME_PATTERN = re.compile(r"[A-Za-z0-9][A-Za-z0-9._-]{2,63}")
WORKER_PASSWORD_HASH = "scrypt:32768:8:3"
LOGIN_LIMIT = 10
LOGIN_WINDOW = 300
MAX_REQUEST_BYTES = 2 * 1024 * 1024
MAX_FEATURES = 256
MAX_POSITIONS = 20_000
MAX_BATCH = 64
MAX_PROGRESS_RANGES = 128
COVERAGE_SCALE = 10_000
PLANNING_PATHS = {"zones", "roads", "grid", "assign", "routes", "export", "sessions"}

SCHEMA = """
CREATE TABLE IF NOT EXISTS executors (
    id INTEGER PRIMARY KEY,
    name TEXT NOT NULL,
    code_digest BLOB NOT NULL UNIQUE
);
CREATE TABLE IF NOT EXISTS tasks (
    id INTEGER PRIMARY KEY,
    executor_id INTEGER NOT NULL REFERENCES executors(id),
    title TEXT NOT NULL,
    instructions TEXT NOT NULL,
    features TEXT NOT NULL,
    status TEXT NOT NULL CHECK (status IN ('assigned', 'in_progress', 'completed')),
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL,
    started_at TEXT,
    completed_at TEXT
);
CREATE INDEX IF NOT EXISTS tasks_executor_id ON tasks (executor_id, id);
CREATE TABLE IF NOT EXISTS login_attempts (
    role TEXT NOT NULL,
    address TEXT NOT NULL,
    window_start INTEGER NOT NULL,
    attempts INTEGER NOT NULL,
    PRIMARY KEY (role, address)
);
"""

TASK_QUERY = """
SELECT tasks.id, tasks.executor_id, executors.name AS executor_name,
       tasks.title, tasks.instructions, tasks.features, tasks.status,
       tasks.created_at, tasks.updated_at, tasks.started_at, tasks.completed_at,
       tasks.round_trip, tasks.route_leg, tasks.progress_outbound, tasks.progress_return
FROM tasks JOIN executors ON executors.id = tasks.executor_id
"""

TASK_ROUTE_COLUMNS = {
    "round_trip": "INTEGER NOT NULL DEFAULT 0 CHECK (round_trip IN (0, 1))",
    "route_leg": "TEXT NOT NULL DEFAULT 'outbound' CHECK (route_leg IN ('outbound', 'return'))",
    "progress_outbound": "TEXT NOT NULL DEFAULT '[]'",
    "progress_return": "TEXT NOT NULL DEFAULT '[]'",
}

EXECUTOR_ACCOUNT_COLUMNS = {
    "archived_at": "TEXT",
    "username": "TEXT COLLATE NOCASE",
    "password_hash": "TEXT",
    "credential_version": "INTEGER NOT NULL DEFAULT 0",
}
EXECUTOR_FIELDS = "id, name, username, password_hash, code_digest, credential_version"


@dataclass(frozen=True)
class DispatchStore:
    database: Path
    secret: bytes
    password_digest: bytes
    dispatcher_username: str
    dummy_worker_hash: str
    planner: Callable[[list[dict], list[int]], list[dict]] | None

    def digest(self, role: str, credential: str) -> bytes:
        return hmac.digest(self.secret, f"{role}\0{credential}".encode(), "sha256")


@contextmanager
def database(path: Path, write: bool = False):
    connection = sqlite3.connect(path, timeout=5)
    connection.row_factory = sqlite3.Row
    connection.execute("PRAGMA foreign_keys = ON")
    try:
        with connection:
            if write:
                connection.execute("BEGIN IMMEDIATE")
            yield connection
    finally:
        connection.close()


def store() -> DispatchStore:
    return current_app.extensions["mapkitya_dispatch"]


def private_value(path: Path, generate) -> str:
    """Load a local credential or atomically save a newly generated one."""

    if path.exists():
        return path.read_text(encoding="utf-8").rstrip("\r\n")
    value = generate()
    with NamedTemporaryFile(mode="w", encoding="utf-8", dir=path.parent, delete=False) as temporary:
        temporary_path = Path(temporary.name)
        temporary.write(value + "\n")
    try:
        temporary_path.replace(path)
    finally:
        temporary_path.unlink(missing_ok=True)
    return value


def register_dispatch_api(app: Flask, register_roads=None, plan_assignments=None) -> None:
    """Initialize private local state and attach dispatch pages and APIs."""

    dispatcher_username = normalize_username(os.getenv("MAPKITYA_DISPATCH_USERNAME", "").strip() or "dispatcher")
    database_override = os.getenv("MAPKITYA_DISPATCH_DB")
    state_override = os.getenv("MAPKITYA_DISPATCH_STATE_DIR")
    if state_override:
        state_directory = Path(state_override)
    elif database_override:
        state_directory = Path(database_override).parent
    else:
        state_directory = DATA_DIR / "dispatch"
    database_path = (Path(database_override) if database_override else state_directory / "dispatch.sqlite3").resolve()
    state_directory.mkdir(parents=True, exist_ok=True, mode=0o700)
    database_path.parent.mkdir(parents=True, exist_ok=True, mode=0o700)

    with database(database_path) as connection:
        connection.executescript(SCHEMA)

    with database(database_path, write=True) as connection:
        executor_columns = {column["name"] for column in connection.execute("PRAGMA table_info(executors)")}
        for name, definition in EXECUTOR_ACCOUNT_COLUMNS.items():
            if name not in executor_columns:
                connection.execute(f"ALTER TABLE executors ADD COLUMN {name} {definition}")
        connection.execute("CREATE UNIQUE INDEX IF NOT EXISTS executors_username_unique ON executors(username COLLATE NOCASE)")
        if connection.execute(
            "SELECT 1 FROM executors WHERE username = ? AND archived_at IS NULL", (dispatcher_username,)
        ).fetchone():
            raise ValueError("The configured dispatcher username is already used by an executor.")
        task_columns = {column["name"] for column in connection.execute("PRAGMA table_info(tasks)")}
        for name, definition in TASK_ROUTE_COLUMNS.items():
            if name not in task_columns:
                connection.execute(f"ALTER TABLE tasks ADD COLUMN {name} {definition}")
        secret = bytes.fromhex(private_value(state_directory / "session-secret", lambda: secrets.token_hex(32)))
        password = os.getenv("MAPKITYA_DISPATCH_PASSWORD")
        if not password:
            password = private_value(state_directory / "dispatcher-password.txt", lambda: secrets.token_urlsafe(24))
        password_digest = hmac.digest(secret, f"dispatcher\0{password}".encode(), "sha256")

    if len(secret) < 32 or not 1 <= len(password) <= 512:
        raise ValueError("Dispatch session secret or dispatcher password has an invalid size.")
    app.extensions["mapkitya_dispatch"] = DispatchStore(
        database=database_path,
        secret=secret,
        password_digest=password_digest,
        dispatcher_username=dispatcher_username,
        dummy_worker_hash=generate_password_hash(secrets.token_urlsafe(18), method=WORKER_PASSWORD_HASH),
        planner=plan_assignments,
    )
    app.secret_key = secret
    app.config.update(
        SESSION_COOKIE_NAME="mapkitya_dispatch",
        SESSION_COOKIE_HTTPONLY=True,
        SESSION_COOKIE_SAMESITE="Strict",
        SESSION_COOKIE_SECURE=app.config["SESSION_COOKIE_SECURE"]
        or os.getenv("MAPKITYA_DISPATCH_SECURE_COOKIE", "").strip().lower() in {"1", "true", "yes"},
        SESSION_REFRESH_EACH_REQUEST=False,
        PERMANENT_SESSION_LIFETIME=timedelta(hours=12),
    )
    app.register_error_handler(HTTPException, api_http_error)
    if register_roads is not None:
        register_roads(dispatch_blueprint, require_dispatcher)
    for blueprint in (dispatch_blueprint, worker_blueprint, pages_blueprint):
        app.register_blueprint(blueprint)


def fail(message: str, status: int = 400):
    return jsonify(ok=False, error=message), status


def api_http_error(error: HTTPException):
    if request.path.startswith(("/api/dispatch/", "/api/worker/")):
        response = error.get_response()
        response.set_data(json.dumps({"ok": False, "error": error.description}))
        response.mimetype = "application/json"
        response.headers["Cache-Control"] = "no-store"
        return response
    return error


class InvalidInput(ValueError):
    """A field has invalid input for this workflow."""


@dispatch_blueprint.errorhandler(InvalidInput)
@worker_blueprint.errorhandler(InvalidInput)
def invalid_input(error: InvalidInput):
    return fail(str(error))


@dispatch_blueprint.errorhandler(RequestEntityTooLarge)
@worker_blueprint.errorhandler(RequestEntityTooLarge)
def oversized_request(_error):
    return fail("The request is too large.", 413)


@dispatch_blueprint.before_request
@worker_blueprint.before_request
def validate_request():
    origin = request.headers.get("Origin")
    if (
        (origin is not None and origin.lower() != request.host_url.rstrip("/").lower())
        or request.headers.get("Sec-Fetch-Site") in {"cross-site", "same-site"}
    ):
        return fail("Open this API from the local MapKiTYa site.", 403)
    request.max_content_length = MAX_REQUEST_BYTES
    logout_without_body = request.endpoint in {"dispatch_api.dispatcher_logout", "worker_api.worker_logout"} and not request.content_length
    if request.method in {"POST", "PATCH"} and not request.is_json and not logout_without_body:
        return fail("Send a JSON object.", 415)
    return None


@dispatch_blueprint.after_request
@worker_blueprint.after_request
def private_response(response):
    response.headers["Cache-Control"] = "no-store"
    return response


def payload() -> dict:
    try:
        value = request.get_json(silent=True)
    except RecursionError as exc:
        raise InvalidInput("The JSON object is nested too deeply.") from exc
    if not isinstance(value, dict):
        raise InvalidInput("Send a JSON object.")
    return value


def field_text(value, label: str, limit: int, required: bool = True) -> str:
    if not isinstance(value, str) or len(value) > limit:
        raise InvalidInput(f"{label} must use at most {limit} characters.")
    value = value.strip()
    if required and not value:
        raise InvalidInput(f"Enter {label.lower()}.")
    try:
        value.encode()
    except UnicodeError as exc:
        raise InvalidInput(f"{label} contains invalid characters.") from exc
    return value


def normalize_username(value) -> str:
    if not isinstance(value, str) or not USERNAME_PATTERN.fullmatch(value.strip()):
        raise InvalidInput("Usernames need 3 to 64 ASCII letters, digits, dots, underscores or hyphens, starting with a letter or digit.")
    return value.strip().lower()


def executor_username(value) -> str:
    username = normalize_username(value)
    if username == store().dispatcher_username:
        raise InvalidInput("Choose a username other than the dispatcher username.")
    return username


def validated_password(value, label: str = "Password", minimum: int = 1) -> str:
    if not isinstance(value, str) or not minimum <= len(value) <= 128 or not value.strip():
        raise InvalidInput(f"{label} must use {minimum} to 128 characters.")
    try:
        value.encode()
    except UnicodeError as exc:
        raise InvalidInput(f"{label} contains invalid characters.") from exc
    return value


def normalized_code(value) -> str | None:
    if not isinstance(value, str) or not 1 <= len(value) <= 64:
        return None
    code = "".join(value.upper().replace("-", "").split())
    return code if len(code) == 12 and all(character in CODE_ALPHABET for character in code) else None


def executor_account(connection: sqlite3.Connection, executor_id) -> sqlite3.Row | None:
    return connection.execute(
        f"SELECT {EXECUTOR_FIELDS} FROM executors WHERE id = ? AND archived_at IS NULL",
        (executor_id,),
    ).fetchone()


def executor_profile(row: sqlite3.Row) -> dict:
    return {
        "id": row["id"], "name": row["name"], "username": row["username"],
        "credential_mode": "password" if row["password_hash"] is not None else "code",
    }


def require_role(role: str):
    def decorate(handler):
        @wraps(handler)
        def protected(*args, **kwargs):
            denied = role_error(role)
            if denied is not None:
                return denied
            return handler(*args, **kwargs)

        return protected

    return decorate


require_dispatcher = require_role("dispatcher")
require_worker = require_role("worker")


def role_error(role: str):
    actual_role = session.get("role")
    if actual_role != role:
        return fail("Sign in to continue.", 401 if not actual_role else 403)
    if role == "worker" and session_worker_account() is None:
        return fail("Sign in to continue.", 401)
    return None


def restrict_legacy_planning():
    if request.path.lstrip("/").split("/", 1)[0] not in PLANNING_PATHS:
        return None
    denied = role_error("dispatcher")
    return denied if denied is not None else validate_request()


def login_attempt(role: str):
    now = int(time.time())
    address = request.remote_addr or "local"
    with database(store().database, write=True) as connection:
        connection.execute("DELETE FROM login_attempts WHERE window_start <= ?", (now - LOGIN_WINDOW,))
        attempt = connection.execute(
            "SELECT window_start, attempts FROM login_attempts WHERE role = ? AND address = ?",
            (role, address),
        ).fetchone()
        if attempt and attempt["attempts"] >= LOGIN_LIMIT:
            response, status = fail("Too many attempts. Try again in a few minutes.", 429)
            response.headers["Retry-After"] = str(attempt["window_start"] + LOGIN_WINDOW - now)
            return response, status
        connection.execute(
            """INSERT INTO login_attempts (role, address, window_start, attempts) VALUES (?, ?, ?, 1)
               ON CONFLICT (role, address) DO UPDATE SET attempts = attempts + 1""",
            (role, address, now),
        )
    return None


def sign_in(role: str, name: str, executor: sqlite3.Row | None = None):
    session.clear()
    session.permanent = True
    session.update(role=role, name=name)
    if executor is not None:
        sync_worker_identity(executor)
    return authenticated_session(executor)


def authenticated_session(executor: sqlite3.Row | None):
    if executor is not None:
        result = executor_profile(executor)
        result.pop("id")
    else:
        result = {"name": session["name"], "username": store().dispatcher_username}
    return jsonify(ok=True, authenticated=True, **result)


def session_status(role: str):
    if session.get("role") != role:
        return jsonify(ok=True, authenticated=False)
    executor = session_worker_account() if role == "worker" else None
    if role == "worker" and executor is None:
        return jsonify(ok=True, authenticated=False)
    return authenticated_session(executor)


def current_worker_account(connection: sqlite3.Connection) -> sqlite3.Row | None:
    row = executor_account(connection, session.get("executor_id"))
    if row is None or row["credential_version"] != session.get("credential_version", 0):
        # A late poll carrying an old cookie must not replace a newly issued cookie.
        return None
    return row


def sync_worker_identity(row: sqlite3.Row) -> None:
    profile = executor_profile(row)
    executor_id = profile.pop("id")
    identity = {**profile, "executor_id": executor_id, "credential_version": row["credential_version"]}
    if any(key not in session or session[key] != value for key, value in identity.items()):
        session.update(identity)


def session_worker_account() -> sqlite3.Row | None:
    with database(store().database) as connection:
        return current_worker_account(connection)


def sign_out(role: str):
    if session.get("role") == role:
        session.clear()
    return jsonify(ok=True, authenticated=False)


@pages_blueprint.get("/")
def index():
    return redirect(url_for("dispatch_pages.dispatch_page"))


@pages_blueprint.get("/dispatch/", defaults={"filename": "index.html"})
@pages_blueprint.get("/dispatch/<path:filename>")
def dispatch_page(filename):
    return current_app.send_static_file(f"dispatch/{filename}")


@pages_blueprint.get("/worker/", defaults={"filename": "index.html"})
@pages_blueprint.get("/worker/<path:filename>")
def worker_page(filename):
    return current_app.send_static_file(f"worker/{filename}")


@dispatch_blueprint.get("/session")
def dispatcher_session():
    return session_status("dispatcher")


@worker_blueprint.get("/session")
def worker_session():
    return session_status("worker")


@dispatch_blueprint.post("/login")
def dispatcher_login():
    limited = login_attempt("dispatcher")
    if limited is not None:
        return limited
    data = payload()
    password = data.get("password")
    if not isinstance(password, str) or not 1 <= len(password) <= 512:
        return fail("Enter the dispatcher password.")
    dispatch = store()
    entered_username = data.get("username")
    username = dispatch.dispatcher_username
    if entered_username is not None and not (isinstance(entered_username, str) and not entered_username.strip()):
        username = normalize_username(entered_username)
    try:
        digest = dispatch.digest("dispatcher", password)
    except UnicodeError:
        return fail("The dispatcher credentials are incorrect.", 401)
    password_matches = hmac.compare_digest(digest, dispatch.password_digest)
    if not password_matches or username != dispatch.dispatcher_username:
        return fail("The dispatcher credentials are incorrect.", 401)
    return sign_in("dispatcher", "Dispatcher")


@worker_blueprint.post("/login")
def worker_login():
    limited = login_attempt("worker")
    if limited is not None:
        return limited
    data = payload()
    if "code" in data and ("username" in data or "password" in data):
        return fail("Use either username and password or the legacy code.")
    dispatch = store()
    with database(dispatch.database) as connection:
        if "code" in data:
            code = normalized_code(data["code"])
            if code is None:
                return fail("The executor credentials are incorrect.", 401)
            executor = connection.execute(
                f"SELECT {EXECUTOR_FIELDS} FROM executors WHERE code_digest = ? AND archived_at IS NULL AND password_hash IS NULL",
                (dispatch.digest("worker", code),),
            ).fetchone()
        else:
            username = normalize_username(data.get("username"))
            password = validated_password(data.get("password"))
            executor = connection.execute(
                f"SELECT {EXECUTOR_FIELDS} FROM executors WHERE username = ? AND archived_at IS NULL AND password_hash IS NOT NULL",
                (username,),
            ).fetchone()
    if "code" not in data:
        candidate_hash = executor["password_hash"] if executor is not None else dispatch.dummy_worker_hash
        if not check_password_hash(candidate_hash, password):
            executor = None
    if executor is None:
        return fail("The executor credentials are incorrect.", 401)
    return sign_in("worker", executor["name"], executor)


@dispatch_blueprint.post("/logout")
def dispatcher_logout():
    return sign_out("dispatcher")


@worker_blueprint.post("/logout")
def worker_logout():
    return sign_out("worker")


@dispatch_blueprint.get("/executors")
@require_dispatcher
def list_executors():
    with database(store().database) as connection:
        executors = connection.execute(
            "SELECT id, name, username, password_hash FROM executors WHERE archived_at IS NULL ORDER BY id"
        ).fetchall()
    return jsonify(ok=True, executors=[executor_profile(executor) for executor in executors])


def username_used(connection: sqlite3.Connection, username: str, current_id: int = 0) -> bool:
    return connection.execute(
        "SELECT 1 FROM executors WHERE username = ? AND id <> ?", (username, current_id)
    ).fetchone() is not None


def save_executor_account(
    connection: sqlite3.Connection, executor_id: int, name: str, username: str | None, password_hash: str | None,
) -> sqlite3.Row:
    connection.execute(
        """UPDATE executors SET name = ?, username = ?, password_hash = COALESCE(?, password_hash),
                  credential_version = credential_version + ? WHERE id = ?""",
        (name, username, password_hash, int(password_hash is not None), executor_id),
    )
    return executor_account(connection, executor_id)


def executor_response(row: sqlite3.Row, temporary_password: str | None = None, status: int = 200):
    result = {"ok": True, "executor": executor_profile(row)}
    if temporary_password is not None:
        result["temporary_password"] = temporary_password
    return jsonify(result), status


@dispatch_blueprint.post("/executors")
@require_dispatcher
def add_executor():
    data = payload()
    name = field_text(data.get("name"), "Name", 100)
    dispatch = store()
    if "username" in data or "password" in data:
        username = executor_username(data.get("username"))
        supplied_password = data.get("password")
        temporary_password = None
        if supplied_password is None or isinstance(supplied_password, str) and not supplied_password.strip():
            temporary_password = secrets.token_urlsafe(18)
        password = temporary_password or validated_password(supplied_password, minimum=8)
        password_hash = generate_password_hash(password, method=WORKER_PASSWORD_HASH)
        with database(dispatch.database, write=True) as connection:
            if username_used(connection, username):
                return fail("This username is already in use.", 409)
            insert = connection.execute(
                "INSERT INTO executors (name, code_digest, username, password_hash) VALUES (?, ?, ?, ?)",
                (name, secrets.token_bytes(32), username, password_hash),
            )
            executor = executor_account(connection, insert.lastrowid)
        return executor_response(executor, temporary_password, 201)

    with database(dispatch.database, write=True) as connection:
        for _ in range(3):
            code = "".join(secrets.choice(CODE_ALPHABET) for _ in range(12))
            insert = connection.execute(
                "INSERT INTO executors (name, code_digest) VALUES (?, ?) ON CONFLICT (code_digest) DO NOTHING",
                (name, dispatch.digest("worker", code)),
            )
            if insert.rowcount:
                formatted_code = "-".join(code[index:index + 4] for index in range(0, 12, 4))
                executor = executor_account(connection, insert.lastrowid)
                return jsonify(ok=True, executor=executor_profile(executor), code=formatted_code), 201
    return fail("Could not create an executor code. Try again.", 503)


@dispatch_blueprint.patch("/executors/<int:executor_id>")
@require_dispatcher
def edit_executor(executor_id: int):
    if not 0 < executor_id < 2**63:
        return fail("Executor not found.", 404)
    data = payload()
    name = field_text(data["name"], "Name", 100) if "name" in data else None
    username = executor_username(data["username"]) if "username" in data else None
    reset = data.get("reset_password", False)
    if type(reset) is not bool or reset and "password" in data:
        return fail("Choose either a new password or a generated password.")
    temporary_password = secrets.token_urlsafe(18) if reset else None
    password = temporary_password
    if "password" in data:
        password = validated_password(data["password"], minimum=8)
    new_hash = generate_password_hash(password, method=WORKER_PASSWORD_HASH) if password is not None else None
    if name is None and username is None and new_hash is None:
        return fail("Send an account change.")
    with database(store().database, write=True) as connection:
        executor = executor_account(connection, executor_id)
        if executor is None:
            return fail("Executor not found.", 404)
        if username is not None and username_used(connection, username, executor_id):
            return fail("This username is already in use.", 409)
        selected_username = username or executor["username"]
        if new_hash is not None and selected_username is None:
            return fail("Choose an executor username before setting a password.")
        updated = save_executor_account(connection, executor_id, name or executor["name"], selected_username, new_hash)
    return executor_response(updated, temporary_password)


@worker_blueprint.get("/profile")
@require_worker
def worker_profile():
    with database(store().database) as connection:
        executor = current_worker_account(connection)
    if executor is None:
        return fail("Sign in to continue.", 401)
    return jsonify(ok=True, profile=executor_profile(executor))


def current_credential_matches(executor: sqlite3.Row, data: dict) -> bool:
    if executor["password_hash"] is None:
        code = normalized_code(data.get("current_code"))
        return code is not None and hmac.compare_digest(store().digest("worker", code), executor["code_digest"])
    try:
        password = validated_password(data.get("current_password"), "Current password")
    except InvalidInput:
        return False
    return check_password_hash(executor["password_hash"], password)


@worker_blueprint.patch("/profile")
@require_worker
def edit_worker_profile():
    data = payload()
    name = field_text(data["name"], "Name", 100) if "name" in data else None
    username = executor_username(data["username"]) if "username" in data else None
    password = validated_password(data["password"], minimum=8) if "password" in data else None
    if name is None and username is None and password is None:
        return fail("Send an account change.")
    if "current_code" in data and "current_password" in data:
        return fail("Send only one current credential.")
    with database(store().database) as connection:
        original = current_worker_account(connection)
    if original is None:
        return fail("Sign in to continue.", 401)
    sensitive = password is not None or username is not None and username != original["username"]
    if sensitive:
        limited = login_attempt(f"worker-profile:{original['id']}")
        if limited is not None:
            return limited
        if not current_credential_matches(original, data):
            return jsonify(ok=False, error="The current credential is incorrect.", error_code="current_credential_incorrect"), 401
    new_hash = generate_password_hash(password, method=WORKER_PASSWORD_HASH) if password is not None else None
    with database(store().database, write=True) as connection:
        executor = current_worker_account(connection)
        if executor is None:
            return fail("Sign in to continue.", 401)
        if username is not None and executor["username"] not in (username, original["username"]):
            return fail("Your account changed. Reload your profile and try again.", 409)
        if username is not None and username_used(connection, username, executor["id"]):
            return fail("This username is already in use.", 409)
        selected_username = username or executor["username"]
        if password is not None and selected_username is None:
            return fail("Choose a username before setting a password.")
        updated = save_executor_account(connection, executor["id"], name or executor["name"], selected_username, new_hash)
    if new_hash is not None:
        sync_worker_identity(updated)
    return jsonify(ok=True, profile=executor_profile(updated))


@dispatch_blueprint.delete("/executors/<int:executor_id>")
@require_dispatcher
def archive_executor(executor_id: int):
    if not 0 < executor_id < 2**63:
        return fail("Executor not found.", 404)
    if request.get_data(cache=True):
        if not request.is_json:
            return fail("Send a JSON object.", 415)
        data = payload()
    else:
        data = {}
    replacement_id = check_executor_id(data["replacement_id"]) if "replacement_id" in data else None
    if replacement_id == executor_id:
        return fail("Choose a different executor as the replacement.")

    with database(store().database, write=True) as connection:
        identifiers = [executor_id, replacement_id] if replacement_id is not None else [executor_id]
        names = executor_names(connection, identifiers)
        if executor_id not in names:
            return fail("Executor not found.", 404)
        if replacement_id is not None and replacement_id not in names:
            return fail("Replacement executor not found.", 404)
        unfinished = connection.execute(
            "SELECT COUNT(*) FROM tasks WHERE executor_id = ? AND status != 'completed'", (executor_id,)
        ).fetchone()[0]
        if unfinished and replacement_id is None:
            return jsonify(
                ok=False,
                error="Choose a replacement executor for the unfinished tasks.",
                unfinished_count=unfinished,
            ), 409
        timestamp = now_utc()
        if unfinished:
            connection.execute(
                """UPDATE tasks SET executor_id = ?, status = 'assigned', updated_at = ?, started_at = NULL,
                          completed_at = NULL, route_leg = 'outbound', progress_outbound = '[]', progress_return = '[]'
                   WHERE executor_id = ? AND status != 'completed'""",
                (replacement_id, timestamp, executor_id),
            )
        connection.execute("UPDATE executors SET archived_at = ? WHERE id = ?", (timestamp, executor_id))
    return jsonify(ok=True, archived_id=executor_id, reassigned_count=unfinished)


def geojson_position(value) -> bool:
    return (
        isinstance(value, list)
        and 2 <= len(value) <= 3
        and all(type(number) in {int, float} and abs(number) < 10**12 for number in value)
        and -180 <= value[0] <= 180
        and -90 <= value[1] <= 90
    )


def path_size(value, minimum: int, ring: bool = False) -> int:
    if (
        not isinstance(value, list)
        or len(value) < minimum
        or (ring and value[0] != value[-1])
        or not all(geojson_position(position) for position in value)
    ):
        raise InvalidInput("A map feature has invalid coordinates.")
    return len(value)


def geometry_size(geometry) -> int:
    if not isinstance(geometry, dict):
        raise InvalidInput("A map feature needs a geometry.")
    kind, coordinates = geometry.get("type"), geometry.get("coordinates")
    if kind == "Point":
        return path_size([coordinates], minimum=1)
    if kind == "MultiPoint":
        return path_size(coordinates, minimum=1)
    if kind == "LineString":
        return path_size(coordinates, minimum=2)
    if kind == "MultiLineString":
        if not isinstance(coordinates, list) or not coordinates:
            raise InvalidInput("A map feature has invalid coordinates.")
        return sum(path_size(line, minimum=2) for line in coordinates)
    if kind in ("Polygon", "MultiPolygon"):
        polygons = [coordinates] if kind == "Polygon" else coordinates
        if not isinstance(polygons, list) or not polygons:
            raise InvalidInput("A map feature has invalid coordinates.")
        total = 0
        for rings in polygons:
            if not isinstance(rings, list) or not rings:
                raise InvalidInput("A map feature has invalid coordinates.")
            total += sum(path_size(ring, minimum=4, ring=True) for ring in rings)
        return total
    raise InvalidInput("Unsupported geometry in the map features.")


def serialized_features(features) -> str:
    if not isinstance(features, list) or len(features) > MAX_FEATURES:
        raise InvalidInput(f"Features must be a list of up to {MAX_FEATURES} GeoJSON features.")
    size = 0
    for feature in features:
        if not isinstance(feature, dict) or feature.get("type") != "Feature":
            raise InvalidInput("Map selections must be GeoJSON features.")
        if feature.get("properties") is not None and not isinstance(feature["properties"], dict):
            raise InvalidInput("Map feature properties must be a JSON object.")
        size += geometry_size(feature.get("geometry"))
        if size > MAX_POSITIONS:
            raise InvalidInput(f"Map features may contain up to {MAX_POSITIONS} positions.")
    try:
        return json.dumps(features, allow_nan=False, separators=(",", ":"))
    except (ValueError, RecursionError) as exc:
        raise InvalidInput("A map feature cannot be stored as JSON.") from exc


def task_data(row: sqlite3.Row) -> dict:
    task = dict(row)
    task["features"] = json.loads(task["features"])
    task["round_trip"] = bool(task["round_trip"])
    outbound = json.loads(task.pop("progress_outbound"))
    returning = json.loads(task.pop("progress_return"))
    covered = sum(end - start for start, end in outbound)
    total = COVERAGE_SCALE
    if task["round_trip"]:
        covered += sum(end - start for start, end in returning)
        total *= 2
    task["progress"] = {"outbound": outbound, "return": returning}
    task["progress_percent"] = covered * 100 // total
    return task


def now_utc() -> str:
    return datetime.now(timezone.utc).isoformat(timespec="milliseconds")


def check_executor_id(identifier) -> int:
    if type(identifier) is not int or not 0 < identifier < 2**63:
        raise InvalidInput("Choose a valid executor.")
    return identifier


def executor_names(connection: sqlite3.Connection, identifiers: list[int]) -> dict[int, str]:
    placeholders = ",".join("?" for _ in identifiers)
    rows = connection.execute(
        f"SELECT id, name FROM executors WHERE archived_at IS NULL AND id IN ({placeholders})", identifiers
    ).fetchall()
    return {row["id"]: row["name"] for row in rows}


@dispatch_blueprint.post("/auto-plan")
@require_dispatcher
def auto_plan():
    data = payload()
    features = data.get("features")
    if not features:
        return fail("Select at least one map feature.")
    serialized_features(features)
    identifiers = data.get("executor_ids")
    if not isinstance(identifiers, list) or not 1 <= len(identifiers) <= MAX_BATCH:
        return fail(f"Choose between 1 and {MAX_BATCH} executors.")
    identifiers = [check_executor_id(identifier) for identifier in identifiers]
    if len(set(identifiers)) != len(identifiers):
        return fail("Choose each executor once.")
    dispatch = store()
    if dispatch.planner is None:
        return fail("Automatic planning is unavailable.", 503)
    with database(dispatch.database) as connection:
        names = executor_names(connection, identifiers)
    if len(names) != len(identifiers):
        return fail("One or more executors were not found.", 404)
    try:
        planned = dispatch.planner(features, identifiers)
    except ValueError as exc:
        return fail(str(exc))
    return jsonify(ok=True, groups=[
        {**group, "executor_name": names[group["executor_id"]]} for group in planned
    ])


@dispatch_blueprint.post("/estimate")
@require_dispatcher
def dispatch_estimate():
    data = payload()
    round_trip = data.get("round_trip", False)
    if not isinstance(round_trip, bool):
        return fail("Round trip must be true or false.")
    features = data.get("features", [])
    serialized_features(features)
    try:
        return jsonify(ok=True, estimate=estimate_time(features, round_trip))
    except InvalidEstimate as exc:
        return fail(str(exc), 422)
    except EstimateUnavailable as exc:
        return fail(str(exc), 503)


@dispatch_blueprint.get("/tasks")
@require_dispatcher
def list_dispatch_tasks():
    with database(store().database) as connection:
        rows = connection.execute(f"{TASK_QUERY} ORDER BY tasks.id DESC").fetchall()
    return jsonify(ok=True, tasks=[task_data(row) for row in rows])


@dataclass(frozen=True)
class TaskDraft:
    executor_id: int
    title: str
    instructions: str
    features_json: str
    round_trip: bool


def task_draft(value) -> TaskDraft:
    if not isinstance(value, dict):
        raise InvalidInput("Each task must be an object.")
    round_trip = value.get("round_trip", False)
    if not isinstance(round_trip, bool):
        raise InvalidInput("Round trip must be true or false.")
    return TaskDraft(
        executor_id=check_executor_id(value.get("executor_id")),
        title=field_text(value.get("title"), "Title", 160),
        instructions=field_text(value.get("instructions", ""), "Instructions", 4000, required=False),
        features_json=serialized_features(value.get("features", [])),
        round_trip=round_trip,
    )


def insert_tasks(drafts: list[TaskDraft]) -> list[dict] | None:
    identifiers = list({draft.executor_id for draft in drafts})
    rows = []
    with database(store().database, write=True) as connection:
        if len(executor_names(connection, identifiers)) != len(identifiers):
            return None
        timestamp = now_utc()
        for draft in drafts:
            insert = connection.execute(
                """INSERT INTO tasks (executor_id, title, instructions, features, status,
                                      created_at, updated_at, round_trip)
                   VALUES (?, ?, ?, ?, 'assigned', ?, ?, ?)""",
                (draft.executor_id, draft.title, draft.instructions, draft.features_json,
                 timestamp, timestamp, draft.round_trip),
            )
            rows.append(connection.execute(f"{TASK_QUERY} WHERE tasks.id = ?", (insert.lastrowid,)).fetchone())
    return [task_data(row) for row in rows]


@dispatch_blueprint.post("/tasks")
@require_dispatcher
def create_task():
    tasks = insert_tasks([task_draft(payload())])
    if tasks is None:
        return fail("Executor not found.", 404)
    return jsonify(ok=True, task=tasks[0]), 201


@dispatch_blueprint.post("/tasks/batch")
@require_dispatcher
def create_task_batch():
    records = payload().get("tasks")
    if not isinstance(records, list) or not 1 <= len(records) <= MAX_BATCH:
        return fail(f"Send between 1 and {MAX_BATCH} tasks.")
    tasks = insert_tasks([task_draft(record) for record in records])
    if tasks is None:
        return fail("One or more executors were not found.", 404)
    return jsonify(ok=True, tasks=tasks), 201


@worker_blueprint.get("/tasks")
@require_worker
def list_worker_tasks():
    with database(store().database) as connection:
        rows = connection.execute(
            f"""{TASK_QUERY} WHERE tasks.executor_id = ? AND executors.credential_version = ?
               AND executors.archived_at IS NULL ORDER BY tasks.id DESC""",
            (session["executor_id"], session.get("credential_version", 0)),
        ).fetchall()
    return jsonify(ok=True, tasks=[task_data(row) for row in rows])


def owned_task(connection: sqlite3.Connection, task_id: int):
    return connection.execute(
        f"""{TASK_QUERY} WHERE tasks.id = ? AND tasks.executor_id = ? AND executors.credential_version = ?
           AND executors.archived_at IS NULL""",
        (task_id, session["executor_id"], session.get("credential_version", 0)),
    ).fetchone()


def coverage_ranges(value) -> list[list[int]]:
    if not isinstance(value, list) or len(value) > MAX_PROGRESS_RANGES:
        raise InvalidInput(f"Send up to {MAX_PROGRESS_RANGES} coverage ranges.")
    for pair in value:
        if (
            not isinstance(pair, list)
            or len(pair) != 2
            or any(type(position) is not int for position in pair)
            or not 0 <= pair[0] < pair[1] <= COVERAGE_SCALE
        ):
            raise InvalidInput("Coverage ranges need increasing integer offsets from 0 to 10000.")
    return value


def merge_coverage(stored: list[list[int]], received: list[list[int]]) -> list[list[int]]:
    """Take the union of half-open ranges in the original work geometry's order."""
    merged: list[list[int]] = []
    for start, end in sorted(stored + received):
        if merged and start <= merged[-1][1]:
            merged[-1][1] = max(merged[-1][1], end)
        else:
            merged.append([start, end])
    return merged


def has_work_geometry(features: list[dict]) -> bool:
    for feature in features:
        properties = feature.get("properties") or {}
        if properties.get("kind") == "transfer" or properties.get("type") == "transfer":
            continue
        if feature["geometry"]["type"] in ("LineString", "MultiLineString", "Polygon", "MultiPolygon"):
            return True
    return False


@worker_blueprint.post("/tasks/<int:task_id>/progress")
@require_worker
def update_task_progress(task_id: int):
    if not 0 < task_id < 2**63:
        return fail("Task not found.", 404)
    data = payload()
    leg = data.get("leg")
    if leg not in ("outbound", "return"):
        return fail("Choose a valid task leg.")
    ranges = coverage_ranges(data.get("ranges"))
    column = "progress_outbound" if leg == "outbound" else "progress_return"

    with database(store().database, write=True) as connection:
        row = owned_task(connection, task_id)
        if row is None:
            return fail("Task not found.", 404)
        if row["status"] == "assigned":
            return fail("Start the task before reporting progress.", 409)
        if leg == "return" and (not row["round_trip"] or row["route_leg"] != "return"):
            return fail("Start the return leg before reporting its progress.", 409)
        if not has_work_geometry(json.loads(row["features"])):
            return fail("This task has no work geometry to measure.", 422)

        stored = json.loads(row[column])
        merged = merge_coverage(stored, ranges)
        if merged != stored:
            connection.execute(
                f"UPDATE tasks SET {column} = ?, updated_at = ? WHERE id = ?",
                (json.dumps(merged, separators=(",", ":")), now_utc(), task_id),
            )
            row = owned_task(connection, task_id)
    return jsonify(ok=True, task=task_data(row))


@worker_blueprint.post("/tasks/<int:task_id>/leg")
@require_worker
def update_task_leg(task_id: int):
    if payload().get("leg") != "return":
        return fail("Choose the return leg.")
    if not 0 < task_id < 2**63:
        return fail("Task not found.", 404)
    with database(store().database, write=True) as connection:
        row = owned_task(connection, task_id)
        if row is None:
            return fail("Task not found.", 404)
        if row["status"] != "in_progress" or not row["round_trip"]:
            return fail("Only an active round-trip task can start the return leg.", 409)
        if row["route_leg"] == "return":
            return jsonify(ok=True, task=task_data(row))
        connection.execute(
            "UPDATE tasks SET route_leg = 'return', updated_at = ? WHERE id = ?", (now_utc(), task_id)
        )
        row = owned_task(connection, task_id)
    return jsonify(ok=True, task=task_data(row))


@worker_blueprint.post("/tasks/<int:task_id>/status")
@require_worker
def update_task_status(task_id: int):
    status = payload().get("status")
    if status not in ("in_progress", "completed"):
        return fail("Choose an allowed task status.")
    if not 0 < task_id < 2**63:
        return fail("Task not found.", 404)
    with database(store().database, write=True) as connection:
        row = owned_task(connection, task_id)
        if row is None:
            return fail("Task not found.", 404)
        if row["status"] == status:
            return jsonify(ok=True, task=task_data(row))
        required_status = "assigned" if status == "in_progress" else "in_progress"
        if row["status"] != required_status:
            return fail("This task cannot move to the requested status.", 409)
        if status == "completed" and row["round_trip"] and row["route_leg"] != "return":
            return fail("Start the return leg before completing this round-trip task.", 409)
        timestamp = now_utc()
        started_at = timestamp if status == "in_progress" else row["started_at"]
        completed_at = timestamp if status == "completed" else None
        connection.execute(
            "UPDATE tasks SET status = ?, updated_at = ?, started_at = ?, completed_at = ? WHERE id = ?",
            (status, timestamp, started_at, completed_at, task_id),
        )
        row = owned_task(connection, task_id)
    return jsonify(ok=True, task=task_data(row))
