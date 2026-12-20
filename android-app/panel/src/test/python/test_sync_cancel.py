import sqlite3
import tempfile
import unittest
from contextlib import closing
from pathlib import Path

from db import open_health_db
from local_panel import import_snapshot


class SyncCancelTest(unittest.TestCase):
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
