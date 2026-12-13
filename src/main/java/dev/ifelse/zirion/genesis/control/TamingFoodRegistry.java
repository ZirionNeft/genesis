package dev.ifelse.zirion.genesis.control;

import dev.ifelse.zirion.genesis.config.NpcTamingCatalog;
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

    private final Map<ContentId, Map<String, Food>> registrations = new HashMap<>();
    private volatile Map<ContentId, Map<String, Food>> foods;

    TamingFoodRegistry() {
        var eat = Set.of("Root_Secondary_Consume_Food_T1");
        var founders = NpcTamingCatalog.bundled().bindings().stream().map(binding -> binding.observation().founder()).distinct().toList();
        for (var founder : founders) {
            register(new Food(founder, "Food_Wildmeat_Raw", 1, eat));
            register(new Food(founder, "Food_Beef_Raw", 2, eat));
        }
    }

    synchronized void register(Food food) {
        Objects.requireNonNull(food);
        if (foods != null || registrations.computeIfAbsent(food.founder(), ignored -> new HashMap<>())
                .putIfAbsent(food.itemId(), food) != null)
            throw new IllegalStateException("Taming food registration is closed or duplicated");
    }

    synchronized void freeze() {
        if (foods != null) return;
        var snapshot = new HashMap<ContentId, Map<String, Food>>();
        registrations.forEach((founder, items) -> snapshot.put(founder, Map.copyOf(items)));
        foods = Map.copyOf(snapshot);
        registrations.clear();
    }

    Food get(ContentId founder, String itemId) {
        var snapshot = foods;
        if (snapshot == null || founder == null || itemId == null) return null;
        var items = snapshot.get(founder);
        return items == null ? null : items.get(itemId);
    }
}
