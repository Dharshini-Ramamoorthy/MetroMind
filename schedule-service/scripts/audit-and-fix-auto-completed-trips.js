// Safe MongoDB Audit & Migration Script for Legacy Auto-Completed Trips
// Usage:
//   Dry run (default, no writes):
//     mongosh "mongodb://localhost:27017/kmrl_schedule_db" schedule-service/scripts/audit-and-fix-auto-completed-trips.js
//   Apply migration:
//     mongosh "mongodb://localhost:27017/kmrl_schedule_db" --eval "var APPLY=true" schedule-service/scripts/audit-and-fix-auto-completed-trips.js

const applyChanges = typeof APPLY !== "undefined" && APPLY === true;
const collection = db.getCollection("schedule_trips");

const completedTrips = collection.find({ status: "COMPLETED" }).toArray();

let genuineCompleted = 0;
const suspectIds = [];

for (const trip of completedTrips) {
  const changedBy = (trip.changedBy || "").toUpperCase();
  const reason = (trip.changeReason || "").toLowerCase();

  const isExplicitOcCompletion =
    changedBy === "OC" ||
    reason.includes("completion confirmed by oc") ||
    reason.includes("completed by oc");

  if (isExplicitOcCompletion) {
    genuineCompleted++;
    continue;
  }

  // Legacy auto-completed trips typically have no changedBy, seedGenerated=true,
  // or were transitioned by restart reconciliation/background scheduler without OC confirmation.
  const isLegacyAutoCompleted =
    trip.seedGenerated === true ||
    !trip.changedBy ||
    changedBy === "SYSTEM" ||
    changedBy === "SEED" ||
    changedBy === "SCHEDULER";

  if (isLegacyAutoCompleted) {
    suspectIds.push(trip._id);
  }
}

print("=== Schedule Trips Audit (status == COMPLETED) ===");
print(`Total COMPLETED trips        : ${completedTrips.length}`);
print(`Explicitly confirmed by OC   : ${genuineCompleted}`);
print(`Legacy auto-completed (fixable): ${suspectIds.length}`);

if (suspectIds.length > 0) {
  print("Sample suspect trip IDs (up to 10): " + JSON.stringify(suspectIds.slice(0, 10)));
}

if (!applyChanges) {
  print("DRY RUN ONLY — no records modified. Re-run with --eval \"var APPLY=true\" to migrate.");
} else if (suspectIds.length > 0) {
  const now = new Date();
  const result = collection.updateMany(
    { _id: { $in: suspectIds }, status: "COMPLETED" },
    {
      $set: {
        status: "MISSED",
        legacyAutoCompletedFrom: "COMPLETED",
        migratedAt: now,
        changeReason:
          "Migrated from legacy auto-COMPLETED to MISSED (no explicit OC dispatch/completion confirmation recorded)."
      }
    }
  );
  print(`Migration applied: matched=${result.matchedCount}, modified=${result.modifiedCount}`);
}
