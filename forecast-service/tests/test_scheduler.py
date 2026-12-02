"""
tests/test_scheduler.py

Unit tests for forecast-service scheduler lifecycle and date handling.
Updated to match the new per-trip partial-failure tracking API in
app/scheduler_jobs.py.
"""

import importlib
import os
import sys
import types
import unittest
from datetime import datetime, timedelta
from pathlib import Path
from unittest.mock import MagicMock, patch, call

SERVICE_ROOT = Path(__file__).resolve().parents[1]
if str(SERVICE_ROOT) not in sys.path:
    sys.path.insert(0, str(SERVICE_ROOT))


def _ensure_stub_modules():
    """Provide lightweight stubs only when third-party deps aren't installed locally."""
    if "apscheduler" not in sys.modules:
        try:
            import apscheduler  # noqa: F401
        except ImportError:
            apscheduler_mod = types.ModuleType("apscheduler")
            schedulers_mod = types.ModuleType("apscheduler.schedulers")
            bg_mod = types.ModuleType("apscheduler.schedulers.background")
            triggers_mod = types.ModuleType("apscheduler.triggers")
            cron_mod = types.ModuleType("apscheduler.triggers.cron")

            class FakeBackgroundScheduler:
                instances = []

                def __init__(self, timezone=None):
                    self.timezone = timezone
                    self.running = False
                    self._jobs = {}
                    FakeBackgroundScheduler.instances.append(self)

                def add_job(self, func, trigger=None, id=None, **kwargs):
                    self._jobs[id] = {"func": func, "trigger": trigger, "kwargs": kwargs}

                def get_jobs(self):
                    return list(self._jobs.values())

                def start(self):
                    self.running = True

                def shutdown(self, wait=False):
                    self.running = False

            class FakeCronTrigger:
                def __init__(self, **kwargs):
                    self.kwargs = kwargs

            bg_mod.BackgroundScheduler = FakeBackgroundScheduler
            cron_mod.CronTrigger = FakeCronTrigger
            sys.modules["apscheduler"] = apscheduler_mod
            sys.modules["apscheduler.schedulers"] = schedulers_mod
            sys.modules["apscheduler.schedulers.background"] = bg_mod
            sys.modules["apscheduler.triggers"] = triggers_mod
            sys.modules["apscheduler.triggers.cron"] = cron_mod

    for mod_name, attrs in [
        ("app.timetable_generator", {"generate_daily_trip_proposals": MagicMock(return_value=[]),
                                     "TripProposal": None}),
        ("app.schedule_client", {"submit_proposal": MagicMock(return_value={"id": "1"})}),
        ("app.db", {"get_db": MagicMock()}),
    ]:
        if mod_name not in sys.modules:
            try:
                importlib.import_module(mod_name)
            except ImportError:
                stub = types.ModuleType(mod_name)
                for k, v in attrs.items():
                    setattr(stub, k, v)
                sys.modules[mod_name] = stub


_ensure_stub_modules()

from app import scheduler_jobs, self_scheduler  # noqa: E402


def _make_trip(code, start_minutes=600):
    """Create a minimal TripProposal-like namespace for testing."""
    return types.SimpleNamespace(
        trip_code=code,
        route_name="Aluva to Thrippunithura",
        start_time="10:00 AM",
        end_time="10:45 AM",
        start_minutes=start_minutes,
        notes="",
    )


# ===========================================================================
# Self-scheduler lifecycle tests
# ===========================================================================

