import hmac
import os
import secrets
import sqlite3
import tempfile
import unittest
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing
from pathlib import Path
from unittest.mock import patch

from flask import Flask
from werkzeug.security import check_password_hash

from dispatch_api import SCHEMA, register_dispatch_api


MASTER_PASSWORD = "isolated-dispatch-password"
WORKER_PASSWORD = "isolated-worker-password"
REPLACEMENT_PASSWORD = "isolated-new-worker-password"


class DispatchAccountTests(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.state = Path(temporary.name)
        self.database = self.state / "dispatch.sqlite3"
        self.next_address = 1
        environment = patch.dict(os.environ, {
            "MAPKITYA_DISPATCH_DB": str(self.database),
            "MAPKITYA_DISPATCH_STATE_DIR": str(self.state),
            "MAPKITYA_DISPATCH_PASSWORD": MASTER_PASSWORD,
            "MAPKITYA_DISPATCH_USERNAME": "Center.Admin",
            "MAPKITYA_DISPATCH_SECURE_COOKIE": "",
        })
        environment.start()
        self.addCleanup(environment.stop)

    def app(self):
        app = Flask(__name__)
        register_dispatch_api(app)
        app.testing = True
        return app

    def client(self, app):
        client = app.test_client()
        client.environ_base["REMOTE_ADDR"] = f"127.0.0.{self.next_address}"
        self.next_address += 1
        return client

    def dispatcher(self, app):
        client = self.client(app)
        response = client.post("/api/dispatch/login", json={"password": MASTER_PASSWORD})
        self.assertEqual(response.status_code, 200)
        self.assertEqual(response.json["username"], "center.admin")
        return client

    def test_generated_credentials_are_returned_once_and_scoped_to_the_worker(self):
        app = self.app()
        dispatcher = self.dispatcher(app)
        self.assertEqual(dispatcher.get("/api/worker/profile").status_code, 403)
        created = dispatcher.post("/api/dispatch/executors", json={"name": "Worker", "username": "Crew.One"})
        self.assertEqual(created.status_code, 201)
        self.assertGreaterEqual(len(created.json["temporary_password"]), 16)
        executor = created.json["executor"]
        self.assertEqual(executor, {"id": 1, "name": "Worker", "username": "crew.one", "credential_mode": "password"})
        password = created.json["temporary_password"]
        with closing(sqlite3.connect(self.database)) as connection:
            stored = connection.execute("SELECT password_hash FROM executors WHERE id = 1").fetchone()[0]
        self.assertTrue(stored.startswith("scrypt:32768:8:3$"))
        self.assertTrue(check_password_hash(stored, password))
        self.assertEqual(dispatcher.get("/api/dispatch/executors").json["executors"], [executor])
        worker = self.client(app)
        bad_login = worker.post("/api/worker/login", json={"username": "crew.one", "password": "wrong-password"})
        unknown = worker.post("/api/worker/login", json={"username": "nobody", "password": "wrong-password"})
        self.assertEqual(bad_login.status_code, 401)
        self.assertEqual(unknown.status_code, 401)
        self.assertEqual(bad_login.json, unknown.json)
        login = worker.post("/api/worker/login", json={"username": "CREW.ONE", "password": password})
        self.assertTrue(login.json["authenticated"])
        self.assertNotIn("Secure", login.headers["Set-Cookie"])
        self.assertIn("HttpOnly", login.headers["Set-Cookie"])
        self.assertEqual(worker.get("/api/worker/profile").json["profile"], executor)
        self.assertEqual(worker.get("/api/dispatch/executors").status_code, 403)

    def test_migration_preserves_old_sessions_and_code_until_password_enrolment(self):
        secret = secrets.token_bytes(32)
        (self.state / "session-secret").write_text(secret.hex(), encoding="utf-8")
        code = "ABCDE234FGH5"
        digest = hmac.digest(secret, f"worker\0{code}".encode(), "sha256")
        with closing(sqlite3.connect(self.database)) as connection, connection:
            connection.executescript(SCHEMA)
            connection.execute("INSERT INTO executors (id, name, code_digest) VALUES (73, 'Legacy', ?)", (digest,))
            connection.execute(
                """INSERT INTO tasks (id, executor_id, title, instructions, features, status, created_at, updated_at)
                   VALUES (12, 73, 'Existing assignment', '', '[]', 'assigned', 'initial', 'initial')""",
            )
        old_app = Flask("legacy")
        old_app.secret_key = secret
        old_app.config["SESSION_COOKIE_NAME"] = "mapkitya_dispatch"
        previous_client = self.client(old_app)
        with previous_client.session_transaction() as old_session:
            old_session.update(role="worker", executor_id=73, name="Legacy")
        old_cookie = previous_client.get_cookie("mapkitya_dispatch").value

        app = self.app()
        original = self.client(app)
        original.set_cookie("mapkitya_dispatch", old_cookie)
        self.assertEqual(original.get("/api/worker/tasks").json["tasks"][0]["id"], 12)
        dispatcher = self.dispatcher(app)
        renamed = dispatcher.patch("/api/dispatch/executors/73", json={"username": "legacy.worker"})
        self.assertEqual(renamed.json["executor"]["credential_mode"], "code")
        another = self.client(app)
        self.assertEqual(another.post("/api/worker/login", json={"code": "abcd-e234-fgh5"}).status_code, 200)

        result = original.patch("/api/worker/profile", json={"password": WORKER_PASSWORD, "current_code": code})
        self.assertEqual(result.status_code, 200)
        self.assertEqual(result.json["profile"]["credential_mode"], "password")
        current_session = original.get("/api/worker/session")
        stale_session = another.get("/api/worker/session")
        self.assertTrue(current_session.json["authenticated"])
        self.assertFalse(stale_session.json["authenticated"])
        self.assertNotIn("Set-Cookie", current_session.headers)
        self.assertNotIn("Set-Cookie", stale_session.headers)
        stale_task_list = another.get("/api/worker/tasks")
        self.assertEqual(stale_task_list.status_code, 401)
        self.assertNotIn("Set-Cookie", stale_task_list.headers)
        self.assertEqual(another.post("/api/worker/login", json={"code": code}).status_code, 401)
        success = another.post("/api/worker/login", json={"username": "legacy.worker", "password": WORKER_PASSWORD})
        self.assertTrue(success.json["authenticated"])
        self.assertEqual(another.get("/api/worker/tasks").json["tasks"][0]["id"], 12)

    def test_password_reset_invalidates_worker_cookie_and_archive_preserves_history(self):
        app = self.app()
        dispatcher = self.dispatcher(app)
        created = dispatcher.post("/api/dispatch/executors", json={
            "name": "First worker", "username": "crew.first", "password": WORKER_PASSWORD,
        }).json
        self.assertNotIn("temporary_password", created)
        first = created["executor"]["id"]
        replacement = dispatcher.post("/api/dispatch/executors", json={"name": "Replacement"}).json["executor"]["id"]
        task = dispatcher.post("/api/dispatch/tasks", json={"executor_id": first, "title": "Keep history"}).json["task"]
        worker = self.client(app)
        self.assertEqual(worker.post("/api/worker/login", json={"username": "crew.first", "password": WORKER_PASSWORD}).status_code, 200)
        rejected = worker.patch("/api/worker/profile", json={"password": REPLACEMENT_PASSWORD, "current_password": "wrong"})
        self.assertEqual(rejected.status_code, 401)
        self.assertEqual(rejected.json["error_code"], "current_credential_incorrect")
        self.assertTrue(worker.get("/api/worker/session").json["authenticated"])
        reset = dispatcher.patch(f"/api/dispatch/executors/{first}", json={"reset_password": True})
        self.assertGreaterEqual(len(reset.json["temporary_password"]), 16)
        self.assertEqual(worker.get("/api/worker/tasks").status_code, 401)
        self.assertEqual(worker.post("/api/worker/login", json={"username": "crew.first", "password": WORKER_PASSWORD}).status_code, 401)
        login = worker.post("/api/worker/login", json={"username": "crew.first", "password": reset.json["temporary_password"]})
        self.assertTrue(login.json["authenticated"])
        self.assertEqual(dispatcher.delete(f"/api/dispatch/executors/{first}").status_code, 409)
        archived = dispatcher.delete(f"/api/dispatch/executors/{first}", json={"replacement_id": replacement})
        self.assertEqual(archived.json["reassigned_count"], 1)
        self.assertEqual(worker.get("/api/worker/profile").status_code, 401)
        result = dispatcher.get("/api/dispatch/tasks").json["tasks"][0]
        self.assertEqual((result["id"], result["executor_id"]), (task["id"], replacement))

    def test_case_insensitive_username_is_unique_and_dispatcher_login_is_reserved(self):
        app = self.app()
        first, second = self.dispatcher(app), self.dispatcher(app)
        reserved = first.post("/api/dispatch/executors", json={"name": "Worker", "username": "CENTER.ADMIN"})
        self.assertEqual(reserved.status_code, 400)
        with ThreadPoolExecutor(max_workers=2) as pool:
            responses = [
                pool.submit(client.post, "/api/dispatch/executors", json={"name": "Worker", "username": username})
                for client, username in ((first, "Crew.Shared"), (second, "CREW.SHARED"))
            ]
            self.assertEqual(sorted(response.result().status_code for response in responses), [201, 409])

    def test_https_cookie_flag_and_existing_cross_origin_checks(self):
        with patch.dict(os.environ, {"MAPKITYA_DISPATCH_SECURE_COOKIE": "1"}):
            app = self.app()
        client = self.client(app)
        login = client.post("/api/dispatch/login", base_url="https://localhost", json={
            "username": "CENTER.ADMIN", "password": MASTER_PASSWORD,
        })
        self.assertEqual(login.status_code, 200)
        self.assertIn("Secure", login.headers["Set-Cookie"])
        self.assertIn("SameSite=Strict", login.headers["Set-Cookie"])
        denied = client.post("/api/dispatch/executors", base_url="https://localhost", headers={
            "Origin": "https://another-origin.example",
        }, json={"name": "Worker"})
        self.assertEqual(denied.status_code, 403)
