# Genesis — Game Design & Technical Specification v0.8

**Purpose:** normative gameplay and engineering rules for a standalone Hytale mod: concise overview (sections 1–12) and exact step-by-step procedures (13–25). Discussion history and test reports are excluded. Attached JSON registries contain the complete normative tables. Numeric values are initial playtest targets, not measured Hytale NPC stats.

## 1. The game

Observe an **existing vanilla animal** → tame it → research inherited traits → choose parents → play Harmony or use automation → receive **one Life Spark** with a fixed genome → inspect, store or disperse it → manifest an infant → care, train and choose an adult role. The aim is meaningful choices and discovery, **not mandatory mutation grinding**.

Genesis is standalone: no required mods, no global takeover of other NPCs and no cloned vanilla founders. Optional integration uses a versioned public API. Death and difficulty are configurable per server. Extra inbreeding penalties are not included (pedigrees are retained).

## 2. Terms and invariants

- A **gene** is an inherited trait with two **variants**, one from each parent. The **genetic makeup** is the collection of these pairs; **expression** determines observable traits and potential.
- A **nonexpressed** variant and an **undiscovered** variant are different states. Carriers of different recessive variants may look alike; **distinct expressed morphology must remain visibly distinguishable**.
- A **founder species** is a candidate vanilla animal; **historical form** records lineage (e.g., wolf–fox); **effective genetic form** reflects inherited founder markers; a **breed** is a registered player line.
- A **Life Spark** is an unmanifested future companion, never currency or a live NPC. A **Genesis Code** describes genetics but grants no survival-mode spawn entitlement.
- Genome, pedigree and `creatureId` remain stable. XP, age, current condition, owner and cargo are separate data. Minigames, training and revival never rewrite inherited genes.
- The server authorizes each meaningful action; retries are idempotent and cannot duplicate Sparks, companions or inventory.

## 3. Founders and hybrid graph

**Four families × seven forms = 28**: three founders (`A,B,C`), three pairs (`AB,AC,BC`) and a three-way hybrid (`ABC`). Stable IDs and names are listed below. Binding to a vanilla NPC requires verification of its real Role ID, model, animations and rig. Missing vanilla founders remain unavailable; **do not fabricate replacements**.

| Family | A | B | C | AB | AC | BC | ABC |
|---|---|---|---|---|---|---|---|
| `canids` | **Wolf** (`wolf`) | **Fox** (`fox`) | **Hyena** (`hyena`) | **Wolfox** (`wolf_fox`) | **Wolfhyena** (`wolf_hyena`) | **Foxhyena** (`fox_hyena`) | **Trifang** (`canid_triad`) |
| `runners` | **Horse** (`horse`) | **Deer** (`deer`) | **Antelope** (`antelope`) | **Manehorn** (`horse_deer`) | **Stepestrider** (`horse_antelope`) | **Windhoof** (`deer_antelope`) | **Tristrider** (`runner_triad`) |
| `heavies` | **Bison** (`bison`) | **Boar** (`boar`) | **Mosshorn** (`mosshorn`) | **Tuskbison** (`bison_boar`) | **Ironback** (`bison_mosshorn`) | **Mosstusk** (`boar_mosshorn`) | **Thunderback** (`heavy_triad`) |
| `avians` | **Raven** (`raven`) | **Owl** (`owl`) | **Hawk** (`hawk`) | **Moonwing** (`raven_owl`) | **Shadowflight** (`raven_hawk`) | **Duskwing** (`owl_hawk`) | **Starwing** (`avian_triad`) |

**Breeding:** within-family only. Historical founder sets merge: `roots(child) = roots(A) ∪ roots(B)` and resolve to a graph node. Examples: `AB×A→AB`, `AB×C→ABC`, `ABC×A→ABC`. This records **lineage**, not genetic share; backcrossing can restore founder-like physiology without erasing hybrid history. Cross-family breeding is forbidden. Future graph additions use new immutable IDs without reinterpreting existing forms or codes.

The complete symmetric matrix and all 112 unique allowed combinations are defined by `Genesis_v0.7_Stage_02_Initial_Hybrid_Graph_v1.json`.

## 4. Genetics and phenotype calculation

**Only supported genetic baseline:** `geneSchema v2`, `expressionRules v2`, `morphologySet v2`; `hybridGraph v1` and `GEN1` are independent protocol versions. No genetic v1 support. A genome has 23 common genes, family-specific genes and three diploid `HERITAGE_1..3` markers (six founder copies): **26 pairs** for canids, **27** for runners/heavies and **28** for avians.

For every gene, a child independently receives one copy from each parent; a new mutation is applied only after ordinary inheritance. The six `HERITAGE` copies control the founder-species contribution to physiology. Historical form **never determines base stats**.

**Deterministic stat rule for `x`:**

```text
Base[x] = Σfounder (copies[founder] / 6) × founderBase[x]
Multiplier[x] = clamp(1 + Σgene percentDelta[x], 0.75, 1.35)
Stat[x] = roundHalfUp(max(minStat[x], Base[x] × Multiplier[x] + Σgene flatDelta[x]))
```

HP, damage, armor, stamina, cargo slots and sense radius are integers; speed is rounded to two decimals. Example: wolf (120 HP, 5.30 speed) × fox (80 HP, 6.00 speed), 3:3 founder copies and otherwise neutral variants → **100 HP, 5.65 blocks/s**. Age, training, role, conditions and gear apply **after** genetic potential.

| Gene | One special copy | Two special copies |
|---|---|---|
| `BODY_FRAME` | HP +8%, speed −3% | HP +16%, speed −6% |
| `LIMB_FORM` | speed +2%, HP −2% | speed +4%, HP −4% |
| `MUSCLE` | attack +5%, attack stamina cost +3% | attack +10%, cost +6% |
| `BONE_STRENGTH` | armor +1, speed −2% | armor +2, speed −4% |
| `ENDURANCE` | stamina +8 | +16 |
| `SENSES` | sense +2 blocks | +4 blocks |
| `COAT_DENSITY` | cold damage −5%, heat stamina cost +3% | −10%, +6% |

