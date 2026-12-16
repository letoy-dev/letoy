"""Verify all five release assets without extracting the rootfs to disk."""
import argparse
import hashlib
import subprocess
import sys
import tarfile
from pathlib import Path

parser = argparse.ArgumentParser()
parser.add_argument("directory", type=Path)
parser.add_argument("--write-packages", action="store_true", help="create package list during assembly")
args = parser.parse_args()
base = args.directory
archive = base / "letoy-runtime.tar.gz"
workers = base / "workers.json"
packages = base / "letoy-runtime.packages.txt"
subprocess.run([sys.executable, str(Path(__file__).with_name("validate-workers.py")), str(workers)], check=True)
sha = hashlib.sha256()
with archive.open("rb") as f:
    for chunk in iter(lambda: f.read(1024 * 1024), b""):
        sha.update(chunk)
if sha.hexdigest() != (base / (archive.name + ".sha256")).read_text().split()[0]:
    sys.exit("Runtime checksum mismatch")

required = {"usr/bin/sh", "usr/bin/dpkg", "usr/sbin/sshd", "opt/node/bin/node", "usr/bin/git", "usr/bin/adb"}
metadata = {}
with tarfile.open(archive, "r|gz") as tf:
    for item in tf:
        name = item.name.removeprefix("./")
        if name.startswith("etc/ssh/ssh_host_"):
            sys.exit("Unexpected SSH host key: " + name)
        if item.isfile() or item.issym():
            required.discard(name)
        if name in {"etc/letoy/workers.json", "etc/letoy-release", "var/lib/dpkg/status"}:
            if not item.isfile() or name in metadata:
                sys.exit("Invalid metadata entry: " + name)
            metadata[name] = tf.extractfile(item).read()
if required:
    sys.exit("Missing runtime entries: " + ", ".join(sorted(required)))
version = metadata["etc/letoy-release"]
if not version.startswith(b"letoy-runtime ") or len(version.splitlines()) != 1 or version != (base / (archive.name + ".version")).read_bytes():
    sys.exit("Runtime version mismatch")
if metadata["etc/letoy/workers.json"] != workers.read_bytes():
    sys.exit("Embedded and published worker manifests differ")
installed = {}
for stanza in metadata["var/lib/dpkg/status"].decode().split("\n\n"):
    fields = dict(line.split(": ", 1) for line in stanza.splitlines() if ": " in line and not line.startswith(" "))
    if fields.get("Status", "").endswith(" ok installed"):
        installed[fields["Package"]] = fields["Version"]
for package in ("openssh-server", "adb", "git", "unzip", "ca-certificates", "xz-utils", "perl-base"):
    if package not in installed:
        sys.exit("Package not installed: " + package)
listing = "".join(f"{name} {version}\n" for name, version in sorted(installed.items()))
if args.write_packages:
    packages.write_text(listing)
elif packages.read_text() != listing:
    sys.exit("Package list mismatch")
print(f"Verified {len(installed)} packages and all five runtime assets")
