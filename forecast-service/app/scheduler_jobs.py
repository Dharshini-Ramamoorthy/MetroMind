"""
app/scheduler_jobs.py

The two entry points described in the integration plan:
  1. generate_nightly_schedule()  - once per evening, proposes the timetable
     TWO days ahead (today + 2 days in Asia/Kolkata), replacing
     DataInitializerService's old hardcoded-band cron (see that file's own
     docstring — it already documents this handoff and says it must never
     run its own cron again).
  2. reforecast_midday(reason, ...) - re-run for the rest of today only,
     triggered by a weather change or an incident flag, same pattern as
     the AI Simulation sandbox's live sliders except the surge input is a
     real prediction now.

Neither function calls anything on approver-service or schedule-service
beyond POSTing a proposal — every trip they generate lands as a normal
PROPOSED trip waiting on OC/SADA sign-off, same as a human-authored one.

Wire-level "source" sent to schedule-service is constrained to what
ScheduleService.KNOWN_SOURCES actually accepts: "AI_FORECAST" for the
nightly job, "AI_REFORECAST" for the mid-day job — anything else gets a
400 back. Local dedupe batch tags (below) are a separate, forecast-service
-only concept and can be more specific (e.g. include the trigger reason)
without needing to match schedule-service's vocabulary.

Partial-failure handling (key design):
  - Every trip is tracked individually in `submitted_trips` within the batch
    document (trip_code -> status: "ok" | "failed").
  - A batch is recorded as "complete" only when ALL trips succeed.
  - On re-run (e.g. a retry triggered by the nightly scheduler), only trips
    still marked "failed" are re-submitted; trips already marked "ok" are
    skipped — no double-submissions.
  - reforecast_midday() also guards against duplicate submissions using the
    same per-trip tracking on its own (service_date, batch_tag) key.
  - Service timeouts and transient failures set trip status to "failed" with
    an error message so they are retried on the next run.
"""

import logging
import functools
import uuid
import threading
from datetime import datetime, timedelta, timezone
from zoneinfo import ZoneInfo, ZoneInfoNotFoundError
from typing import Optional
from pymongo.errors import DuplicateKeyError

from app.timetable_generator import generate_daily_trip_proposals, TripProposal
from app.schedule_client import submit_proposal
from app.db import get_db

log = logging.getLogger("forecast-service.scheduler_jobs")

SOURCE_NIGHTLY = "AI_FORECAST"
SOURCE_REFORECAST = "AI_REFORECAST"

# Batch completion status values stored in MongoDB.
BATCH_STATUS_PARTIAL  = "partial"
BATCH_STATUS_COMPLETE = "complete"

try:
    IST_TZ = ZoneInfo("Asia/Kolkata")
except ZoneInfoNotFoundError:
    IST_TZ = timezone(timedelta(hours=5, minutes=30))


def _now_ist() -> datetime:
    return datetime.now(IST_TZ)


# ---------------------------------------------------------------------------
# Internal batch-state helpers
# ---------------------------------------------------------------------------

def _get_batch(service_date: str, batch_tag: str) -> Optional[dict]:
    """Return the existing batch document, or None if not found."""
    db = get_db()
    return db.submitted_batches.find_one(
        {"service_date": service_date, "batch_tag": batch_tag}
    )


def _upsert_batch(service_date: str, batch_tag: str, source: str,
                  trip_states: dict, status: str) -> None:
    """
    Persist the batch document with per-trip outcomes.

    trip_states: { trip_code: {"status": "ok"|"failed", "error": str|None} }
    status: BATCH_STATUS_PARTIAL | BATCH_STATUS_COMPLETE
    """
    submitted = sum(1 for v in trip_states.values() if v["status"] == "ok")
    failed    = sum(1 for v in trip_states.values() if v["status"] == "failed")

    db = get_db()
    db.submitted_batches.update_one(
        {"service_date": service_date, "batch_tag": batch_tag},
        {"$set": {
            "service_date":    service_date,
            "batch_tag":       batch_tag,
            "source":          source,
            "submitted_at":    _now_ist().isoformat(),
            "status":          status,
            "trips_submitted": submitted,
            "trips_failed":    failed,
            "submitted_trips": trip_states,
        }},
        upsert=True,
    )


def _load_trip_states(batch: Optional[dict]) -> dict:
    """
    Return the per-trip state dict from an existing batch, or an empty dict
    if the batch doesn't exist yet.
    """
    if batch is None:
        return {}
    return batch.get("submitted_trips", {})


def _already_complete(service_date: str, batch_tag: str) -> bool:
    """True only if a previous run finished with ALL trips successfully submitted."""
    batch = _get_batch(service_date, batch_tag)
    return batch is not None and batch.get("status") == BATCH_STATUS_COMPLETE


