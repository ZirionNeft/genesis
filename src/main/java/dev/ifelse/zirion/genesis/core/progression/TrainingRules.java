package dev.ifelse.zirion.genesis.core.progression;

import dev.ifelse.zirion.genesis.core.genetics.ContentId;

import java.util.Map;

/** Reward values from the pinned Gameplay Rules and Content Catalog. */
public record TrainingRules(Map<ContentId, Integer> missions, Map<Action, Integer> actions, int missionBond,
                            int adventureBond, int veteranAchievements) {
    public static final ContentId FIRST_TRAIL = ContentId.parse("genesis:guided_first_trail");

    public enum Action {
        SAFE_TRAINING("safeTraining"),
        MEANINGFUL_SCOUTING("meaningfulScouting"),
        AUTHORIZED_DELIVERY("authorizedDelivery"),
        DEFENSIVE_ENCOUNTER("defensiveEncounter");

        private final String key;
        Action(String key) { this.key = key; }
        public String key() { return key; }
    }

    public TrainingRules {
        missions = Map.copyOf(missions);
        actions = Map.copyOf(actions);
        if (!missions.containsKey(FIRST_TRAIL) || missions.values().stream().anyMatch(xp -> xp <= 0)
                || actions.size() != Action.values().length || actions.values().stream().anyMatch(xp -> xp <= 0)
                || veteranAchievements <= 0) throw new IllegalArgumentException("Invalid training rewards");
        GrowthRules.checkPoints(missionBond);
        GrowthRules.checkPoints(adventureBond);
    }
}
