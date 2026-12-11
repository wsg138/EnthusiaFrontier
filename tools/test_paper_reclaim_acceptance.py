"""Check the restart harness's target ownership without booting a server."""

from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch

import run_paper_reclaim_acceptance as harness


class FreshServerDirectoryTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.folder = Path(temp.name)
        self.paper = self.folder / "fixture-paper.jar"
        self.plugin = self.folder / "fixture-plugin.jar"
        self.paper.write_bytes(b"fictional paper")
        self.plugin.write_bytes(b"fictional plugin")
        boot = patch.object(harness, "run")
        self.boot = boot.start()
        self.addCleanup(boot.stop)

    def invoke(self, destination):
        argv = ["harness", "--server-dir", str(destination), "--paper-jar", str(self.paper),
                "--plugin-jar", str(self.plugin)]
        with patch.object(sys, "argv", argv):
            return harness.main()

    def test_fresh_directory_is_configured_and_handed_to_runner(self):
        target = self.folder / "new-run"
        self.assertEqual(self.invoke(target), 0)
        self.boot.assert_called_once_with("java", target)
        self.assertEqual((target / "paper.jar").read_bytes(), self.paper.read_bytes())
        self.assertEqual((target / "plugins/EnthusiaFrontier.jar").read_bytes(), self.plugin.read_bytes())
        self.assertIn("server-ip=127.0.0.1", (target / "server.properties").read_text())
        self.assertEqual((target / "eula.txt").read_text(), "eula=true\n")

    def test_nonempty_target_is_preserved_before_any_setup_or_boot(self):
        target = self.folder / "occupied"
        (target / "plugins").mkdir(parents=True)
        originals = {
            "paper.jar": b"existing paper fixture",
            "plugins/EnthusiaFrontier.jar": b"existing plugin fixture",
            "eula.txt": b"existing eula fixture",
            "server.properties": b"existing settings fixture",
            "keep.txt": b"unrelated fixture",
        }
        for name, content in originals.items():
            (target / name).write_bytes(content)
        with self.assertRaisesRegex(FileExistsError, "new disposable directory"):
            self.invoke(target)
        files_after = {p.relative_to(target).as_posix(): p.read_bytes()
                       for p in target.rglob("*") if p.is_file()}
        self.assertEqual(files_after, originals)
        self.assertEqual({p.relative_to(target).as_posix() for p in target.rglob("*")},
                         set(originals) | {"plugins"})
        self.boot.assert_not_called()

    def test_even_an_existing_empty_directory_is_not_reused(self):
        target = self.folder / "empty"
        target.mkdir()
        with self.assertRaisesRegex(FileExistsError, "new disposable directory"):
            self.invoke(target)
        self.assertEqual(list(target.iterdir()), [])
        self.boot.assert_not_called()

    def test_dangling_directory_link_is_not_followed(self):
        target = self.folder / "linked"
        missing = self.folder / "elsewhere"
        try:
            target.symlink_to(missing, target_is_directory=True)
        except (OSError, NotImplementedError) as exc:
            self.skipTest(f"directory symlinks unavailable: {exc}")
        with self.assertRaisesRegex(FileExistsError, "new disposable directory"):
            self.invoke(target)
        self.assertTrue(target.is_symlink())
        self.assertFalse(missing.exists())
        self.boot.assert_not_called()