def _leased_job(key_builder):
    """Prevent duplicate job execution across multiple forecast-service instances."""
    def decorate(function):
        @functools.wraps(function)
        def wrapped(*args, **kwargs):
            key = key_builder(*args, **kwargs)
            owner = str(uuid.uuid4())
            now = _now_ist()
            lease_filter = {
                "_id": key,
                "$or": [
                    {"expires_at": {"$lte": now}},
                    {"owner": owner},
                    {"expires_at": {"$exists": False}},
                ],
            }
            try:
                result = get_db().forecast_job_leases.update_one(
                    lease_filter,
                    {"$set": {"owner": owner, "expires_at": now + timedelta(hours=4)}},
                    upsert=True,
                )
            except DuplicateKeyError:
                log.info("Skipping %s because another instance owns lease %s.", function.__name__, key)
                return {"status": "already_running", "job": key}
            if result.matched_count == 0 and result.upserted_id is None:
                return {"status": "already_running", "job": key}
            stop_heartbeat = threading.Event()
            lease_lost = threading.Event()

            def renew_lease():
                while not stop_heartbeat.wait(60):
                    try:
                        renewed = get_db().forecast_job_leases.update_one(
                            {"_id": key, "owner": owner},
                            {"$set": {"expires_at": _now_ist() + timedelta(hours=4)}},
                        )
                        if renewed.matched_count != 1:
                            lease_lost.set()
                            log.error("Lease ownership lost for forecast job %s.", key)
                            return
                    except Exception:
                        # Do not silently assume ownership after a failed renewal.
                        lease_lost.set()
                        log.exception("Could not renew forecast job lease %s.", key)
                        return

            heartbeat = threading.Thread(
                target=renew_lease,
                name="forecast-lease-" + str(key),
                daemon=True,
            )
            heartbeat.start()
            try:
                if lease_lost.is_set():
                    return {"status": "lease_lost", "job": key}
                return function(*args, **kwargs)
            finally:
                stop_heartbeat.set()
                heartbeat.join(timeout=5)
                get_db().forecast_job_leases.delete_one({"_id": key, "owner": owner})
        return wrapped
    return decorate


# ---------------------------------------------------------------------------
# Shared submission loop (nightly + reforecast share the same logic)
# ---------------------------------------------------------------------------

def _submit_trips(trips: list, service_date: str, source: str,
                  batch_tag: str, existing_states: dict) -> dict:
    """
    Submit each trip in `trips`, skipping any whose trip_code already has
    status "ok" in existing_states (idempotent retry semantics).

    Returns the updated trip_states dict.
    """
    trip_states = dict(existing_states)  # copy so caller's dict is unmodified

    for trip in trips:
        code = trip.trip_code

        # Skip trips that were already successfully submitted.
        if trip_states.get(code, {}).get("status") == "ok":
            log.debug("Skipping already-submitted trip %s.", code)
            continue

        result = submit_proposal(trip, service_date, source=source)
        if result is not None:
            trip_states[code] = {"status": "ok", "error": None}
        else:
            # submit_proposal returns None on any failure (timeout, 4xx/5xx).
            # We capture that so the next retry can pick up where this left off.
            trip_states[code] = {
                "status": "failed",
                "error":  "submit_proposal returned None",
            }

    return trip_states


# ---------------------------------------------------------------------------
# Public entry points
# ---------------------------------------------------------------------------