class SelfSchedulerTests(unittest.TestCase):
    def tearDown(self):
        self_scheduler.stop()
        os.environ.pop("ENABLE_SELF_SCHEDULER", None)

    def test_start_is_idempotent_and_stop_resets_cleanly(self):
        self_scheduler.stop()
        started_first = self_scheduler.start()
        self.assertTrue(started_first)
        self.assertTrue(self_scheduler.is_running())

        first_ref = self_scheduler._scheduler
        started_second = self_scheduler.start()
        self.assertFalse(started_second)
        self.assertIs(self_scheduler._scheduler, first_ref)

        self_scheduler.stop()
        self.assertFalse(self_scheduler.is_running())
        self.assertIsNone(self_scheduler._scheduler)

        started_after_restart = self_scheduler.start()
        self.assertTrue(started_after_restart)
        self.assertTrue(self_scheduler.is_running())
        self.assertIsNot(self_scheduler._scheduler, first_ref)

    def test_disabled_via_env_var(self):
        os.environ["ENABLE_SELF_SCHEDULER"] = "false"
        self.assertFalse(self_scheduler.start())
        self.assertFalse(self_scheduler.is_running())

    def test_duplicate_start_does_not_add_second_job(self):
        """Calling start() twice must not register duplicate scheduler jobs."""
        self_scheduler.stop()
        self_scheduler.start()
        scheduler_before = self_scheduler._scheduler
        job_count_before = len(scheduler_before.get_jobs())

        self_scheduler.start()  # second call — must be a no-op
        self.assertIs(self_scheduler._scheduler, scheduler_before)
        self.assertEqual(len(self_scheduler._scheduler.get_jobs()), job_count_before)


# ===========================================================================
# Date targeting tests
# ===========================================================================

class SchedulerJobsDateTests(unittest.TestCase):

    def _make_empty_batch(self):
        """Return a mock DB where _get_batch returns None (no prior run)."""
        mock_db = MagicMock()
        mock_db.submitted_batches.find_one.return_value = None
        return mock_db

    def test_nightly_targets_two_days_ahead_ist(self):
        fixed_now = datetime(2026, 8, 10, 23, 0, 0, tzinfo=scheduler_jobs.IST_TZ)
        mock_db = self._make_empty_batch()

        with (
            patch.object(scheduler_jobs, "_now_ist", return_value=fixed_now),
            patch.object(scheduler_jobs, "get_db", return_value=mock_db),
            patch.object(scheduler_jobs, "generate_daily_trip_proposals", return_value=[]) as gen_mock,
        ):
            res = scheduler_jobs.generate_nightly_schedule()

        self.assertEqual(res["service_date"], "2026-08-12")
        gen_mock.assert_called_once_with(
            "2026-08-12", weather="Clear", is_holiday=False, special_event=False
        )

    def test_reforecast_targets_today_ist_and_filters_past_trips(self):
        fixed_now = datetime(2026, 8, 10, 14, 30, 0, tzinfo=scheduler_jobs.IST_TZ)
        past_trip   = _make_trip("T-PAST",   start_minutes=14 * 60)
        future_trip = _make_trip("T-FUTURE", start_minutes=15 * 60)
        mock_db = self._make_empty_batch()

        with (
            patch.object(scheduler_jobs, "_now_ist", return_value=fixed_now),
            patch.object(scheduler_jobs, "get_db", return_value=mock_db),
            patch.object(scheduler_jobs, "generate_daily_trip_proposals",
                         return_value=[past_trip, future_trip]),
            patch.object(scheduler_jobs, "submit_proposal",
                         return_value={"id": "t1"}) as submit_mock,
        ):
            res = scheduler_jobs.reforecast_midday(reason="weather_change", weather="Rainy")

        self.assertEqual(res["service_date"], "2026-08-10")
        self.assertEqual(res["trips_submitted"], 1)
        # Only the future trip should have been submitted.
        submit_mock.assert_called_once_with(
            future_trip, "2026-08-10", source=scheduler_jobs.SOURCE_REFORECAST
        )


# ===========================================================================
# Partial-failure and retry tests
# ===========================================================================

