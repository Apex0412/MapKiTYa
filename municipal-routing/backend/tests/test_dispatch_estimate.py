import os
import tempfile
import unittest
from unittest.mock import Mock, patch

import requests
from flask import Flask
from shapely.geometry import LineString

import dispatch_estimate as estimate
from dispatch_api import register_dispatch_api
from utils import haversine_length


def line(*points):
    return {
        "type": "Feature", "properties": {},
        "geometry": {"type": "LineString", "coordinates": [list(point) for point in points]},
    }


def route_leg(seconds, feature):
    geometry = feature["geometry"]
    return {
        "duration": seconds, "distance": haversine_length(LineString(geometry["coordinates"])),
        "steps": [{"geometry": geometry}],
    }


FIRST = line((37.41, 54.96), (37.412, 54.961))
SECOND = line((37.42, 54.965), (37.423, 54.965))
THIRD = line((37.43, 54.97), (37.435, 54.975))


class EstimateTests(unittest.TestCase):
    def test_matched_work_transfers_and_same_reverse(self):
        response = {"routes": [{"legs": [
            route_leg(30, FIRST), {"duration": 50, "distance": 550}, route_leg(40, SECOND),
        ]}]}
        with patch.object(estimate, "osrm_json", return_value=response) as provider:
            result = estimate.estimate_time([FIRST, SECOND], True)
        self.assertEqual(result["work_basis"], "osrm")
        self.assertNotIn("work_speed_kmh", result)
        self.assertEqual(result["work_seconds"], 140)
        self.assertEqual(result["transfer_seconds"], 100)
        self.assertEqual(result["transfer_meters"], 1100)
        self.assertEqual(result["total_seconds"], 240)
        self.assertEqual(result["total_meters"], result["work_meters"] + 1100)
        provider.assert_called_once()
        service, points, parameters = provider.call_args.args
        self.assertEqual(service, "route")
        self.assertEqual(points, [
            "37.4100000,54.9600000", "37.4120000,54.9610000",
            "37.4200000,54.9650000", "37.4230000,54.9650000",
        ])
        self.assertEqual(parameters["steps"], "true")

    def test_detoured_geometry_gets_fallback_work_speed(self):
        wrong = line((37.42, 54.963), (37.423, 54.963))
        response = {"routes": [{"legs": [
            route_leg(30, FIRST), {"duration": 50, "distance": 550}, route_leg(50, wrong),
        ]}]}
        with patch.object(estimate, "osrm_json", return_value=response), patch.dict(os.environ, {"MAPKITYA_WORK_SPEED_KMH": "6"}):
            result = estimate.estimate_time([FIRST, SECOND], False)
        self.assertEqual(result["work_basis"], "mixed")
        self.assertEqual(result["work_speed_kmh"], 6)
        length = haversine_length(LineString(SECOND["geometry"]["coordinates"]))
        self.assertEqual(result["work_seconds"], round(30 + length * 0.6))

    def test_provider_table_recovers_independent_transfers(self):
        table = {"durations": [[40, 99], [88, 50]], "distances": [[400, 999], [888, 500]]}
        with patch.object(estimate, "osrm_json", side_effect=[estimate.EstimateUnavailable(), table]) as provider:
            result = estimate.estimate_time([FIRST, SECOND, THIRD], False)
        self.assertEqual(result["work_basis"], "working_speed")
        self.assertEqual(result["transfer_seconds"], 90)
        self.assertEqual(result["transfer_meters"], 900)
        service, _, parameters = provider.call_args.args
        self.assertEqual(service, "table")
        self.assertEqual(parameters["sources"], "0;2")
        self.assertEqual(parameters["destinations"], "1;3")

    def test_unavailable_transfer_never_uses_straight_line(self):
        missing_pair = {"durations": [[None]], "distances": [[None]]}
        with patch.object(estimate, "osrm_json", side_effect=[estimate.EstimateUnavailable(), missing_pair]):
            with self.assertRaisesRegex(estimate.EstimateUnavailable, "every transfer"):
                estimate.estimate_time([FIRST, SECOND], False)

    def test_shared_endpoint_needs_no_transfer_and_can_use_offline_work_speed(self):
        joined = line(*FIRST["geometry"]["coordinates"][-1:], (37.414, 54.962))
        with patch.object(estimate, "osrm_json", side_effect=estimate.EstimateUnavailable()) as provider:
            result = estimate.estimate_time([FIRST, joined], False)
        self.assertEqual(result["work_basis"], "working_speed")
        self.assertEqual(result["transfer_seconds"], 0)
        provider.assert_called_once()


