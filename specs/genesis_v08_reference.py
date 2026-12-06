"""Genesis v0.8 reference gameplay arithmetic, not a Hytale implementation.
All comments intentionally in English.
"""
import json
import hashlib
from decimal import Decimal, ROUND_HALF_UP
from pathlib import Path

ROOT = Path(__file__).parent

if (ROOT / 'Genesis_GDD_v0.8_Gameplay_Rules.source.json').is_file():
    # Repository checkout; distributed reference packages contain the expanded JSON.
    import sys
    sys.path.insert(0, str(ROOT.parent / 'tools'))
    from materialize_gdd import read_document

    def catalog_bytes(filename):
        return read_document(ROOT, filename)
else:
    def catalog_bytes(filename):
        return (ROOT / filename).read_bytes()


RULES = json.loads(catalog_bytes('Genesis_GDD_v0.8_Gameplay_Rules.json'))
CONFIG = json.loads(catalog_bytes('Genesis_GDD_v0.8_Server_Config.json'))


def clamp(value, lower=0, upper=100):
    return max(lower, min(upper, value))


def half_up(value):
    return int(Decimal(str(value)).quantize(Decimal('1'), rounding=ROUND_HALF_UP))


def cue_for_turn(contact_seed, family, turn_index, trust, fear):
    if fear >= 80:
        return 'frightened'
    if fear >= 50:
        return 'wary'
    if trust >= 65:
        return 'calm'
    deck = RULES['taming']['cueDeckByFamily'][family]
    raw = (str(contact_seed) + ':tameCue:' + str(turn_index)).encode('utf-8')
    return deck[int.from_bytes(hashlib.sha256(raw).digest()[:4], 'big') % len(deck)]


def tame_turn(state, action_id, cue, fear_scale=1.0, valid=True):
    """Mutates a test state only for accepted turns; caller validates real permissions."""
    state = {'trust': state['trust'], 'fear': state['fear'],
             'turns': state.get('turns', 0), 'uses': dict(state.get('uses', {})),
             'outcome': state.get('outcome', 'ongoing')}
    if not valid:
        return state
    if state['outcome'] != 'ongoing':
        return state
    ac = next(x for x in RULES['taming']['actions'] if x['id'] == action_id)
    meets_touch = (action_id != 'gentle_touch' or (state['trust'] >= 65 and state['fear'] <= 40))
    if cue in ac['successCues'] and meets_touch:
        delta = ac['success']
    elif cue in ac['safeCues'] and meets_touch:
        delta = ac['safe']
    else:
        delta = ac['mismatch']
    uses = state['uses'].get(action_id, 0)
    dtrust, dfear = delta['trust'], delta['fear']
    if dtrust > 0:
        factors = RULES['taming']['sameActionUseFactors']
        dtrust = half_up(dtrust * factors[min(uses, len(factors)-1)])
    if dfear > 0:
        dfear = half_up(dfear * fear_scale)
    state['trust'] = clamp(state['trust'] + dtrust)
    state['fear'] = clamp(state['fear'] + dfear)
    state['uses'][action_id] = uses + 1
    state['turns'] += 1
    distinct = len(state['uses'])
    if state['fear'] >= 100:
        state['outcome'] = 'failure'
    elif state['trust'] >= 100 and state['fear'] < 80 and distinct >= 3:
        state['outcome'] = 'success'
    elif state['turns'] >= RULES['taming']['maxTurns']:
        state['outcome'] = 'failure'
    return state


def interrupted_trust(trust):
    return max(20, 20 + int((trust-20)*0.6 // 1))


def harmony_score(scores):
    assert len(scores) == 3 and all(x in (0, 50, 100) for x in scores)
    return half_up(sum(scores)/3)


def breeding_probability(same_form, environment_score, manual_score=0):
    assert 0 <= environment_score <= 100
    assert 0 <= manual_score <= 100
    base = .9 if same_form else .7
    env = .8 + .003 * environment_score
    return min(.95, base*env*(1+.15*manual_score/100))


def cooldown_minutes(score):
    return max(5.0, 10.0*(.9 if score>=80 else 1.0))


def mutation_category(u, tier):
    assert 0 <= u < 1
    probs = CONFIG['genetics']['mutation']['probabilityByTier'][tier]
    s=0.0
    for c in RULES['breeding']['mutation']['categoriesOrder']:
        s+=probs[c]
        if u<s:
            return c
    return None


def growth_increment(minutes, duration, needs, unique):
    welfare=.9+.001*sum(needs.values())/len(needs)
    return minutes/duration*welfare*(1+min(.25,.05*unique))


def xp_next(level):
    assert 1<=level<30
    return 80+18*(level-1)+3*max(0,level-10)**2


def xp_total(level):
    assert 1<=level<=30
    return sum(xp_next(k) for k in range(1,level))


def career_roles_allowed(form_id):
    catalog=json.loads((ROOT/'Genesis_GDD_v0.8_Content_Catalog_v1.json').read_text(encoding='utf-8'))
    form=next(x for x in catalog['forms'] if x['formId']==form_id)
    return tuple(form['allowedRoles'])


def magic_guarantee_due(eligible_success_count, first_magic_already_discovered, is_mastery):
    return is_mastery and not first_magic_already_discovered and eligible_success_count >= 7