Dominant, recessive and intermediate expression is explicit. Spotted patterns and glowing eyes require two expressed variants; carriers can be visually indistinguishable. The complete pair tables and validation live in `Genesis_GDD_v0.7_Gene_Schema_v2.json` and `Genesis_v0.7_Stage_10_Expression_Rules_v2.json`.

**Visuals:** genome-derived body/head/ears/tail/limbs/coat/pigment/horns/wings/beak states select age-compatible model bindings. Missing mandatory genes, rules or rig/part assets fail closed; never substitute an approximate animal. Hytale model/animation compatibility still requires integration testing.

## 5. Concrete starting content

These are **neutral level-1 adult reference values**. Hybrid values represent illustrative balanced `HERITAGE` copies, never form-based fixed stats. All seven stats (HP, attack, armor, speed, stamina, cargo, senses), allowed roles, 21 mutation types and eight missions are normative in `Genesis_GDD_v0.8_Content_Catalog_v1.json`.

| Form | HP | Attack | Armor | Speed, b/s |
|---|---:|---:|---:|---:|
| Wolf (`wolf`) | 120 | 16 | 7 | 5.30 |
| Fox (`fox`) | 80 | 11 | 3 | 6.00 |
| Hyena (`hyena`) | 135 | 18 | 6 | 4.80 |
| Horse (`horse`) | 155 | 9 | 7 | 7.50 |
| Deer (`deer`) | 115 | 10 | 4 | 6.70 |
| Antelope (`antelope`) | 95 | 9 | 3 | 8.00 |
| Bison (`bison`) | 220 | 20 | 12 | 4.10 |
| Boar (`boar`) | 165 | 18 | 9 | 4.80 |
| Mosshorn (`mosshorn`) | 245 | 16 | 15 | 3.50 |
| Raven (`raven`) | 65 | 8 | 2 | 7.00 |
| Owl (`owl`) | 75 | 10 | 3 | 6.30 |
| Hawk (`hawk`) | 70 | 12 | 2 | 8.10 |
| Wolfox (`wolf_fox`) | 100 | 14 | 5 | 5.65 |
| Wolfhyena (`wolf_hyena`) | 128 | 17 | 7 | 5.05 |
| Foxhyena (`fox_hyena`) | 108 | 15 | 5 | 5.40 |
| Trifang (`canid_triad`) | 112 | 15 | 5 | 5.37 |
| Manehorn (`horse_deer`) | 135 | 10 | 6 | 7.10 |
| Stepestrider (`horse_antelope`) | 125 | 9 | 5 | 7.75 |
| Windhoof (`deer_antelope`) | 105 | 10 | 4 | 7.35 |
| Tristrider (`runner_triad`) | 122 | 9 | 5 | 7.40 |
| Tuskbison (`bison_boar`) | 193 | 19 | 11 | 4.45 |
| Ironback (`bison_mosshorn`) | 233 | 18 | 14 | 3.80 |
| Mosstusk (`boar_mosshorn`) | 205 | 17 | 12 | 4.15 |
| Thunderback (`heavy_triad`) | 210 | 18 | 12 | 4.13 |
| Moonwing (`raven_owl`) | 70 | 9 | 3 | 6.65 |
| Shadowflight (`raven_hawk`) | 68 | 10 | 2 | 7.55 |
| Duskwing (`owl_hawk`) | 73 | 11 | 3 | 7.20 |
| Starwing (`avian_triad`) | 70 | 10 | 2 | 7.13 |

**21 mutation types:** six cosmetic, six positive physiological, four positive behavioral, one magical awakening and four adverse. Each targets a specific gene (pigment, pattern, eyes, tail, ears, coat, muscles, bones, endurance, healing, metabolism, senses, temperament, training, production or arcana). A new variant is not necessarily expressed; expression follows the inherited pair. Positive traits may have trade-offs.

## 6. Taming, breeding and magical progression

**Vanilla NPC adoption:** first voluntary observation stores a separate fixed-genome `WildCandidateRecord` without modifying or copying the animal. Successful taming safely attaches Genesis ownership to **the same NPC**. Check permission, founder availability and safe takeover before committing; otherwise decline without cloning.

Starting values: trust **20/100**, fear **15/100**; four ordinary successes may reach the 100 trust threshold. Fear at 100 ends contact. Quick taming unlocks after three successful tamings of a species. Reaction timers are optional.

**Breeding:** requires eligible adult parents, proper conditions and a reserved Cradle slot. Harmony has three brief untimed rounds (environment, contact, resonance). Automation unlocks after three successful family breedings, or immediately when the minigame is disabled.

```text
C = 0.90 (same form), 0.70 (different forms in same family), otherwise 0
E = 25 × (shelter + foodWater + rest + safeSpace)   # each flag 0 or 1
M = clamp(0.8 + 0.003 × E, 0.8, 1.1)
H = roundHalfUp((round1 + round2 + round3) / 3)   # each 0, 50 or 100; auto = 0
P(success) = min(0.95, C × M × (1 + 0.15 × H / 100))
```

Manual `score ≥ 80` also reduces the next parental cooldown by **10%**, even when success probability is capped at 95%. Base cooldown **10 min**, minimum 5 min. Harmony affects **success and cooldown only**, never inherited variants or mutation probabilities. The server commits one deterministic attempt and `generationSeed`; reconnects and UI restarts cannot reroll it.

**New mutation chances per successful eligible offspring:** cosmetic **5%**, physiological **4.5%**, behavioral **2.5%**; magical **6% / 12% / 22%** depending on family research tier. At most one new mutation event per offspring. Tiers require varied wild observations, routes, hybrid discovery and gene comparison, not repetitive breeding. Focused mastery guarantees the **first** magical discovery per player/family within **7 eligible successful births**; it neither selects a specific spell nor modifies ordinary Mendelian inheritance. Other routes are finding wild arcane lineages (tentative 3% / 12% by environment) and learning nonheritable role abilities.

## 7. Life Sparks and Genesis Code

Successful breeding creates **exactly one** Spark with fixed genetics and ancestry, not a live NPC. Initial Cradle capacity is **16**, upgraded **48**. Players can inspect discovered traits, compare, retain, filter, disperse without material refund or manifest an infant. **Unknown traits are never automatically discarded by default.** Manifestation consumes one Spark exactly once.

