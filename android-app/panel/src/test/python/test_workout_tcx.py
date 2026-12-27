import unittest
import xml.etree.ElementTree as ET

from workout_tcx_export import NS_TCX, build_activity_tcx


class WorkoutTcxExportTest(unittest.TestCase):
    def test_outdoor_points_sorted_deduped_and_hr_value(self):
        row = {
            "start_ms": 1767000000000,
            "end_ms": 1767000060000,
            "duration_s": 60.0,
            "sport_name": "户外跑步",
            "distance_m": 500.0,
            "calories_kcal": 65.4,
            "hr_avg": 145.2,
            "hr_max": 170,
        }
        t = 1767000000000
        pts = [
            (t + 2000, 30.2, 120.1, 15.0, 150, 175),
            (t + 1000, 0.0, 0.0, 12.0, 149, 174),
            (t + 1000, 30.3, 120.2, 99.0, 180, 199),
        ]
        root = ET.fromstring(build_activity_tcx(row, pts))
        ns = "{%s}" % NS_TCX
        act = root.find(f"{ns}Activities/{ns}Activity")
        self.assertEqual("Running", act.attrib["Sport"])
        lap = act.find(f"{ns}Lap")
        lap_tags = [c.tag.replace(ns, "") for c in lap]
        self.assertEqual(lap_tags, sorted(
            lap_tags,
            key=lambda x: ["TotalTimeSeconds", "DistanceMeters", "MaximumSpeed", "Calories",
                           "AverageHeartRateBpm", "MaximumHeartRateBpm", "Intensity", "Cadence",
                           "TriggerMethod", "Track"].index(x),
        ))
        trackpoints = lap.findall(f"{ns}Track/{ns}Trackpoint")
        self.assertEqual(2, len(trackpoints))
        # (0, 0) must never be emitted as a Position
        self.assertIsNone(trackpoints[0].find(f"{ns}Position"))
        self.assertIsNotNone(trackpoints[1].find(f"{ns}Position"))
        hr = trackpoints[0].find(f"{ns}HeartRateBpm/{ns}Value")
        self.assertEqual("149", hr.text)

    def test_indoor_without_track_writes_summary_only_and_maps_bike(self):
        row = {
            "start_ms": 1767000000000,
            "end_ms": 1767000180000,
            "duration_s": 180.0,
            "sport_name": "室内骑行",
            "distance_m": 0,
            "calories_kcal": None,
        }
        root = ET.fromstring(build_activity_tcx(row, None))
        ns = "{%s}" % NS_TCX
        act = root.find(f"{ns}Activities/{ns}Activity")
        self.assertEqual("Biking", act.attrib["Sport"])
        lap = act.find(f"{ns}Lap")
        self.assertIsNone(lap.find(f"{ns}Track"))
        self.assertEqual("180.0", lap.find(f"{ns}TotalTimeSeconds").text)


if __name__ == "__main__":
    unittest.main()