class PartialFailureTests(unittest.TestCase):
    """
    Verify that a partially-failed nightly batch:
      - Is NOT marked complete.
      - Records per-trip outcomes in MongoDB.
      - On re-run, only retries the failed trips.
      - Marks the batch complete only when all trips succeed.
    """

    def _mock_db_no_prior(self):
        db = MagicMock()
        db.submitted_batches.find_one.return_value = None
        return db

    def test_partial_failure_batch_marked_partial_not_complete(self):
        trip_ok   = _make_trip("T-OK")
        trip_fail = _make_trip("T-FAIL")

        def _submit(trip, service_date, source):
            # T-OK succeeds; T-FAIL fails.
            return {"id": "x"} if trip.trip_code == "T-OK" else None

        mock_db = self._mock_db_no_prior()
        fixed_now = datetime(2026, 8, 10, 23, 0, 0, tzinfo=scheduler_jobs.IST_TZ)

        with (
            patch.object(scheduler_jobs, "_now_ist", return_value=fixed_now),
            patch.object(scheduler_jobs, "get_db", return_value=mock_db),
            patch.object(scheduler_jobs, "generate_daily_trip_proposals",
                         return_value=[trip_ok, trip_fail]),
            patch.object(scheduler_jobs, "submit_proposal", side_effect=_submit),
        ):
            result = scheduler_jobs.generate_nightly_schedule()

        self.assertEqual(result["trips_submitted"], 1)
        self.assertEqual(result["trips_failed"],    1)
        # Batch status must NOT be "complete" when any trip failed.
        self.assertNotEqual(result["status"], scheduler_jobs.BATCH_STATUS_COMPLETE)
        self.assertEqual(result["status"], scheduler_jobs.BATCH_STATUS_PARTIAL)

    def test_retry_only_submits_failed_trips(self):
        trip_ok   = _make_trip("T-OK")
        trip_fail = _make_trip("T-FAIL")

        # Simulate a prior run that left T-OK as "ok" and T-FAIL as "failed".
        prior_state = {
            "T-OK":   {"status": "ok",     "error": None},
            "T-FAIL": {"status": "failed", "error": "submit_proposal returned None"},
        }
        prior_batch = {
            "service_date":    "2026-08-12",
            "batch_tag":       "NIGHTLY",
            "status":          scheduler_jobs.BATCH_STATUS_PARTIAL,
            "submitted_trips": prior_state,
        }

        mock_db = MagicMock()
        mock_db.submitted_batches.find_one.return_value = prior_batch

        fixed_now = datetime(2026, 8, 10, 23, 0, 0, tzinfo=scheduler_jobs.IST_TZ)

        with (
            patch.object(scheduler_jobs, "_now_ist", return_value=fixed_now),
            patch.object(scheduler_jobs, "get_db", return_value=mock_db),
            patch.object(scheduler_jobs, "generate_daily_trip_proposals",
                         return_value=[trip_ok, trip_fail]),
            patch.object(scheduler_jobs, "submit_proposal",
                         return_value={"id": "y"}) as submit_mock,
        ):
            result = scheduler_jobs.generate_nightly_schedule()

        # Only T-FAIL should have been submitted (T-OK was already "ok").
        submitted_codes = [c[0][0].trip_code for c in submit_mock.call_args_list]
        self.assertNotIn("T-OK",   submitted_codes,
                         "T-OK was already ok and must not be resubmitted")
        self.assertIn("T-FAIL", submitted_codes,
                      "T-FAIL was failed and must be retried")

        self.assertEqual(result["trips_submitted"], 2)  # 1 prior ok + 1 newly ok
        self.assertEqual(result["trips_failed"],    0)
        self.assertEqual(result["status"], scheduler_jobs.BATCH_STATUS_COMPLETE)

    def test_complete_batch_is_skipped_entirely(self):
        """A fully-complete batch must not be resubmitted at all."""
        complete_batch = {
            "service_date":    "2026-08-12",
            "batch_tag":       "NIGHTLY",
            "status":          scheduler_jobs.BATCH_STATUS_COMPLETE,
            "submitted_trips": {
                "T-A": {"status": "ok", "error": None},
                "T-B": {"status": "ok", "error": None},
            },
        }
        mock_db = MagicMock()
        mock_db.submitted_batches.find_one.return_value = complete_batch

        fixed_now = datetime(2026, 8, 10, 23, 0, 0, tzinfo=scheduler_jobs.IST_TZ)

        with (
            patch.object(scheduler_jobs, "_now_ist", return_value=fixed_now),
            patch.object(scheduler_jobs, "get_db", return_value=mock_db),
            patch.object(scheduler_jobs, "generate_daily_trip_proposals") as gen_mock,
            patch.object(scheduler_jobs, "submit_proposal") as submit_mock,
        ):
            result = scheduler_jobs.generate_nightly_schedule()

        self.assertEqual(result["status"], "skipped_duplicate")
        gen_mock.assert_not_called()
        submit_mock.assert_not_called()

    def test_reforecast_duplicate_protection(self):
        """A fully-complete reforecast batch for the same reason must not re-submit."""
        complete_batch = {
            "service_date":    "2026-08-10",
            "batch_tag":       "REFORECAST:weather_change",
            "status":          scheduler_jobs.BATCH_STATUS_COMPLETE,
            "submitted_trips": {"T-X": {"status": "ok", "error": None}},
        }
        mock_db = MagicMock()
        mock_db.submitted_batches.find_one.return_value = complete_batch

        fixed_now = datetime(2026, 8, 10, 14, 30, 0, tzinfo=scheduler_jobs.IST_TZ)

        with (
            patch.object(scheduler_jobs, "_now_ist", return_value=fixed_now),
            patch.object(scheduler_jobs, "get_db", return_value=mock_db),
            patch.object(scheduler_jobs, "generate_daily_trip_proposals") as gen_mock,
            patch.object(scheduler_jobs, "submit_proposal") as submit_mock,
        ):
            result = scheduler_jobs.reforecast_midday(reason="weather_change")

        self.assertEqual(result["status"], "skipped_duplicate")
        gen_mock.assert_not_called()
        submit_mock.assert_not_called()

    def test_reforecast_partial_retries_only_failed(self):
        """A partially-failed reforecast retries only the failed trips."""
        trip_ok   = _make_trip("T-OK",   start_minutes=15 * 60)
        trip_fail = _make_trip("T-FAIL", start_minutes=16 * 60)

        prior_state = {
            "T-OK":   {"status": "ok",     "error": None},
            "T-FAIL": {"status": "failed", "error": "submit_proposal returned None"},
        }
        prior_batch = {
            "service_date":    "2026-08-10",
            "batch_tag":       "REFORECAST:incident:INC-001",
            "status":          scheduler_jobs.BATCH_STATUS_PARTIAL,
            "submitted_trips": prior_state,
        }
        mock_db = MagicMock()
        mock_db.submitted_batches.find_one.return_value = prior_batch

        fixed_now = datetime(2026, 8, 10, 14, 0, 0, tzinfo=scheduler_jobs.IST_TZ)

        with (
            patch.object(scheduler_jobs, "_now_ist", return_value=fixed_now),
            patch.object(scheduler_jobs, "get_db", return_value=mock_db),
            patch.object(scheduler_jobs, "generate_daily_trip_proposals",
                         return_value=[trip_ok, trip_fail]),
            patch.object(scheduler_jobs, "submit_proposal",
                         return_value={"id": "z"}) as submit_mock,
        ):
            result = scheduler_jobs.reforecast_midday(reason="incident:INC-001")

        submitted_codes = [c[0][0].trip_code for c in submit_mock.call_args_list]
        self.assertNotIn("T-OK",   submitted_codes)
        self.assertIn("T-FAIL", submitted_codes)
        self.assertEqual(result["status"], scheduler_jobs.BATCH_STATUS_COMPLETE)