**Two formats:** a public passport reveals no hidden variants; the full inheritable code is controlled by `genesisCode.visibility`: `always` or `after_analysis` (default). Export is not a free survival spawn entitlement.

```text
GEN1.BASE64URL_NO_PADDING(UTF8(RFC8785_CANONICAL_JSON)).CRC32_HEX8
```

The code references the exact form, gene pairs, visual seed, extensions and immutable registry IDs/versions/SHA-256 hashes. CRC32 catches accidental corruption, **not forged provenance**. Current XP, ownership, gear, life state and revival permission are excluded. Import validates manifests, genes, assets and server authorization; missing *critical* extensions fail closed without side effects. `GEN1` is a transport version, not genetic v1.

## 8. Growth, XP, roles and abilities

**Stages:** infant (stationary nursery presentation, satiety/comfort/rest, ~**15 min**), juvenile (mobile companion and training, **45 min**), adult (full roles, breeding, combat/riding), veteran (earned mastery, not biological aging). XP never bypasses age gates and is not inherited. Level cap: **30**.

```text
Δgrowth = Δminutes / stageDuration × welfareMultiplier × (1 + min(0.25, 0.05 × uniqueCareMilestones))
XP_to_next(level) = 80 + 18×(level−1) + 3×max(0, level−10)^2
XP_total(level30) = 17038
```

Care bonuses apply only to **future** elapsed time. Offline growth is capped at **240 min** per absence, with no passive XP or unrepeatable rewards; missed lessons remain available later. Validated XP events are idempotent. Repeating one context in 20 min has novelty multipliers **1 / 0.4 / 0.1 / 0** without penalizing real diverse activity. Veteran requires level ≥25, bond ≥75 and achievements; mentoring grants at most +10% XP without stacking.

**Roles:** an adult chooses an anatomy/genetics-eligible role and can retrain without losing total XP. Follow/Stay/ReturnHome never randomly fail due to bond. Role skills unlock at **12 / 20 / 28** with two active role ability slots. Full effect definitions are in the JSON catalog.

| Role | Main purpose | Abilities at 12 / 20 / 28 |
|---|---|---|
| Guardian (`guard`) | Intercepts a threat within 10 blocks; never aggros neutrals | Shield: −20% ally damage for 5s, 35s CD / Hold: 25% slow for 3s, 40s CD / Guard ring: 5-block radius, −10% group damage for 6s, 70s CD |
| Hunter (`hunter`) | Targeted commanded attack; no automatic neutral hunting | Precise strike: +15% for one hit, 20s CD / Pursuit: +15% speed for 5s, 35s CD / Coordinated strike: +10% player damage to marked target for 5s, 75s CD |
| Mount (`mount`) | Carries one rider on an eligible adult rig; requires saddle | Smooth ride: −20% travel stamina drain / Sprint: +20% speed for 4s, 40s CD / Traverse: −30% terrain speed penalty |
| Hauler (`hauler`) | Cargo inventory based on body capacity | Packing: +2 slots if rig allows / Balanced load: −20% full-load stamina drain / Caravan: −15% route time out of combat |
| Scout (`scout`) | Marks engine-visible targets within senseRadius | Attention: +4 blocks scouting range / Trail: shows last seen target location for 10s, 30s CD / Overview: +8 radius for 8s, 90s CD |
| Producer (`producer`) | Produces 1 species-appropriate common resource per 20 min of active care, max 6/day | Gentle care: 18-min cycle / Harvest: +1 common resource on every third completed cycle / Comfort: preserves cycle across a pause up to 15min |
| Support (`support`) | Assistance: +5% ally stamina recovery within 6 blocks | Encourage: +15 ally stamina, 35s CD / Assist: −10% incoming damage to one ally for 5s, 45s CD / Harmony: 8s +10% group stamina regen within 6 blocks, 75s CD |

**Innate magic:** one active spell when `ARCANA` and a compatible `ELEMENT` are expressed; age/training unlock gates still apply. Noninherited role skills are a separate progression route.

| Element | Spell | Effect | Cooldown / stamina |
|---|---|---|---|
| `ember` | Ember burst | 6 magic damage to one target within 8 blocks | 20 s / 20 |
| `mist` | Mist veil | Reduces noncombat NPC detection radius by 30% for 5s; never hides from players | 35 s / 25 |
| `verdant` | Verdant pulse | Restores 16 HP to one ally; cannot revive or exceed max HP | 40 s / 30 |
| `storm` | Storm mark | 5 magic damage and 15% slow for 2s | 35 s / 25 |
| `stone` | Stone mantle | −15% damage taken by owner for 6s; does not stack with identical aura | 45 s / 30 |

## 9. Dismissal, summoning, death and revival

**Dismiss** is not death and consumes no revival allowance. **Summon** recreates the same companion projection with the same `creatureId`; at most one interactive NPC projection is valid at once. **Summoning in combat is disabled by default**: `summon.allowInCombat=false`, 10-second post-combat grace. Operators can change it. Existing companions remain active when combat starts; dismissal has its own rules. Check combat both before the durable transition and before the NPC becomes interactive.

**Server-selected death policies:**

| `deathPolicy` | After lethal damage | Recovery |
|---|---|---|
| `instant` (default) | Companion returns alive to reserve | Free, normal summon |
| `revival_station` | Awaits an altar or allowed world point | Free station interaction |
| `permadeath` | Final death | None |

**No Life Charges, Spark payments or other revival currency.** `maxRevives=null` means unlimited successful restorations, `0` means none, and positive integers set a quota. Increment **once on successful recovery**, never on dismissal or opening an altar. Exhaustion leads to final death. Operators set restored HP/stamina, temporary stat penalties, ability locks and summon protection. Genetics, XP, skills, bond, pedigree and cargo persist; permanent-death tombstones remain in the lineage.

## 10. Persistence and interoperability

