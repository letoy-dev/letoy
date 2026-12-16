"""Small offline fixtures for the same checks used by the ARM64 build."""
import hashlib
import io
import json
import subprocess
import sys
import tarfile
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent


class ReleaseChecks(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.workers = self.root / "workers.json"
        self.workers.write_bytes((ROOT / "workers.example.json").read_bytes())
        self.archive = self.root / "letoy-runtime.tar.gz"
        self.version = self.root / "letoy-runtime.tar.gz.version"
        self.version.write_bytes(b"letoy-runtime r1\n")

    def bundle(self, host_key=False):
        files = dict.fromkeys(("usr/bin/sh", "usr/bin/dpkg", "usr/sbin/sshd", "opt/node/bin/node",
                               "usr/bin/git", "usr/bin/adb"), b"fixture")
        files["etc/letoy-release"] = self.version.read_bytes()
        files["etc/letoy/workers.json"] = self.workers.read_bytes()
        packages = "openssh-server adb git unzip ca-certificates xz-utils perl-base".split()
        files["var/lib/dpkg/status"] = "".join(
            f"Package: {p}\nStatus: install ok installed\nVersion: 1\n\n" for p in packages).encode()
        if host_key:
            files["etc/ssh/ssh_host_ed25519_key"] = b"fixture"
        with tarfile.open(self.archive, "w:gz") as tf:
            for name, data in files.items():
                info = tarfile.TarInfo("./" + name)
                info.size = len(data)
                tf.addfile(info, io.BytesIO(data))
        self.archive.with_suffix(".gz.sha256").write_text(hashlib.sha256(self.archive.read_bytes()).hexdigest())

    def check_bundle(self, *args):
        return subprocess.run([sys.executable, str(ROOT / "verify-bundle.py"), str(self.root), *args],
                              capture_output=True, text=True)

    def test_assets(self):
        self.bundle()
        self.assertEqual(self.check_bundle("--write-packages").returncode, 0)
        self.assertEqual(self.check_bundle().returncode, 0)
        self.version.write_text("r1")
        self.assertIn("version mismatch", self.check_bundle().stderr)

    def test_reject_key(self):
        self.bundle(host_key=True)
        self.assertIn("SSH host key", self.check_bundle().stderr)

    def test_bad_digest(self):
        self.bundle()
        data = json.loads(self.workers.read_text())
        agy = next(w for w in data["workers"] if w["id"] == "agy")
        agy["install"]["sha512"] = "0" * 128
        self.workers.write_text(json.dumps(data))
        self.assertIn("invalid sha512", self.check_bundle().stderr)


if __name__ == "__main__":
    unittest.main()