# ===========================================================================
# Internal auth header tests
# ===========================================================================

class ScheduleClientAuthTests(unittest.TestCase):
    """
    Verify that schedule_client.submit_proposal sends the correct
    X-Gateway-Secret header and that the value matches what schedule-service
    would validate.

    These tests patch 'requests' at the module level because the local Python
    environment may not have it installed — the stub makes them self-contained.
    """

    def setUp(self):
        """Ensure app.schedule_client and requests are importable (stub if needed)."""
        import sys, types

        # Stub 'requests' if not installed so the auth tests run anywhere.
        if "requests" not in sys.modules:
            req_stub = types.ModuleType("requests")

            class _FakeResponse:
                status_code = 200
                def json(self): return {"id": "stub"}
                def raise_for_status(self): pass

            class _FakeExceptions:
                class RequestException(Exception): pass
                class HTTPError(RequestException): pass
                class Timeout(RequestException): pass
                class ConnectionError(RequestException): pass

            req_stub.post = MagicMock(return_value=_FakeResponse())
            req_stub.RequestException   = _FakeExceptions.RequestException
            req_stub.exceptions         = _FakeExceptions
            sys.modules["requests"]     = req_stub

        # Force a fresh import of schedule_client so it picks up the stub.
        import importlib
        if "app.schedule_client" in sys.modules:
            # Re-import to reload module-level constants with current env.
            importlib.reload(sys.modules["app.schedule_client"])
        else:
            try:
                importlib.import_module("app.schedule_client")
            except ImportError:
                pass

    def _get_sc(self):
        import app.schedule_client as sc
        return sc

    def test_header_sent_when_secret_configured(self):
        """submit_proposal must include X-Gateway-Secret when the secret is non-empty."""
        sc = self._get_sc()
        sc.GATEWAY_INTERNAL_SECRET = "test-secret-abc"

        trip = _make_trip("T-AUTH")
        captured = {}

        def fake_post(url, json=None, headers=None, timeout=None):
            captured["headers"] = dict(headers or {})
            resp = MagicMock()
            resp.status_code = 200
            resp.json.return_value = {"id": "ok"}
            resp.raise_for_status = MagicMock()
            return resp

        import sys
        sys.modules["requests"].post = fake_post

        sc.submit_proposal(trip, "2026-08-12", source="AI_FORECAST")

        self.assertIn("X-Gateway-Secret", captured.get("headers", {}),
                      "X-Gateway-Secret header must be sent when GATEWAY_INTERNAL_SECRET is set")
        self.assertEqual(captured["headers"]["X-Gateway-Secret"], "test-secret-abc")

    def test_header_omitted_when_secret_empty(self):
        """When GATEWAY_INTERNAL_SECRET is empty, the header must not be sent."""
        sc = self._get_sc()
        sc.GATEWAY_INTERNAL_SECRET = ""

        trip = _make_trip("T-NO-AUTH")
        captured = {}

        def fake_post(url, json=None, headers=None, timeout=None):
            captured["headers"] = dict(headers or {})
            resp = MagicMock()
            resp.status_code = 200
            resp.json.return_value = {"id": "ok"}
            resp.raise_for_status = MagicMock()
            return resp

        import sys
        sys.modules["requests"].post = fake_post

        sc.submit_proposal(trip, "2026-08-12", source="AI_FORECAST")

        self.assertNotIn("X-Gateway-Secret", captured.get("headers", {}),
                         "X-Gateway-Secret must not be sent when GATEWAY_INTERNAL_SECRET is empty")

    def test_wrong_secret_causes_non_success_and_returns_none(self):
        """
        submit_proposal must return None when schedule-service responds with
        an error status (simulating wrong-secret 401). It must NOT raise.
        """
        sc = self._get_sc()
        sc.GATEWAY_INTERNAL_SECRET = "wrong-secret"

        trip = _make_trip("T-BAD-AUTH")
        import sys
        req_mod = sys.modules["requests"]

        def fake_post(url, json=None, headers=None, timeout=None):
            resp = MagicMock()
            resp.status_code = 401
            resp.raise_for_status.side_effect = req_mod.exceptions.HTTPError("401 Unauthorized")
            return resp

        req_mod.post = fake_post

        result = sc.submit_proposal(trip, "2026-08-12", source="AI_FORECAST")

        self.assertIsNone(result,
                          "A 401 from schedule-service must result in None, not an exception")

    def test_timeout_returns_none_not_exception(self):
        """A network timeout must result in None — the batch should continue."""
        sc = self._get_sc()
        sc.GATEWAY_INTERNAL_SECRET = "test-secret"

        trip = _make_trip("T-TIMEOUT")
        import sys
        req_mod = sys.modules["requests"]

        def fake_post_timeout(url, json=None, headers=None, timeout=None):
            raise req_mod.exceptions.Timeout("timed out")

        req_mod.post = fake_post_timeout

        result = sc.submit_proposal(trip, "2026-08-12", source="AI_FORECAST")

        self.assertIsNone(result,
                          "A timeout must result in None, not a raised exception")


if __name__ == "__main__":
    unittest.main()