**The durable Genesis record is authoritative; world NPCs are projections.** Use a stable `creatureId`, unique Sparks and `operationId`, revision/CAS, `activationEpoch`, operation journal and durable outbox. Offspring creation, Spark consumption, inventory transfers and revival require atomic checks. Reconciliation repairs world/store divergence after crashes. ECS saves and provider records **are not assumed to form one transaction**.

**Pluggable providers:** `auto`, `hytale_native`, `sqlite`, `postgresql`. Each must meet equivalent uniqueness, idempotency, concurrent-write and recovery guarantees. `auto` favors native Hytale storage when verified strong enough, otherwise SQLite. If a provider fails required integrity checks, refuse risky operations; do not silently start an empty replacement store. Cross-provider migration is explicit and backed up.

Never change unrelated NPCs. Genesis owns only voluntarily adopted creatures; safe release restores earlier behavior. Unknown critical extensions and registry versions fail closed. Namespaced public API events require explicit write permissions.

## 11. Onboarding and balancing targets

A skippable, resumable **Field Guide** teaches: (1) tracks → (2) observation → (3) taming → (4) commands → (5) gene analysis → (6) partner choice/Harmony → (7) Cradle/Spark → (8) care, growth and roles. Disabled/unavailable features are skipped. The guide grants no free pets or hidden genetic data.

**Playtest targets, not observed facts:** first companion ~11–16 min active play; first hybrid ~39–48 min; adult hybrid ~99–109 min calendar time. Arcane mutations are **optional**: varied research, 6/12/22% rates and one-time protection against unlucky streaks replace mandatory grind. XP rewards varied accomplishments and eight introductory quests rather than command spam, without a global daily XP cap. Each of the seven roles should have situational value.

## 12. Configuration, registries and release gates

**Single authoritative server config:** `Genesis_GDD_v0.8_Server_Config.json`. It defines code visibility, minigames, breeding chance/cooldowns, Sparks, growth, XP, magic research, death/summon rules, storage providers and the guide. The full JSON is not duplicated here. Operators may change difficulty but cannot silently change existing genomes or Genesis Code meaning.

**Normative registries:**

1. `Genesis_GDD_v0.7_Gene_Schema_v2.json` — gene definitions, legal variants and `HERITAGE`.
2. `Genesis_v0.7_Stage_02_Initial_Hybrid_Graph_v1.json` — 28 forms, all breeding pairs, immutable IDs.
3. `Genesis_v0.7_Stage_10_Expression_Rules_v2.json` — exact expression formulas, pair rules, limits.
4. `Genesis_GDD_v0.7_Morphology_Set_v2.json` — anatomical slots and age rigs.
5. `Genesis_GDD_v0.8_Content_Catalog_v1.json` — forms, stats, roles, spells, mutations, tutorials.

**Release gates:** no cloned vanilla NPCs; complete graph and gene coverage; genome-derived stats match anatomy; verified `GEN1` reproduction; hidden genes remain private; crash-safe no-duplication behavior; reliable storage providers; summon/death policies; accessible training and minigames; genuine player balance validation. Hytale Role IDs/assets, animation, combat, UI and native-storage transaction semantics remain **integration gates**, not established capabilities.


**Detailed per-action procedures are in sections 13–25; where short summaries and detailed procedures differ, the detailed procedure and the corresponding v0.8 JSON take precedence.**

## 13. Common protocol for gameplay actions

- A **turn** is one server-accepted player choice with defined prerequisites and consequences. The UI displays eligible choices, the animal's visible cue, the expected direction of meter changes, and rejection reasons. It does not leak hidden genetic variants.
- Operation flow: `validate → reserve → resolve → commit → project → notify`. The server records `operationId`, state before/after, selected seed, and outcome. The client sends an **action ID**, never a reward amount, chance, minigame score, or final genome.
- Invalid commands (permission, distance, missing item, age, concurrent operation) consume **no turn**. A valid but poor choice consumes one turn and changes the meters as defined.
- Apply modifiers first, round where specified, and clamp meters to declared ranges. All timers are server controlled. Repeating an `operationId` returns its committed result without reissuing a reward.
- v0.8 numbers are **normative initial playtest defaults**, not measurements of actual Hytale NPCs. Their machine-readable source is `Genesis_GDD_v0.8_Gameplay_Rules.json`. Operators may override only explicitly exposed policy values.

## 14. Search, observation, and preparation to tame

**Player flow:** locate a trace/animal → approach within 16 blocks → choose Observe → complete eight seconds of inspection → read the species card and visible traits → begin contact within six blocks.

- Observation reveals species, family, visible features, and a clear **behavior cue**: hungry, curious, playful, calm, wary, or frightened. It never reveals unexpressed variants or a full Genesis Code.
- The first observation creates only a server-side `WildCandidateRecord` with a stable seed and genotype. It does **not** duplicate or claim the vanilla NPC or change its AI. Reobserving that candidate cannot reroll its genes.
- If an animal disappears, its chunk is unavailable, safe ownership transfer is unsupported, or another mod holds incompatible authority, stop **before** changing ownership, genotype, or NPC. Another player's owned animal cannot be taken without permission.
- Cues are revealed **before** selecting an action. They use text and symbols in addition to color. Reflex timers are not mandatory.

## 15. Taming: exact turns, meter changes, and outcomes

**At contact start:** trust `20/100`, fear `15/100`; up to **six accepted turns**. Success requires trust 100, fear below 80, and at least three different actions. At fear 80–99 the animal is panicking and approaching or touching it is especially risky; calming is still possible. Fear 100 ends the attempt. Running out of turns before success also fails; the wild animal remains alive.

**Cue generation each turn:** the server first tests fear: `F>=80` → frightened, `F>=50` → wary; otherwise `T>=65` → calm. For all other states use the family cue deck from `Gameplay_Rules.json`: compute `SHA256(UTF8(contactSeed + ":tameCue:" + turnIndex))`, interpret the first four bytes as an unsigned integer, and take modulo cue deck length. `turnIndex` starts at zero and advances only on an accepted turn. The cue is revealed to the client before choosing but is never client selected.

**Table convention:** `+24 / −6` means **trust +24, fear −6**. A matching cue is the ideal animal response; a safe cue gives a smaller result; all other cues follow the mismatch column. Item/range/permission validation occurs **before consuming a turn**.

