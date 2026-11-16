"""Compare every uncompressed JAR entry by SHA-256. Static evidence only, never runtime qualification."""
import argparse
import hashlib
import json
from pathlib import Path
import zipfile


def digest(data):
    return hashlib.sha256(data).hexdigest()


def inspect(path):
    with zipfile.ZipFile(path) as jar:
        names = [entry.filename for entry in jar.infolist() if not entry.is_dir()]
        if len(names) != len(set(names)):
            raise ValueError("Ambiguous duplicate JAR entries")
        raw = jar.read("META-INF/MANIFEST.MF").decode("utf-8").replace("\r\n", "\n").replace("\n ", "")
        manifest = dict(line.split(": ", 1) for line in raw.splitlines() if ": " in line)
        version = manifest["Implementation-Version"]
        entries = {name: digest(jar.read(name)) for name in sorted(names)}
    with path.open("rb") as stream:
        sha = hashlib.file_digest(stream, "sha256").hexdigest() if hasattr(hashlib, "file_digest") else digest(stream.read())
    return dict(version=version, revision=manifest.get("Implementation-Revision-Id"), javaVersion=manifest.get("Java-Version"),
                bytes=path.stat().st_size, sha256=sha, files=len(entries), classes=sum(n.endswith(".class") for n in entries)), entries


def compare(paths):
    inspected = [inspect(path) for path in paths]
    versions = [row[0]["version"] for row in inspected]
    if len(inspected) < 2 or len(versions) != len(set(versions)):
        raise ValueError("Supply at least two distinct versions in transition order")
    comparisons = []
    for (old, before), (new, after) in zip(inspected, inspected[1:]):
        common = before.keys() & after.keys()
        changed = [dict(entry=name, oldSha256=before[name], newSha256=after[name])
                   for name in sorted(common) if before[name] != after[name]]
        added, removed = sorted(after.keys() - before.keys()), sorted(before.keys() - after.keys())
        comparisons.append(dict(oldVersion=old["version"], newVersion=new["version"],
                                unchangedFiles=sum(before[n] == after[n] for n in common),
                                unchangedClasses=sum(n.endswith(".class") and before[n] == after[n] for n in common),
                                changed=changed, added=added, removed=removed,
                                identicalClassBytes=not any(row["entry"].endswith(".class") for row in changed)
                                and not any(n.endswith(".class") for n in added + removed)))
    return dict(scope="SHA-256 of every uncompressed file; includes bundled dependencies; not client/assets/runtime acceptance",
                artifacts=[row[0] for row in inspected], comparisons=comparisons)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--server-jar", action="append", type=Path, required=True, help="Repeat in transition order")
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    args.output.write_text(json.dumps(compare(args.server_jar), ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


if __name__ == "__main__":
    main()