class OsrmTransportTests(unittest.TestCase):
    def request_route(self):
        return estimate.osrm_json("route", ["37.4,55.0", "37.5,55.1"], {})

    def response_context(self, response):
        context = Mock()
        context.__enter__ = Mock(return_value=response)
        context.__exit__ = Mock(return_value=False)
        return context

    def test_tls_eof_retries_once_through_same_paced_https_endpoint(self):
        valid = Mock(status_code=200)
        valid.iter_content.return_value = [b'{"code":"Ok"}']
        eof = requests.exceptions.SSLError("UNEXPECTED_EOF_WHILE_READING")
        with patch.object(estimate, "await_osrm_slot") as pace, patch.object(
            estimate.requests, "get", side_effect=[eof, self.response_context(valid)]
        ) as send:
            self.assertEqual(self.request_route(), {"code": "Ok"})
        self.assertEqual(pace.call_count, 2)
        self.assertEqual(send.call_count, 2)
        first, second = send.call_args_list
        self.assertEqual(first.args, second.args)
        self.assertFalse(second.kwargs["allow_redirects"])
        self.assertTrue(second.kwargs.get("verify", True))

    def test_all_connection_errors_stop_after_two_attempts(self):
        with patch.object(estimate, "await_osrm_slot") as pace, patch.object(
            estimate.requests, "get", side_effect=requests.exceptions.ConnectionError("Connection reset")
        ) as send:
            with self.assertRaises(estimate.EstimateUnavailable):
                self.request_route()
        self.assertEqual(pace.call_count, 2)
        self.assertEqual(send.call_count, 2)

    def test_certificate_failure_and_redirect_are_not_retried(self):
        expired = requests.exceptions.SSLError("CERTIFICATE_VERIFY_FAILED: certificate has expired")
        redirected = self.response_context(Mock(status_code=302))
        with patch.object(estimate, "await_osrm_slot"):
            for failure in (expired, redirected):
                with self.subTest(failure=failure), patch.object(estimate.requests, "get", side_effect=[failure]) as send:
                    with self.assertRaises(estimate.EstimateUnavailable):
                        self.request_route()
                    send.assert_called_once()

    def test_invalid_payload_no_route_and_http_error_are_not_retried(self):
        valid_http = Mock(status_code=200)
        invalid_http = Mock(status_code=400)
        invalid_http.raise_for_status.side_effect = requests.HTTPError(response=invalid_http)
        with patch.object(estimate, "await_osrm_slot"):
            for response, body in ((valid_http, b"invalid"), (valid_http, b'{"code":"NoRoute"}'), (invalid_http, b"")):
                response.iter_content.return_value = [body]
                with patch.object(estimate.requests, "get", return_value=self.response_context(response)) as send:
                    with self.assertRaises(estimate.EstimateUnavailable):
                        self.request_route()
                    send.assert_called_once()


class EstimateApiTests(unittest.TestCase):
    def test_estimate_requires_dispatcher_does_not_store_task_and_has_no_route(self):
        with tempfile.TemporaryDirectory() as state, patch.dict(os.environ, {
            "MAPKITYA_DISPATCH_STATE_DIR": state,
            "MAPKITYA_DISPATCH_DB": os.path.join(state, "test.sqlite"),
            "MAPKITYA_DISPATCH_PASSWORD": "test-dispatcher-only",
        }):
            app = Flask(__name__)
            register_dispatch_api(app)
            dispatcher = app.test_client()
            draft = {"features": [FIRST, SECOND], "round_trip": False}
            response = {"routes": [{"legs": [
                route_leg(30, FIRST), {"duration": 50, "distance": 550}, route_leg(40, SECOND),
            ]}]}
            with patch.object(estimate, "osrm_json", return_value=response) as provider:
                self.assertEqual(dispatcher.post("/api/dispatch/estimate", json=draft).status_code, 401)
                login = dispatcher.post("/api/dispatch/login", json={"password": "test-dispatcher-only"})
                self.assertEqual(login.status_code, 200)
                blocked = dispatcher.post("/api/dispatch/estimate", json=draft, headers={"Origin": "http://other.test"})
                self.assertEqual(blocked.status_code, 403)
                executor = dispatcher.post("/api/dispatch/executors", json={"name": "Worker"})
                worker = app.test_client()
                worker.post("/api/worker/login", json={"code": executor.json["code"]})
                self.assertEqual(worker.post("/api/dispatch/estimate", json=draft).status_code, 403)
                self.assertEqual(dispatcher.post("/api/dispatch/estimate", json={"features": []}).status_code, 422)
                self.assertEqual(dispatcher.post("/api/dispatch/estimate", json={**draft, "round_trip": 1}).status_code, 400)
                solved = dispatcher.post("/api/dispatch/estimate", json=draft)
                self.assertEqual(solved.status_code, 200)
                self.assertEqual(solved.json["estimate"]["work_seconds"], 70)
                self.assertNotIn("route", solved.json)
                provider.assert_called_once()
                self.assertEqual(dispatcher.get("/api/dispatch/tasks").json["tasks"], [])
            with patch.object(estimate, "osrm_json", side_effect=estimate.EstimateUnavailable()):
                failed = dispatcher.post("/api/dispatch/estimate", json=draft)
                self.assertEqual(failed.status_code, 503)
                self.assertFalse(failed.json["ok"])


if __name__ == "__main__":
    unittest.main()
