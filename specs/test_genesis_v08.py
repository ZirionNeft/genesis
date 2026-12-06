"""Cross-document and numeric acceptance tests for Genesis GDD v0.8."""
import hashlib
import json
import math
import unittest
import zipfile
from pathlib import Path
import genesis_v08_reference as ref

P=Path(__file__).parent
R=ref.RULES
CFG=ref.CONFIG
CAT=json.loads(ref.catalog_bytes('Genesis_GDD_v0.8_Content_Catalog_v1.json'))
EXPR=json.loads((P/'Genesis_v0.7_Stage_10_Expression_Rules_v2.json').read_text(encoding='utf-8'))

class TamingTests(unittest.TestCase):
    def test_four_turn_success_example(self):
        st={'trust':20,'fear':15,'turns':0,'uses':{}}
        sequence=[('offer_food','hungry'),('play_invite','curious'),('soft_voice','calm'),('gentle_touch','calm')]
        got=[]
        for act,cue in sequence:
            st=ref.tame_turn(st,act,cue)
            got.append((st['trust'],st['fear']))
        self.assertEqual(got,[(44,9),(64,5),(82,0),(100,4)])
        self.assertEqual(st['outcome'],'success')
    def test_cues_deterministic_and_server_derived(self):
        a=ref.cue_for_turn('abc','genesis:canids',0,20,15)
        self.assertEqual(a,ref.cue_for_turn('abc','genesis:canids',0,20,15))
        self.assertIn(a,R['taming']['cueDeckByFamily']['genesis:canids'])
        self.assertEqual(ref.cue_for_turn('abc','genesis:canids',2,20,80),'frightened')
        self.assertEqual(ref.cue_for_turn('abc','genesis:canids',2,20,50),'wary')
        self.assertEqual(ref.cue_for_turn('abc','genesis:canids',2,65,15),'calm')
    def test_invalid_turn_does_not_advance_or_consume(self):
        st={'trust':20,'fear':15,'turns':0,'uses':{}}
        self.assertEqual(ref.tame_turn(st,'offer_food','hungry',valid=False)['trust'],20)
        self.assertEqual(ref.tame_turn(st,'offer_food','hungry',valid=False)['turns'],0)
    def test_early_touch_is_bad_not_free(self):
        st={'trust':20,'fear':15,'turns':0,'uses':{}}
        res=ref.tame_turn(st,'gentle_touch','calm')
        self.assertEqual((res['trust'],res['fear'],res['turns']),(14,37,1))
    def test_nervous_temperament_scales_positive_fear(self):
        st={'trust':20,'fear':15,'turns':0,'uses':{}}
        nervous=ref.tame_turn(st,'gentle_approach','frightened',fear_scale=1.2)
        steady=ref.tame_turn(st,'gentle_approach','frightened',fear_scale=.85)
        self.assertEqual(nervous['fear'],34) # +19 from +16 * 1.2
        self.assertEqual(steady['fear'],29) # +14 from +16 * .85
    def test_repeat_trust_gains_fade(self):
        st={'trust':20,'fear':15,'turns':0,'uses':{}}
        vals=[]
        for _ in range(3):
            st=ref.tame_turn(st,'soft_voice','calm')
            vals.append(st['trust'])
        self.assertEqual(vals,[38,49,49])
    def test_terminal_six_turns(self):
        st={'trust':20,'fear':15,'turns':0,'uses':{}}
        for _ in range(6):st=ref.tame_turn(st,'give_space','calm')
        self.assertEqual(st['outcome'],'failure')
    def test_retained_trust_not_new_genome(self):
        self.assertEqual(ref.interrupted_trust(100),68)
        self.assertEqual(ref.interrupted_trust(20),20)
    def test_taming_number_of_actions_and_cues(self):
        self.assertEqual(len(R['taming']['actions']),6)
        self.assertEqual(len(set(x['id'] for x in R['taming']['actions'])),6)
        self.assertEqual(len(R['taming']['cueDeckByFamily']),4)

class BreedingTests(unittest.TestCase):
    def test_chance_100_quality(self):
        self.assertAlmostEqual(ref.breeding_probability(False,100,100),0.8855,places=7)
        self.assertEqual(ref.breeding_probability(True,100,100),0.95)
    def test_harmony_score_and_bonus(self):
        self.assertEqual(ref.harmony_score([100,100,50]),83)
        self.assertEqual(ref.harmony_score([100,100,100]),100)
        self.assertEqual(ref.cooldown_minutes(83),9)
        self.assertEqual(ref.cooldown_minutes(50),10)
    def test_auto_chance_not_better_than_manual(self):
        for env in range(0,101,25):
            self.assertLessEqual(ref.breeding_probability(False,env,0),ref.breeding_probability(False,env,80))
    def test_mutation_categories_disjoint_and_bounded(self):
        for tier,p in CFG['genetics']['mutation']['probabilityByTier'].items():
            self.assertLessEqual(sum(p.values()),1)
            self.assertEqual(ref.mutation_category(.01,tier),'magical')
            self.assertIsNone(ref.mutation_category(.99,tier))
        self.assertEqual(ref.mutation_category(.05,'base'),'magical')
        self.assertEqual(ref.mutation_category(.065,'base'),'physiological')
    def test_guarantee_only_after_eligible_seventh(self):
        self.assertFalse(ref.magic_guarantee_due(6,False,True))
        self.assertTrue(ref.magic_guarantee_due(7,False,True))
        self.assertFalse(ref.magic_guarantee_due(7,True,True))
        self.assertFalse(ref.magic_guarantee_due(7,False,False))