| Action | Matching cues: T/F | Safe cues: T/F | Other cues: T/F |
|---|---|---|---|
| Offer suitable food (`offer_food`) | hungry, curious +24 / -6 | calm +12 / -2 | -2 / +12 |
| Invite to play (`play_invite`) | playful, curious +20 / -4 | calm +10 / +0 | -2 / +12 |
| Speak softly (`soft_voice`) | calm, wary +18 / -8 | frightened, curious, hungry +8 / -4 | +4 / +0 |
| Approach slowly (`gentle_approach`) | curious, calm +18 / +2 | hungry, playful +8 / +4 | -4 / +16 |
| Give space (`give_space`) | wary, frightened +12 / -18 | calm, curious, hungry, playful +8 / -12 | +8 / -12 |
| Make gentle contact (`gentle_touch`) | calm +30 / +4 (trust>=65; fear<=40) | — +0 / +0 | -6 / +22 |

**Gentle touch succeeds only** at trust ≥65, fear ≤40, visible calm behavior, and distance ≤2.5 blocks. Touching prematurely while physically in range is a **bad choice with a penalty**, not a free invalid request.

**Temperament:** `TEMPER` scales **positive fear gains** only: steady ×0.85, cautious ×1.00, nervous ×1.20; round half up. Negative fear deltas stay unchanged, as do trust gains. Cues are observable but do not directly expose the hidden `TEMPER` variant.

**Anti-spam:** the first use of an action gives 100% of its positive trust gain, the second 60%, the third and later 0%. Negative outcomes and fear changes are retained. Repeated Give Space still calms an animal but cannot farm trust.

**Example successful contact:** (`contactSeed=example-170`, `genesis:canids` family); `T/F` is trust/fear. Each visible cue is appropriate to the chosen move.

| Turn | Cue | Action | Trust / fear delta | T/F after |
|---|---|---|---|---|
| Start | — | — | — | **20 / 15** |
| 1 | Hungry | Offer suitable food | +24 / −6 | **44 / 9** |
| 2 | Curious | Invite to play | +20 / −4 | **64 / 5** |
| 3 | Calm | Speak softly | +18 / −8 | **82 / 0** |
| 4 | Calm | Make gentle contact | +30 / +4 | **100 / 4** |

- **Poor choice:** show a short explanation (too sudden, not hungry, etc.) and apply the meters. One mistake need not doom the contact. At six turns or fear 100, show failure feedback.
- **Interruption:** retain the same candidate and `20 + floor((T−20)×0.6)` trust (minimum 20); fear cools toward its baseline. Retry is allowed after 180 seconds. Disconnect/reopen cannot reroll candidate genotype.
- **Food:** one suitable ordinary food item is consumed when a valid Offer Food turn resolves. Invalid commands consume no item.
- **Suitable food (semantic categories):** wolf/hyena require protein feed; fox accepts protein or berries; horse, deer, antelope, bison and mosshorn accept forage; boar accepts roots or forage; raven accepts seeds or protein; owl/hawk accept protein. These are **semantic tags**, not fabricated Hytale item IDs: the engine adapter maps them to actual safe items. If there is no valid mapping, Offer Food is disabled for that species while other actions remain usable.

**Successful adoption:** one atomic `adopt` takes authority over the **existing** NPC after safety checks, creates one `creatureId`, and keeps the frozen genotype. If the minigame is disabled, after observation and explicit confirmation the server resolves up to six normal turns. At each step compute actual, post-modifier/clamp deltas and choose the legal action maximizing `ΔT − max(ΔF,0) + 0.5×max(−ΔF,0)`, breaking ties by lexical action ID. When no legal action exists, return `NO_VALID_ACTION` without consuming a turn. The same limits, food and failure rules apply; neither the candidate nor its genes is rerolled. After three tamings of a species an optional condensed UI unlocks, but it cannot guarantee success or alter genes.

## 16. Selecting parents, enclosure, and Harmony

**Eligibility:** both animals are alive adults, members of the same genetic family, authorized to breed, within 12 blocks in a shared safe enclosure, each at welfare ≥40/100, and neither on cooldown or in another session. **Reserve exactly one Spark slot** before starting. Cross-family breeding remains forbidden regardless of apparent resemblance.

**Environment score:** four independent requirements worth **0 or 25** each: (1) shelter — covered resting area within eight blocks; (2) food/water — two suitable food portions and accessible water within eight blocks; (3) rest — two non-overlapping eligible resting spots within eight blocks; (4) safety — navigable enclosure without an active hostile NPC within twelve blocks or a lethal environmental hazard. Their sum `E=0..100` is shown to the player. Multiplier: `M = clamp(0.8+0.003×E, 0.8, 1.1)`.

**Three manual Harmony rounds:**

| Round | Player sees | Correct: 100 | Safe: 50 | Wrong: 0 |
|---|---|---|---|---|
| 1. Habitat | Four environment indicators | Choose the response for the weakest indicator | Choose an already adequate indicator | Choose an inappropriate response |
| 2. Parent cues | Both animals' visible behaviors | Select a non-stressing interaction | Pause and observe | Force interaction against their cues |
| 3. Rhythm | A visible three-symbol pattern | Reproduce all three | Reproduce two of three | Match zero or one |

**Round 1 does not edit blocks or change E:** the environment is frozen before the attempt, and the player only recognizes its needs. Actual enclosure improvement happens between attempts.

`H = roundHalfUp((r1+r2+r3)/3)` where each round gives 0/50/100. Automatic breeding uses `H=0`. Reaction time does not affect scoring. Harmony never changes inherited gene probabilities.

**Success chance:** `P = min(0.95, P_base × M × (1+0.15×H/100))`. `P_base=0.90` for parents of the same historical form in one family, `0.70` for different forms within that family. With `E=100,H=100`, a mixed-form pairing succeeds at **88.55%**; the same-form pairing reaches the 95% cap. At `H>=80`, parental cooldown shortens from ten to **nine** minutes; otherwise ten; global floor five. Thus manual play can still offer a benefit at the chance cap.

