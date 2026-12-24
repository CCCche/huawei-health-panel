import sqlite3
import tempfile
import unittest
from contextlib import closing
from pathlib import Path

from db import open_health_db
from local_panel import import_snapshot, _prepare_incremental_base


class SyncCancelTest(unittest.TestCase):
    def test_incremental_base_includes_committed_wal(self):
        with tempfile.TemporaryDirectory() as directory:
            panel = Path(directory) / "panel.sqlite"
            base = Path(directory) / "base.sqlite"
            with closing(open_health_db(panel)) as writer:
                writer.execute("INSERT INTO sync_meta VALUES ('last_source_modified_ms', '100')")
                writer.execute("INSERT INTO daily_summary(date, steps, updated_at_ms) VALUES ('2026-12-23', 123, 0)")
                writer.commit()
                self.assertEqual(100, _prepare_incremental_base(panel, base))
                with closing(sqlite3.connect(base)) as reader:
                    self.assertEqual(123, reader.execute("SELECT steps FROM daily_summary").fetchone()[0])

    def test_cancel_marker_aborts_before_replacing_database(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            source = root / "source.sqlite"
            panel = root / "panel.sqlite"
            marker = root / "panel-sync-cancel.flag"

            with closing(open_health_db(source)) as database:
                database.execute(
                    "INSERT OR REPLACE INTO sync_meta(key, value) VALUES ('fixture', 'one')"
                )
                database.commit()
            import_snapshot(source, panel, 0)
            before = panel.read_bytes()

            with closing(sqlite3.connect(source)) as database:
                database.execute(
                    "INSERT OR REPLACE INTO sync_meta(key, value) VALUES ('fixture', 'two')"
                )
                database.commit()
            marker.write_text("cancelled", encoding="utf-8")

            with self.assertRaisesRegex(RuntimeError, "SYNC_CANCELLED"):
                import_snapshot(source, panel, 0, cancel_path=str(marker))
            self.assertEqual(before, panel.read_bytes())


if __name__ == "__main__":
    unittest.main()
