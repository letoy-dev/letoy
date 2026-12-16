"""Validate the complete public Worker Packs manifest before staging it."""
import json
import re
from pathlib import Path

PACKAGES = {"claude": "@anthropic-ai/claude-code", "codex": "@openai/codex", "dsh": "@deepseek-ai/dsh"}
REGISTRIES = {"https://registry.npmjs.org", "https://registry.npmmirror.com"}


def require(condition, message):
    if not condition:
        raise ValueError(message)


def validate(data):
    require(data.get("schema") == 2, "expected schema 2")
    entries = data["workers"]
    require(len(entries) == 4 and {item["id"] for item in entries} == set(PACKAGES) | {"agy"},
            "provide exactly one entry per supported worker")
    for item in entries:
        name, version, source = item["id"], item["version"], item["install"]
        require(item["bin"] == name and re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+(?:[-+][\w.-]+)?", version)
                and ".." not in version and version != "0.0.0", name + ": invalid version/bin")
        require(type(item["bytes"]) is int and item["bytes"] > 0, name + ": invalid bytes")
        if name in PACKAGES:
            require(source["type"] == "npm" and source["package"] == PACKAGES[name]
                    and source["version"] == version and source["registry"] in REGISTRIES
                    and source.get("fallbackRegistry", source["registry"]) in REGISTRIES,
                    name + ": invalid npm recipe")
        else:
            require(source["type"] == "tar" and source["binPath"] == "antigravity"
                    and source["url"].startswith("https://storage.googleapis.com/antigravity-public/antigravity-cli/" + version)
                    and source["url"].endswith(".tar.gz") and "REPLACE" not in source["url"],
                    "agy: invalid upstream archive")
            require("sha512" in source or "sha256" in source, "agy: missing checksum")
            for alg, size in (("sha512", 128), ("sha256", 64)):
                if alg in source:
                    value = source[alg]
                    require(len(value) == size and re.fullmatch("[0-9a-fA-F]+", value)
                            and int(value, 16) != 0, "agy: invalid " + alg)


def verify_sources(data):
    import hashlib
    import tarfile
    import tempfile
    import urllib.request

    for item in data["workers"]:
        source = item["install"]
        if source["type"] == "npm":
            url = source["registry"] + "/" + source["package"].replace("/", "%2F") + "/" + item["version"]
            with urllib.request.urlopen(url, timeout=30) as response:
                meta = json.load(response)
            require(meta["name"] == source["package"] and meta["version"] == item["version"],
                    "Registry version mismatch")
            require(meta["dist"]["integrity"], "Missing npm integrity")
            if item["id"] == "dsh":
                require(meta["bin"]["dsh"].removeprefix("./") == "lib/bin.js", "Unexpected dsh entry")
            else:
                require(any("linux-arm64" in key for key in meta["optionalDependencies"]),
                        "Missing Linux ARM64 optional package")
        else:
            alg = "sha512" if "sha512" in source else "sha256"
            digest = hashlib.new(alg)
            with tempfile.TemporaryFile() as tmp:
                with urllib.request.urlopen(source["url"], timeout=90) as response:
                    for chunk in iter(lambda: response.read(1024 * 1024), b""):
                        tmp.write(chunk)
                        digest.update(chunk)
                require(tmp.tell() == item["bytes"], "agy size mismatch")
                require(digest.hexdigest() == source[alg].lower(), "agy checksum mismatch")
                tmp.seek(0)
                with tarfile.open(fileobj=tmp, mode="r:gz") as archive:
                    require(archive.getmember(source["binPath"]).isfile(), "Missing agy executable")
        print(item["id"], item["version"], "OK", flush=True)


if __name__ == "__main__":
    import argparse
    parser = argparse.ArgumentParser()
    parser.add_argument("manifest", type=Path)
    parser.add_argument("--online", action="store_true")
    args = parser.parse_args()
    data = json.loads(args.manifest.read_text(encoding="utf-8"))
    validate(data)
    if args.online:
        verify_sources(data)
    print("Worker manifest OK")