class GrowthAndDataTests(unittest.TestCase):
    def test_stage_and_growth(self):
        self.assertEqual(R['growth']['stageMinutes'],{'infant':15,'juvenile':45})
        needs={'satiety':70,'comfort':70,'rest':70}
        self.assertAlmostEqual(ref.growth_increment(15,15,needs,0),.97)
        self.assertAlmostEqual(ref.growth_increment(15,15,needs,5),1.2125)
    def test_xp_boundaries(self):
        self.assertEqual(ref.xp_total(30),17038)
        self.assertEqual(ref.xp_total(1),0)
        self.assertEqual(sum(m['xp'] for m in CAT['trainingMissions']),535)
        self.assertEqual(R['xp']['preCompanionMissionXp'].startswith('first-trail'),True)
    def test_catalog_counts_and_permissions(self):
        self.assertEqual(len(CAT['forms']),28)
        self.assertEqual(len(CAT['roles']),7)
        self.assertEqual(len(CAT['magicSpells']),5)
        self.assertEqual(len(CAT['mutations']),21)
        self.assertNotIn('mount',ref.career_roles_allowed('genesis:wolf'))
        self.assertIn('mount',ref.career_roles_allowed('genesis:horse'))
    def test_horn_gene_family_membership(self):
        self.assertEqual(set(EXPR['genes']['HORN_FORM']['families']),{'genesis:runners','genesis:heavies'})
    def test_registry_hashes(self):
        paths={'geneSchema':'Genesis_GDD_v0.7_Gene_Schema_v2.json',
               'hybridGraph':'Genesis_v0.7_Stage_02_Initial_Hybrid_Graph_v1.json',
               'expressionRules':'Genesis_v0.7_Stage_10_Expression_Rules_v2.json',
               'morphologySet':'Genesis_GDD_v0.7_Morphology_Set_v2.json'}
        for key,filename in paths.items():
            obj=json.loads((P/filename).read_text())
            canonical=json.dumps(obj,ensure_ascii=False,sort_keys=True,separators=(',',':')).encode()
            self.assertEqual(hashlib.sha256(canonical).hexdigest(), CFG['genetics']['registries'][key]['sha256'])
    def test_content_hash_matches_expression_rules(self):
        canonical=json.dumps(CAT,ensure_ascii=False,sort_keys=True,separators=(',',':')).encode()
        self.assertEqual(hashlib.sha256(canonical).hexdigest(),EXPR['catalogCompatibility']['contentCatalogSha256'])
    def test_gameplay_rules_hash_in_config(self):
        self.assertEqual(hashlib.sha256(ref.catalog_bytes('Genesis_GDD_v0.8_Gameplay_Rules.json')).hexdigest(),CFG['gameplayRules']['sha256'])
    def test_no_genetic_v1_rollback(self):
        self.assertEqual(R['references']['geneSchema'],'genesis:genes@2')
        self.assertEqual(R['references']['expressionRules'],'genesis:expression@2')
        self.assertEqual(R['references']['genesisCode'],'GEN1')
    def test_lifecycle_policy_combat_no_charges(self):
        self.assertFalse(CFG['companionLifecycle']['summon']['allowInCombat'])
        self.assertEqual(R['lifecycle']['revivalChargeCost'],0)
        self.assertEqual(CFG['companionLifecycle']['deathPolicy'],'instant')
    def test_gdd_sections_and_actions(self):
        import re
        for lang in ['RU','EN']:
            txt=(P/f'Genesis_GDD_{lang}_v0.8.md').read_text(encoding='utf-8')
            self.assertIn('v0.8',txt.splitlines()[0])
            if lang == 'EN' and '<!-- en-on-demand -->' in txt:
                self.assertIn('(Genesis_GDD_RU_v0.8.md)',txt)
                self.assertNotRegex(txt,r'(?m)^## \d+\.')
                continue
            hs=re.findall(r'^## (\d+)\.',txt,re.MULTILINE)
            self.assertEqual(hs,[str(i) for i in range(1,26)])
            self.assertIn('Genesis_GDD_v0.8_Content_Catalog_v1.json',txt)
            for a in R['taming']['actions']:
                self.assertIn('`'+a['id']+'`',txt)
    def test_zip_has_all_normative_files(self):
        z=zipfile.ZipFile(P/'Genesis_GDD_v0.8_Package.zip')
        for fn in ['Genesis_GDD_RU_v0.8.md','Genesis_GDD_EN_v0.8.md','Genesis_GDD_v0.8_Gameplay_Rules.json','Genesis_GDD_v0.8_Server_Config.json','Genesis_GDD_v0.8_Content_Catalog_v1.json']:
            self.assertEqual(z.read(fn),ref.catalog_bytes(fn))

if __name__=='__main__':unittest.main(verbosity=2)