**Transaction:** reserve slot and commit `operationId`, parents, environment and random seed → resolve three rounds or automatic mode → single success check → once-only inheritance and optional mutation upon success → create one Life Spark or no Spark → commit cooldown and release failed reservation. A disconnect can resume the same operation for 120 seconds; at timeout `H=0`, but the result cannot be rerolled. Quitting a bad manual game does not improve it by switching to auto.

**Inheritance and form:** each parent contributes one copy of **every** gene; then at most one eligible new mutation event occurs. The child's historical node is derived from the union of lineage roots via `hybridGraph v1`; physiology derives from `HERITAGE_1..3` and `expressionRules v2`. Missing required rigs/assets prevent manifestation, not genome substitution.

## 17. Genetic study, mutations, and magic progression

**Study:** open a genetic card, choose Analyze (12 seconds); reveal **up to four previously unknown complete gene pairs** (both variants of each pair), in stable deterministic order. Scans have a 30-second cooldown; all 26–28 gene pairs require no more than seven successful scans. Repeating an already completed scan does not yield endless research. Known variants are recorded per player and family. A public passport cannot reveal undiscovered variants.

**Magic research tiers:**

| Tier | Unlock | New magical mutation per successful eligible offspring |
|---|---|---:|
| Base | Unlocked immediately | 6% |
| Discovery | Analyze two different wild family candidates and finish one research route | 12% |
| Mastery | Register a pair hybrid in the family, finish two different advanced challenges, compare two genomes | 22% |

**At most one mutation per child:** one categorical draw over disjoint outcomes in stable order `magic → physiological → behavioral → cosmetic → none`. Base probabilities are **6% + 4.5% + 2.5% + 5%**, increasing the magic entry to 12% or 22% at later tiers. If the selected category has no eligible variant for this child, no mutation occurs and the category is not rerolled. Select uniformly among eligible mutation IDs in stable order. Parent-to-child inheritance is unchanged.

**Bad-luck protection:** mastery offers the first magic mutation in that player's family **no later than the seventh qualifying successful offspring** from focused breeding with `ARCANA quiet/quiet` after normal inheritance. Only qualifying successful offspring count; failed attempts, other families, and ineligible offspring do not advance the meter. The guarantee is once per player and family, does not choose an exact element, and does not award materials.

**Alternative paths:** discover already existing magic inheritance in the wild (`3%` ordinary candidate; `12%` affinity-tagged candidate as playtest assumptions), or learn **non-heritable** skills through normal progression. Magic is not mandatory for a viable companion. XP, feeding, or rituals never rewrite inherited genes.

**Knowledge policy:** `genesisCode.visibility=always` exposes the full code immediately; `after_analysis` shows only researched variants and an opaque public passport until full disclosure. A full `GEN1` represents genetics, not ownership, XP, inventory, or free-spawn permissions. Exports, Spark filters, networking and notifications must not leak unknown data.

## 18. Life Sparks and Cradle: six actions

**Capacity:** initial Cradle holds 16 Life Sparks; upgraded Cradle 48. A Spark is created **only** by successful breeding, contains fixed genes, parents, and registry versions, and is not a live NPC.

| Action | Requirement and effect |
|---|---|
| Inspect | Reveal only genetics allowed by server knowledge policy, expressed traits, and provenance. |
| Compare | Compare two Sparks or a Spark and a companion using only **known** variants; unknown values appear as `?`. |
| Keep | Store Spark in Cradle using its reserved slot; no extra slot is consumed. |
| Tag | Add a local purpose tag such as “mount line” without changing inheritance. |
| Disperse | Permanently destroy Spark with confirmation, **no refunded resources and no Life Charges**; unknown traits block automatic dispersal by default. |
| Manifest | Check nursery slot, compatible assets and owner permission; atomically consume one Spark and create **one** infant with a fresh `creatureId`. |

Automatic filtering requires explicit opt-in. A condition involving an unknown trait resolves to **KEEP**, never a guessed answer. Repeated disperse/manifest commands cannot consume a second Spark or create a second companion. If a required model is unavailable, the Spark remains safely in storage with an actionable error.

## 19. Nursery, welfare, and growth

**Life stages:** infant is a stationary nursery representation for approximately 15 minutes; juvenile becomes a mobile NPC with commands and training for approximately 45 minutes; adult gains roles, riding, production, and breeding; veteran is an earned mastery status, not old age.

**Welfare meters:** satiety, comfort, rest each range `0..100` and start at 70. Every **ten active world minutes** they decrease by 8, 6, and 5 respectively. Absence never causes permanent genetic harm, default death from neglect, or passive XP.

| Care choice | Meter delta | Bond on first distinct use in this life stage |
|---|---|---:|
| Feed | Satiety +25 | +2 |
| Make nest comfortable | Comfort +22 | +2 |
| Settle to rest | Rest +25 | +2 |
| Gentle play | Comfort +10 | +3 |
| Observe reaction | No welfare change | +1 |

All meters cap at 100. The same care type may restore a need at most every three minutes; repeating it never grants another bond or growth milestone. A **distinct care activity** counts once per stage for a +5% modifier to **future** growth speed, capped at +25% total.

**Future growth increment:** over `dt` minutes in the current stage, `Δgrowth = dt / stageDuration × (0.9+0.001×mean(threeNeeds)) × (1+min(0.25,0.05×distinctMilestones))`. Recompute after any meter or milestone change without retroactively applying new multipliers. A transition preserves `creatureId`, genotype, parents, owner and bond. Concurrent transitions and summoning form one coordinated projection change.

**Offline:** up to 240 minutes of growth progress per absence; no free XP, revive count, or research awards. A player returning after infant/juvenile development can complete missed lessons on the adult. Care improves engagement but is never a mandatory real-time waiting wall.

## 20. XP, training, bond, and veterans

**Experience:** general level 1–30. XP to next level `80+18×(l−1)+3×max(0,l−10)^2`; total XP to level 30 is **17,038**. Biological maturity never depends on XP. XP is awarded **after verified accomplishments**, not for pressing commands repeatedly.

**Eight first-time missions:**

