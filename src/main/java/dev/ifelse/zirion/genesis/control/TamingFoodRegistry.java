package dev.ifelse.zirion.genesis.control;

import dev.ifelse.zirion.genesis.core.genetics.ContentId;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Startup API for item bindings. Greater suitability wins a wild contact; stack size is irrelevant. */
public final class TamingFoodRegistry {
    public record Food(ContentId founder, String itemId, int suitability, Set<String> eatingRoots) {
        public Food {
            Objects.requireNonNull(founder);
            if (itemId == null || itemId.isBlank() || suitability <= 0) throw new IllegalArgumentException("Invalid taming food");
            eatingRoots = Set.copyOf(eatingRoots);
            if (eatingRoots.stream().anyMatch(String::isBlank)) throw new IllegalArgumentException("Blank eating root");
        }
    }

    private record Key(ContentId founder, String itemId) {}
    private Map<Key, Food> foods = new HashMap<>();
    private boolean frozen;

    TamingFoodRegistry() {
        var eat = Set.of("Root_Secondary_Consume_Food_T1");
        for (String species : Set.of("wolf", "fox")) {
            var founder = ContentId.parse("genesis:" + species);
            register(new Food(founder, "Food_Wildmeat_Raw", 1, eat));
            register(new Food(founder, "Food_Beef_Raw", 2, eat));
        }
    }

    synchronized void register(Food food) {
        Objects.requireNonNull(food);
        if (frozen || foods.putIfAbsent(new Key(food.founder(), food.itemId()), food) != null)
            throw new IllegalStateException("Taming food registration is closed or duplicated");
    }

    synchronized void freeze() {
        foods = Map.copyOf(foods);
        frozen = true;
    }

    synchronized Food get(ContentId founder, String itemId) {
        return frozen ? foods.get(new Key(founder, itemId)) : null;
    }
}
