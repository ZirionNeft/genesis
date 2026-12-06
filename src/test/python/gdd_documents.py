"""Read the same design inputs as the packaged reference suite."""

import json
from pathlib import Path
import sys

ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / "tools"))
from materialize_gdd import read_document


def read(name):
    return json.loads(read_document(ROOT / "specs", name))
