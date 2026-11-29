"""Unit tests for forecast-service scheduler lifecycle and date handling."""

import importlib
import os
import sys
import types
import unittest
from datetime import datetime, timedelta
from pathlib import Path
from unittest.mock import MagicMock, patch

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
                    self.jobs = {}
                    FakeBackgroundScheduler.instances.append(self)

                def add_job(self, func, trigger=None, id=None, **kwargs):
                    self.jobs[id] = {"func": func, "trigger": trigger, "kwargs": kwargs}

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
        ("app.timetable_generator", {"generate_daily_trip_proposals": MagicMock(return_value=[])}),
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


class SchedulerJobsDateTests(unittest.TestCase):
    def test_nightly_targets_two_days_ahead_ist(self):
        fixed_now = datetime(2026, 8, 10, 23, 0, 0, tzinfo=scheduler_jobs.IST_TZ)
        with (
            patch.object(scheduler_jobs, "_now_ist", return_value=fixed_now),
            patch.object(scheduler_jobs, "_already_submitted", return_value=False),
            patch.object(scheduler_jobs, "generate_daily_trip_proposals", return_value=[]) as gen_mock,
            patch.object(scheduler_jobs, "_record_submission_batch"),
        ):
            res = scheduler_jobs.generate_nightly_schedule()

        self.assertEqual(res["service_date"], "2026-08-12")
        gen_mock.assert_called_once_with(
            "2026-08-12", weather="Clear", is_holiday=False, special_event=False
        )

    def test_reforecast_targets_today_ist_and_filters_past_trips(self):
        fixed_now = datetime(2026, 8, 10, 14, 30, 0, tzinfo=scheduler_jobs.IST_TZ)
        past_trip = types.SimpleNamespace(start_minutes=14 * 60)
        future_trip = types.SimpleNamespace(start_minutes=15 * 60)

        with (
            patch.object(scheduler_jobs, "_now_ist", return_value=fixed_now),
            patch.object(scheduler_jobs, "generate_daily_trip_proposals", return_value=[past_trip, future_trip]),
            patch.object(scheduler_jobs, "submit_proposal", return_value={"id": "t1"}) as submit_mock,
            patch.object(scheduler_jobs, "_record_submission_batch"),
        ):
            res = scheduler_jobs.reforecast_midday(reason="weather_change", weather="Rainy")

        self.assertEqual(res["service_date"], "2026-08-10")
        self.assertEqual(res["trips_submitted"], 1)
        submit_mock.assert_called_once_with(future_trip, "2026-08-10", source=scheduler_jobs.SOURCE_REFORECAST)


if __name__ == "__main__":
    unittest.main()
