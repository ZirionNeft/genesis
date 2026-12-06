#!/usr/bin/env python3
"""Expand the GDD authoring sources into the v0.8 runtime/reference JSON files."""

import argparse
from copy import deepcopy
from functools import partial
import json
from pathlib import Path


ROOT = Path(__file__).resolve().parents[1]
SPECS = ROOT / "specs"
CONFIG = "Genesis_GDD_v0.8_Server_Config.json"
CONTENT = "Genesis_GDD_v0.8_Content_Catalog_v1.json"
GAMEPLAY = "Genesis_GDD_v0.8_Gameplay_Rules.json"
DOCUMENTS = (
    "Genesis_GDD_v0.7_Gene_Schema_v2.json",
    "Genesis_GDD_v0.7_Morphology_Set_v2.json",
    CONFIG,
    "Genesis_v0.7_Stage_02_Initial_Hybrid_Graph_v1.json",
    CONTENT,
    "Genesis_v0.7_Stage_10_Expression_Rules_v2.json",
    GAMEPLAY,
)
DERIVED = (CONTENT, GAMEPLAY)
CONFIG_REF = "$config#/"
CONFIG_INT_REF = "$config-int#/"
FORM_NOTE_REF = "$formNotes#/"


def unique_keys(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise ValueError(f"Duplicate JSON key: {key}")
        result[key] = value
    return result


def read_bytes(path, limit):
    with path.open("rb") as source:
        raw = source.read() if limit is None else source.read(limit + 1)
    if limit is not None and len(raw) > limit:
        raise ValueError(f"{path.name} exceeds {limit} bytes")
    return raw


def load(path, limit=None):
    return json.loads(read_bytes(path, limit), object_pairs_hook=unique_keys)


def lookup(root, path):
    value = root
    for key in path.split("/"):
        value = value[key]
    return deepcopy(value)


def expand(value, config, form_notes):
    expand_item = partial(expand, config=config, form_notes=form_notes)
    if isinstance(value, dict):
        return {key: expand_item(item) for key, item in value.items()}
    if isinstance(value, list):
        return [expand_item(item) for item in value]
    if isinstance(value, str) and value.startswith(CONFIG_REF):
        return lookup(config, value[len(CONFIG_REF):])
    if isinstance(value, str) and value.startswith(CONFIG_INT_REF):
        number = lookup(config, value[len(CONFIG_INT_REF):])
        if type(number) not in (int, float) or int(number) != number:
            raise ValueError(f"{value} must be a whole number for v0.8")
        return int(number)
    if isinstance(value, str) and value.startswith(FORM_NOTE_REF):
        return lookup(form_notes, value[len(FORM_NOTE_REF):])
    return value


def cue_override(draw):
    """Rebuild the legacy descriptive field from the actual v1 cue algorithm."""
    thresholds, separator, _ = draw.removeprefix("if ").partition("; else SHA256(")
    if not separator:
        raise ValueError("Unsupported cueDraw: cannot reproduce v1 cueOverride")
    return (thresholds.replace("; else if ", "; else ")
            + "; else next deterministic species/world-seed cue; all cues revealed visibly before choice")


def read_document(directory, filename, limit=None):
    """Return exact runtime bytes, accepting either authoring or expanded sources."""
    path = directory / filename
    source = path.with_suffix(".source.json")
    if filename not in DERIVED or not source.is_file():
        return read_bytes(path, limit)
    if path.exists():
        raise ValueError(f"Both {source.name} and {path.name} are present")
    recipe = load(source, limit)
    form_notes = recipe.pop("$formNotes", {})
    cooked = expand(recipe, load(directory / CONFIG, limit), form_notes)
    if filename == GAMEPLAY:
        taming = cooked["taming"]
        if taming["cueOverride"] != "$cueDraw":
            raise ValueError("cueOverride must be derived from cueDraw")
        taming["cueOverride"] = cue_override(taming["cueDraw"])
    raw = (json.dumps(cooked, ensure_ascii=False, indent=2, allow_nan=False) + "\n").encode("utf-8")
    if limit is not None and len(raw) > limit:
        raise ValueError(f"Expanded {filename} exceeds {limit} bytes")
    return raw


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source", type=Path, default=SPECS)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    source, output = args.source.resolve(), args.output.resolve()
    if source == output:
        parser.error("--output must differ from --source")
    documents = {filename: read_document(source, filename) for filename in DOCUMENTS}
    output.mkdir(parents=True, exist_ok=True)
    for filename, raw in documents.items():
        (output / filename).write_bytes(raw)


if __name__ == "__main__":
    main()
