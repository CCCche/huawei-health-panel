"""Regression cases for precedence and repeatable imports of decrypted archives."""
from contextlib import closing
from pathlib import Path
import sqlite3
import tempfile
import unittest
from zipfile import ZipFile

from db import open_health_db
from local_panel import clear_research_archive, commit_research_archive
from research import get_research, update_summary
from research_archive import prepare_archive
from research_records import APNEA


class ResearchArchiveTest(unittest.TestCase):
    def test_sleep_precedence_empty_plugin_and_repeat_import(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            panel = root / "panel.sqlite"
            plugin = root / APNEA
            summary = root / "research-summary.json"
            with closing(open_health_db(panel)) as db, db:
                db.execute("INSERT INTO sleep_apnea_results VALUES (?, ?, ?)",
                           (1704067200000, 1704067200000, 1))
            with closing(sqlite3.connect(plugin)) as db, db:
                db.execute("CREATE TABLE OSA_RISK_LEVEL_ITEM_DB(ID, DATE, OSA_LEVEL)")
                db.execute("CREATE TABLE OSA_ITEM(ID, DATE, OSA_LEVEL, OSA_AVG_CNT_PER_HOUR, OSA_CNT_ALL_NIGHT)")
                db.execute("CREATE TABLE SPO2_ITEM(DATE, SPO2_AVG)")
                db.execute("CREATE TABLE HEART_ITEM(DATE, HR_MEAN)")
                db.execute("INSERT INTO OSA_ITEM VALUES (1, '20241130', 4, 16.1, 50)")

            self.assertTrue(update_summary(root, summary))
            result = get_research(panel, "research_sleep")
            self.assertEqual(result["source"], "华为创新研究")
            self.assertEqual(result["reports"][0]["ahi"], 16.1)

            archive = root / "input.zip"
            with ZipFile(archive, "w") as zipped:
                zipped.write(plugin, f"huawei-research/{APNEA}")
            prepared = root / "prepared.sqlite"
            prepare_archive(archive, prepared, 480)

            with closing(sqlite3.connect(plugin)) as db, db:
                db.execute("DELETE FROM OSA_ITEM")
            update_summary(root, summary)
            self.assertEqual(get_research(panel, "research_sleep")["source"], "华为运动健康")

            for _ in range(2):
                commit_research_archive(panel, prepared)
                result = get_research(panel, "research_sleep")
                self.assertEqual(result["source"], "华为创新研究")
                self.assertEqual(len(result["reports"]), 1)
                self.assertEqual(result["reports"][0]["origin"], "异机导入")

            clear_research_archive(panel)
            self.assertEqual(get_research(panel, "research_sleep")["source"], "华为运动健康")