@_leased_job(lambda *args, **kwargs: "nightly:" + (_now_ist().date() + timedelta(days=2)).isoformat())
def generate_nightly_schedule(weather: str = "Clear", is_holiday: bool = False,
                               special_event: bool = False, force: bool = False) -> dict:
    """
    Runs nightly, drafting the service date TWO days out (not tomorrow) —
    e.g. a run on the 10th proposes the timetable for the 12th. This is a
    deliberate lead time, not just "as early as possible": it gives an
    OC/SADA reviewer a full day to look at the AI's draft, edit it via
    PATCH /trips/{id}/adjust if anything's off, and approve it — all
    before the day it actually runs, rather than reviewing same-day or
    the-night-before under time pressure.

    Partial-failure retry:
      If a previous run left some trips in "failed" state, this call
      retries only those trips. Successfully submitted trips are never
      re-sent. The batch is only marked "complete" when every trip is "ok".

    force=True regenerates the full trip list from scratch and re-submits
    all trips (including already-ok ones) — use this after correcting a
    bad weather flag, not for routine retries.
    """
    target_date = (_now_ist().date() + timedelta(days=2)).isoformat()
    batch_tag   = "NIGHTLY"
    previous_batch = _get_batch(target_date, batch_tag)

    if force and previous_batch is not None:
        previous_states = _load_trip_states(previous_batch)
        if any(state.get("status") == "ok" for state in previous_states.values()):
            return {
                "service_date": target_date,
                "status": "force_blocked",
                "message": "At least one proposal was already accepted by Schedule Service. Reconcile or withdraw existing proposals before forcing a regenerated batch.",
            }

    if not force and _already_complete(target_date, batch_tag):
        log.info(
            "Nightly schedule for %s already fully submitted; skipping "
            "(pass force=True to regenerate).", target_date
        )
        return {"service_date": target_date, "status": "skipped_duplicate"}

    trips = generate_daily_trip_proposals(
        target_date, weather=weather,
        is_holiday=is_holiday, special_event=special_event
    )

    # On a force-run we start fresh; otherwise load any existing per-trip state
    # so we only retry the ones that failed last time.
    existing_states = {} if force else _load_trip_states(previous_batch)

    trip_states = _submit_trips(trips, target_date, SOURCE_NIGHTLY,
                                batch_tag, existing_states)

    all_ok  = all(v["status"] == "ok" for v in trip_states.values()) if trip_states else False
    n_ok    = sum(1 for v in trip_states.values() if v["status"] == "ok")
    n_fail  = sum(1 for v in trip_states.values() if v["status"] == "failed")
    status  = BATCH_STATUS_COMPLETE if all_ok else BATCH_STATUS_PARTIAL

    _upsert_batch(target_date, batch_tag, SOURCE_NIGHTLY, trip_states, status)

    if n_fail:
        log.warning(
            "Nightly schedule for %s: %d proposed, %d FAILED — will retry on next run.",
            target_date, n_ok, n_fail
        )
    else:
        log.info(
            "Nightly schedule for %s: %d proposed, 0 failed.",
            target_date, n_ok
        )

    return {
        "service_date":    target_date,
        "status":          status,
        "trips_submitted": n_ok,
        "trips_failed":    n_fail,
    }


@_leased_job(lambda reason, *args, **kwargs: "reforecast:" + _now_ist().date().isoformat() + ":" + str(reason))
def reforecast_midday(reason: str, weather: str = "Clear", incident: bool = False) -> dict:
    """
    Re-forecast from *now* to end of the operating day, for TODAY only.
    Does not touch trips whose window has already started/completed —
    DynamicScheduleEngine's own cron is what decides which trips are still
    touchable, this only ever proposes new ones for the remaining window.

    reason is a local dedupe/audit tag only (e.g. "weather_change",
    "incident:INC-042") — it is folded into the batch_tag here so a
    distinct reason can re-trigger even if a generic re-forecast already
    ran today, but it is NOT sent to schedule-service; the wire-level
    source is always the constant SOURCE_REFORECAST.

    Duplicate protection: a fully-submitted batch for (today, reason) will
    not re-submit. Partially-failed batches retry only the failed trips.
    """
    now_ist  = _now_ist()
    today    = now_ist.date().isoformat()
    batch_tag = f"REFORECAST:{reason}"

    if _already_complete(today, batch_tag):
        log.info(
            "Mid-day re-forecast (%s) for %s already fully submitted; skipping.",
            reason, today
        )
        return {"service_date": today, "reason": reason, "status": "skipped_duplicate"}

    trips = generate_daily_trip_proposals(today, weather=weather, incident=incident)

    now_minutes = now_ist.hour * 60 + now_ist.minute
    remaining   = [t for t in trips if t.start_minutes > now_minutes]

    existing_states = _load_trip_states(_get_batch(today, batch_tag))

    trip_states = _submit_trips(remaining, today, SOURCE_REFORECAST,
                                batch_tag, existing_states)

    all_ok  = all(v["status"] == "ok" for v in trip_states.values()) if trip_states else False
    n_ok    = sum(1 for v in trip_states.values() if v["status"] == "ok")
    n_fail  = sum(1 for v in trip_states.values() if v["status"] == "failed")
    status  = BATCH_STATUS_COMPLETE if all_ok else BATCH_STATUS_PARTIAL

    _upsert_batch(today, batch_tag, SOURCE_REFORECAST, trip_states, status)

    if n_fail:
        log.warning(
            "Mid-day re-forecast (%s) for %s: %d proposed, %d FAILED — will retry on next call.",
            reason, today, n_ok, n_fail
        )
    else:
        log.info(
            "Mid-day re-forecast (%s) for %s: %d proposed, 0 failed.",
            reason, today, n_ok
        )

    return {
        "service_date":    today,
        "reason":          reason,
        "status":          status,
        "trips_submitted": n_ok,
        "trips_failed":    n_fail,
    }