| Mission | XP | Confirmation condition |
|---|---:|---|
| Discover a trail of a real wild animal (`guided_first_trail`) | 50 | One unique server-verified completion; replay = 0 XP |
| Guide companion through three distinct landmarks (`route_landmarks`) | 65 | One unique server-verified completion; replay = 0 XP |
| Complete three distinct obstacle types (`varied_obstacles`) | 75 | One unique server-verified completion; replay = 0 XP |
| Retrieve a useful item from a marked location (`real_retrieval`) | 50 | One unique server-verified completion; replay = 0 XP |
| Complete defensive command in a safe training scenario (`safe_response`) | 60 | One unique server-verified completion; replay = 0 XP |
| Discover and mark two different object categories (`field_recon`) | 85 | One unique server-verified completion; replay = 0 XP |
| Transport real cargo between authorized points (`practical_delivery`) | 70 | One unique server-verified completion; replay = 0 XP |
| Complete first task for chosen role (`role_introduction`) | 80 | One unique server-verified completion; replay = 0 XP |

Each mission rewards XP **once**, totaling 535 XP. A **first trail** discovered before owning any companion yields one pending account-bound credit: 50 XP is claimed once by the first eligible juvenile companion. It cannot be duplicated or assigned to multiple companions. Additional **meaningful** repeatable events may grant: safe training 15 XP, new scouting 18, real delivery 25, validated defensive encounter 25. Repeating the same source within 20 minutes yields multipliers **1 / 0.4 / 0.1 / 0** on successive awards (XP rounded down). Different routes, objects, and opponents can be different legitimate events when verified by the server. There is no global daily XP cap.

**Bond (`0..100`):** the first distinct care action per stage grants its table amount, the first completed mission +3, a validated adventure +2. Repeating Follow/Stay commands gives zero. Bond helps sophisticated abilities but must not randomly suppress basic commands.

**Veteran:** adult, level **≥25**, bond **≥75**, and at least three distinct verified achievements. Veteran status grants neither immortality nor heritable acquired traits. Mentoring grants at most +10% XP to meaningful juvenile training; several mentors do not stack.

## 21. Roles: selection, commands, and abilities

**Role selection:** only for adults if computed anatomy and `forms[*].allowedRoles` allow it. Choose the primary role from the companion card. Retraining at a safe resting site has a ten-minute cooldown and preserves general XP, bond and acquired history; incompatible equipment goes to safe storage. Up to two **active learned role abilities** can be equipped, unlocked at levels 12/20/28.

**Basic commands:** `Follow` stays within a safe following distance; `Stay` waits; `ReturnHome` goes to an assigned location; `Assist/Attack` requires a valid hostile target and role permissions. Validate owner, alive state, world, and navigation. Basic commands cannot circumvent a combat summon restriction through teleporting, and cannot randomly fail based on low bond.

**Combat activation:** requires an eligible hostile target in range, valid path/line of effect, enough stamina, unlocked ability, no lockout, and cooldown complete. Only after validation does the server spend stamina and set a cooldown **once**. A pre-execution rejection spends nothing; a replayed request cannot double the effect. Server-side PvP permissions, safe zones and neutral protection always apply.

**Stamina cost for activating learned role abilities (level 12 / 20 / 28):** `guard 20/25/35`, `hunter 15/25/30`, `mount 0/25/0`, `hauler 0/0/0`, `scout 0/15/25`, `producer 0/0/0`, `support 20/25/30`. Zero-cost abilities here are passive: they require no manual activation, carry no cooldown, and do not occupy the two active skill slots. Other effects, durations, and cooldowns are defined below. Only the selected role can be used.

| Role | Base action | Level 12 | Level 20 | Level 28 |
|---|---|---|---|---|
| Guardian | Intercepts a threat within 10 blocks; never aggros neutrals | Shield: −20% ally damage for 5s, 35s CD | Hold: 25% slow for 3s, 40s CD | Guard ring: 5-block radius, −10% group damage for 6s, 70s CD |
| Hunter | Targeted commanded attack; no automatic neutral hunting | Precise strike: +15% for one hit, 20s CD | Pursuit: +15% speed for 5s, 35s CD | Coordinated strike: +10% player damage to marked target for 5s, 75s CD |
| Mount | Carries one rider on an eligible adult rig; requires saddle | Smooth ride: −20% travel stamina drain | Sprint: +20% speed for 4s, 40s CD | Traverse: −30% terrain speed penalty |
| Hauler | Cargo inventory based on body capacity | Packing: +2 slots if rig allows | Balanced load: −20% full-load stamina drain | Caravan: −15% route time out of combat |
| Scout | Marks engine-visible targets within senseRadius | Attention: +4 blocks scouting range | Trail: shows last seen target location for 10s, 30s CD | Overview: +8 radius for 8s, 90s CD |
| Producer | Produces 1 species-appropriate common resource per 20 min of active care, max 6/day | Gentle care: 18-min cycle | Harvest: +1 common resource on every third completed cycle | Comfort: preserves cycle across a pause up to 15min |
| Support | Assistance: +5% ally stamina recovery within 6 blocks | Encourage: +15 ally stamina, 35s CD | Assist: −10% incoming damage to one ally for 5s, 45s CD | Harmony: 8s +10% group stamina regen within 6 blocks, 75s CD |

**Mount:** one rider on an eligible adult rig with a saddle; dismount safely before dismissal. No riding infants, incompatible bodies or unavailable companions. **Hauler:** cargo slot count follows calculated genetics, equipment, and eligible rig; cargo never exists in two projections. **Scout:** marks only server-visible, authorized targets; no leaking entities through walls. **Producer:** one ordinary item per 20 minutes of active care, up to six standard cycles a day. The symbolic output must map to a real server item ID or production is disabled for that form. **Guard/Hunter:** respond only to valid hostility and commands, not arbitrary neutrals. **Support:** helps allies but never grants a free revive.

**Innate spells:** an expressed `ARCANA` with eligible `ELEMENT` gives inherited potential; adult age/training gates still apply. One active innate spell at a time. Exact effect, cost and cooldown are normative in the catalog:

