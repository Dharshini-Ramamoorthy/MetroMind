"""
app/self_scheduler.py

Runs the nightly job automatically, inside this process, on a fixed
schedule - no external cron, no Windows Task Scheduler entry, nothing
extra to remember to start. As long as forecast-service itself is
running, the nightly proposal job will fire.

The nightly job (see scheduler_jobs.generate_nightly_schedule) always
drafts the service date TWO days ahead of whenever it runs - the 2-day
lead time itself lives there, not here; this module is only responsible
for making sure it fires once every day at a fixed hour.

Deliberately does NOT self-schedule reforecast_midday() the same way:
that job is triggered by an *event* (a weather change or an incident
being flagged), not a fixed time of day, so it stays reachable only via
POST /api/v1/forecast/reforecast, called from wherever those events
already originate (e.g. the Disruption Simulator page). A fixed-interval
re-forecast would fire even when nothing has actually changed.

Uses APScheduler's BackgroundScheduler, which runs its jobs on a thread
inside the same process as the FastAPI app - it stops the moment the
service stops, and needs no separate process, service, or OS-level
scheduler to exist.
"""

import atexit
import logging
import os
import threading
from typing import Optional
from apscheduler.schedulers.background import BackgroundScheduler
from apscheduler.triggers.cron import CronTrigger

from app.scheduler_jobs import generate_nightly_schedule

log = logging.getLogger("forecast-service.self_scheduler")

NIGHTLY_HOUR = 23
NIGHTLY_MINUTE = 0
JOB_ID = "nightly_schedule_generation"

_scheduler_lock = threading.Lock()
_scheduler: Optional[BackgroundScheduler] = None
_atexit_registered = False


def _run_nightly_job():
    try:
        result = generate_nightly_schedule()
        log.info("Self-scheduled nightly job finished: %s", result)
    except Exception as e:
        log.exception("Self-scheduled nightly job failed: %s", e)


def is_running() -> bool:
    with _scheduler_lock:
        return _scheduler is not None and bool(_scheduler.running)


def start() -> bool:
    """Start the background scheduler once; safe to call repeatedly or across restarts."""
    global _scheduler, _atexit_registered

    if os.environ.get("ENABLE_SELF_SCHEDULER", "true").strip().lower() in ("false", "0", "no"):
        log.info("Self-scheduler disabled via ENABLE_SELF_SCHEDULER.")
        return False

    with _scheduler_lock:
        if _scheduler is not None:
            if _scheduler.running:
                log.debug("Self-scheduler already running; skipping duplicate start.")
                return False
            # Clean up a previously stopped/stale instance before recreating.
            try:
                _scheduler.shutdown(wait=False)
            except Exception:
                pass
            _scheduler = None

        scheduler = BackgroundScheduler(timezone="Asia/Kolkata")
        scheduler.add_job(
            _run_nightly_job,
            trigger=CronTrigger(hour=NIGHTLY_HOUR, minute=NIGHTLY_MINUTE, timezone="Asia/Kolkata"),
            id=JOB_ID,
            replace_existing=True,
            max_instances=1,
            coalesce=True,
            misfire_grace_time=3600,
        )
        scheduler.start()
        _scheduler = scheduler

        if not _atexit_registered:
            atexit.register(stop)
            _atexit_registered = True

        log.info(
            "Self-scheduler started: nightly job will run at %02d:%02d Asia/Kolkata daily (2-day lead time).",
            NIGHTLY_HOUR,
            NIGHTLY_MINUTE,
        )
        return True


def stop() -> None:
    """Stop the background scheduler cleanly on application shutdown."""
    global _scheduler
    with _scheduler_lock:
        if _scheduler is not None:
            try:
                if _scheduler.running:
                    _scheduler.shutdown(wait=False)
                    log.info("Self-scheduler stopped cleanly.")
            except Exception as e:
                log.warning("Error while stopping self-scheduler: %s", e)
            finally:
                _scheduler = None
