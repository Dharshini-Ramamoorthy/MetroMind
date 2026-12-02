"""Unit tests for forecast chronological split and station-level demand aggregation."""

import importlib
import sys
import types
import unittest
from pathlib import Path

SERVICE_ROOT = Path(__file__).resolve().parents[1]
if str(SERVICE_ROOT) not in sys.path:
    sys.path.insert(0, str(SERVICE_ROOT))


def _can_import(mod_name: str) -> bool:
    try:
        importlib.import_module(mod_name)
        return True
    except ImportError:
        return False


HAS_ML_DEPS = _can_import("pandas") and _can_import("joblib") and _can_import("xgboost")


class ForecastAggregationTests(unittest.TestCase):
    @unittest.skipUnless(HAS_ML_DEPS, "pandas/joblib/xgboost not installed in local Python environment")
    def test_corridor_demand_aggregation_differs_from_naive_5x_multiplier(self):
        from app.predict import demand_to_schedule

        corridor = {
            "Aluva_UP": 600.0,
            "Edapally_UP": 400.0,
            "JLN Stadium_UP": 300.0,
            "MG Road_UP": 500.0,
            "Thrippunithura_UP": 200.0,
            "Aluva_DOWN": 250.0,
            "Edapally_DOWN": 200.0,
            "JLN Stadium_DOWN": 150.0,
            "MG Road_DOWN": 350.0,
            "Thrippunithura_DOWN": 180.0,
        }
        agg_sched = demand_to_schedule(600.0, "Clear", corridor_demand=corridor)
        scalar_sched = demand_to_schedule(600.0, "Clear")

        # Corridor sum is 3130 vs naive 600 * 5 = 3000 (and UP directional peak * 1.5 = 3000)
        self.assertAlmostEqual(agg_sched["hourly_passenger_demand"], 3130.0, places=1)
        self.assertAlmostEqual(scalar_sched["hourly_passenger_demand"], 3000.0, places=1)
        self.assertGreaterEqual(agg_sched["recommended_headway_seconds"], 420)
        self.assertGreaterEqual(agg_sched["recommended_fleet_size"], 4)


class ChronologicalSplitTests(unittest.TestCase):
    @unittest.skipUnless(_can_import("pandas") and _can_import("xgboost"), "pandas/xgboost not installed locally")
    def test_chronological_split_preserves_time_order(self):
        import pandas as pd
        from train_forecast_model import chronological_split

        ts = pd.to_datetime([
            "2024-01-01T08:00:00",
            "2024-01-01T08:00:00",
            "2024-01-02T08:00:00",
            "2024-01-03T08:00:00",
            "2024-01-04T08:00:00",
        ])
        X = pd.DataFrame({"hour": [8, 8, 8, 8, 8]})
        y = pd.Series([100, 110, 120, 130, 140])

        X_train, X_test, y_train, y_test, cutoff = chronological_split(X, y, ts, test_fraction=0.2)
        self.assertGreater(len(X_train), 0)
        self.assertGreater(len(X_test), 0)
        self.assertLessEqual(ts[X_train.index].max(), ts[X_test.index].min())
        self.assertIn("2024-01-04", cutoff)

    @unittest.skipUnless(_can_import("pandas") and _can_import("xgboost"), "pandas/xgboost not installed locally")
    def test_chronological_split_handles_pandas_series_timestamps(self):
        import pandas as pd
        from train_forecast_model import chronological_split

        ts_series = pd.Series(pd.to_datetime([
            "2024-01-01T08:00:00",
            "2024-01-02T08:00:00",
            "2024-01-03T08:00:00",
            "2024-01-04T08:00:00",
            "2024-01-05T08:00:00",
        ]))
        X = pd.DataFrame({"hour": [8, 8, 8, 8, 8]})
        y = pd.Series([100, 110, 120, 130, 140])

        X_train, X_test, y_train, y_test, cutoff = chronological_split(X, y, ts_series, test_fraction=0.2)
        self.assertGreater(len(X_train), 0)
        self.assertGreater(len(X_test), 0)
        self.assertLess(ts_series.iloc[X_train.index].max(), ts_series.iloc[X_test.index].min())
        self.assertIn("2024-01-05", cutoff)


if __name__ == "__main__":
    unittest.main()