| Element / spell | Effect | Cooldown | Stamina |
|---|---|---:|---:|
| `ember` — Ember burst | 6 magic damage to one target within 8 blocks | 20 s | 20 |
| `mist` — Mist veil | Reduces noncombat NPC detection radius by 30% for 5s; never hides from players | 35 s | 25 |
| `verdant` — Verdant pulse | Restores 16 HP to one ally; cannot revive or exceed max HP | 40 s | 30 |
| `storm` — Storm mark | 5 magic damage and 15% slow for 2s | 35 s | 25 |
| `stone` — Stone mantle | −15% damage taken by owner for 6s; does not stack with identical aura | 45 s | 30 |

## 22. Dismissal, summoning, death, and revival: exact transitions

**Dismissal:** `WORLD_ACTIVE → DISMISSED` preserves `creatureId`, cargo, XP and genes. Instant outside combat; when the server permits combat dismissal, use a four-second damage-interruptible channel followed by a 15-second cooldown. Riders must dismount first. Dismissal is not death and **never consumes** a revive.

**Summon:** `DISMISSED → WORLD_ACTIVE`, no more than once every five seconds. Validate owner, life state, duplicate projection, world, safe spawn within eight blocks, and player combat. **Default forbids summons during PvE/PvP**, with ten seconds after combat ends (`summon.allowInCombat=false`). If combat begins after commit but before the NPC becomes active, compensate back to `DISMISSED`. An already summoned animal stays present when combat starts.

**Operator-selected death policy:**

| Policy | On lethal damage | Recovery requirement | Recovery state |
|---|---|---|---|
| `instant` | Return alive companion to reserve | Ordinary permitted summon | Full HP/stamina, no penalty |
| `revival_station` | Enter `REVIVAL_WAITING` | Revival Altar or registered world point, permission and revive quota | 60% HP, 50% stamina, ×0.9 stats for 180s, ability lock for 30s |
| `permadeath` | Enter `FINAL_DEAD` | None | Historical record and pedigree remain |

`maxRevives=null` means unlimited; `0` disallows recovery; `N>0` caps **successful** revivals and then yields `FINAL_DEAD`. Only the **same companion** may return: no clones, Life Sparks, Life Charges, or other payment. A successful revival increments the count once; simply opening the altar or receiving a failed response does not. Spawn protection lasts three seconds. XP, skills, pedigree, cargo and genes remain intact. Owner death normally dismisses a living companion.

## 23. Storage, transitions, and failures in gameplay

**Observe vanilla animal:** persist candidate and seed without replacing the animal. **Adopt:** validate exclusive ownership claim, commit one atomic operation, then hand over behavior through a verified adapter. **Breed:** reserve one Spark slot, bind parents and seed, produce at most one result. **Manifest:** consume one Spark for one `creatureId`. **Grow:** keep the same identity and replace only world projection. **Dismiss/summon:** use one `activationEpoch` to fence out stale NPCs. **Die/revive:** commit life state and counters only in the authoritative server store.

A durable outbox plus reconciliation bridges transactions and NPC creation/deletion; a stale projection with an old epoch cannot become interactive. Require uniqueness, idempotency keys, CAS, and replay-safe item transfers. A native Hytale provider is permitted only if it fulfills the same integrity contract as SQLite/PostgreSQL; otherwise write operations fail closed. Provider migration needs explicit backup and full-record verification.

Config and server commands are versioned. Role, ownership, genome, or effects are **never** trusted from an unsigned client payload. Unknown required genetic extensions are rejected; unknown optional cosmetic extensions cannot corrupt stat calculation. No other mod is mandatory.

## 24. Field Guide: exact player journey

| Step | Player action | Completion criterion | Assistance |
|---|---|---|---|
| 1. Find traces | Locate real wild animal/tracks | Eligible candidate found | Show an example trail; never spawn a substitute NPC |
| 2. Observe | Choose Observe and finish 8s | Species and cue card visible | Explain visual and textual behavior signals |
| 3. Tame | Make 3–6 meaningful actions; increase trust | Successful `adopt` | Show both meters and how Give Space works |
| 4. Commands | Use Follow, Stay, ReturnHome | Three verified outcomes | Mark a safe route; no combat required |
| 5. Genetic card | Analyze an eligible variant | First genetic discovery | Distinguish visible, hidden, and unknown |
| 6. Breeding | Select compatible adults; play Harmony | First Spark created | Show all four habitat factors and chance before confirm |
| 7. Cradle | Inspect, tag, manifest Spark | Infant created | Explain irreversible dispersal and fixed genetics |
| 8. Grow and specialize | One care action, one training, grow adult | Valid adult role assigned | Explain training does not rewrite genes |

The guide is optional, skippable, resumable, and free of mandatory reflex timers. When a feature is server-disabled or a vanilla source animal unavailable, skip the relevant objective with a clear explanation. No tutorial step grants a free companion, Spark, rare gene, or unauthorized access. Complete tuning source: `Genesis_GDD_v0.8_Server_Config.json`.

## 25. Required acceptance tests for v0.8

1. Every action has **preconditions → choice → meter/resource delta → durable commit → result/error**. Invalid requests consume no turns; valid poor choices have explainable consequences.
2. The section 15 sample yields **100/4** in four turns; failure/panic/repeat use/nervous temperament/disconnect remain deterministic. Adopting never clones the vanilla NPC.
3. Harmony rounds and success probability are server-scored; replaying one `operationId` produces at most one Spark. Genes are inherited independently of Harmony score.
4. Mutations have at most one event per offspring, with stable probability buckets and guarantees; `HORN_FORM` permits both `genesis:runners` and `genesis:heavies`.
5. Care only changes declared needs/bond/future growth; offline time never farms XP. Missed training remains available to adults.
6. XP, role access, spell costs/effects and level gates match the content registry. Ineligible roles are not offered; replaying an event cannot grant duplicate XP.
7. Dismissal, combat summon denial, death, and recovery preserve one `creatureId`, without payment items or duplicates.
8. All normative JSON, registry SHA-256, and RU/EN examples agree. Missing required Hytale API or assets yield an explicit unsupported state, never silent substitution.
