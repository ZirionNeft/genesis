"""Independent taming vectors using the supplied v0.8 reference arithmetic and cue hash."""
import json
from decimal import Decimal
from pathlib import Path
import sys

ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / "specs"))
import genesis_v08_reference as ref


def generate():
    expression = json.loads((ROOT / "specs/Genesis_v0.7_Stage_10_Expression_Rules_v2.json").read_text())
    rows = []
    for family in ref.RULES["taming"]["cueDeckByFamily"]:
        for temper in ("steady", "cautious", "nervous"):
            scale = Decimal(str(expression["genes"]["TEMPER"]["pairRules"][f"{temper}|{temper}"]["utility"]["fearGainScale"]))
            for trust, fear in ((20, 15), (64, 49), (65, 0), (20, 50), (20, 80), (99, 79), (14, 99)):
                for action in ref.RULES["taming"]["actions"]:
                    for uses in (0, 1, 2):
                        name = action["id"]
                        state = {"trust": trust, "fear": fear, "turns": uses, "uses": {name: uses} if uses else {}}
                        seed = f"taming-vector-{len(rows)}"
                        cue = ref.cue_for_turn(seed, family, uses, trust, fear)
                        valid = not (name == "play_invite" and fear >= ref.RULES["taming"]["panicFearAt"])
                        expected = ref.tame_turn(state, name, cue, fear_scale=scale, valid=valid)
                        rows.append(dict(family=family, temper=temper, seed=seed, action=name, before=state,
                                         cue=cue, valid=valid, expected=expected))
    return rows


if __name__ == "__main__":
    print("[" + "\n" + ",\n".join(json.dumps(row, ensure_ascii=False, separators=(",", ":")) for row in generate()) + "\n]")
