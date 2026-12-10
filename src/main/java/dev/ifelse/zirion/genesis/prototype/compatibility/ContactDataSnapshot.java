package dev.ifelse.zirion.genesis.prototype.compatibility;

import dev.ifelse.zirion.genesis.control.NativeHitInterrupt;
import org.bson.BsonDocument;
import java.util.Set;
import java.util.TreeSet;

/** Compare current data, never write an old snapshot back. Narrow active-NPC probe, not universal domain qualification. */
final class ContactDataSnapshot {
    private final BsonDocument value;
    ContactDataSnapshot(BsonDocument source) { value = project(source); }
    Set<String> differences(BsonDocument source) {
        var current = project(source); var result = new TreeSet<String>();
        var before = value.getDocument("Components"); var after = current.getDocument("Components");
        var keys = new TreeSet<>(before.keySet()); keys.addAll(after.keySet());
        for (String key : keys) {
            if (!java.util.Objects.equals(before.get(key), after.get(key))) result.add(key);
        }
        var roots = new TreeSet<>(value.keySet()); roots.addAll(current.keySet()); roots.remove("Components");
        for (String key : roots) {
            if (!java.util.Objects.equals(value.get(key), current.get(key))) result.add("<root:" + key + ">");
        }
        return Set.copyOf(result);
    }
    Set<String> paths(BsonDocument source) {
        var result = new TreeSet<String>(); paths("", value, project(source), result); return Set.copyOf(result);
    }
    Set<String> laterPaths(BsonDocument source, boolean resumedWolf) {
        var before = value.clone();
        var current = project(source);
        NativeHitInterrupt.ignoreEligibility(before);
        NativeHitInterrupt.ignoreEligibility(current);
        if (resumedWolf) {
            // The vanilla flock AI can update its working leash once it is running again.
            for (var image : java.util.List.of(before, current)) {
                var npc = image.getDocument("Components").getDocument("NPC");
                for (String field : Set.of("LeashPos", "LeashHdg", "LeashPtch")) npc.remove(field);
            }
        }
        var result = new TreeSet<String>();
        paths("", before, current, result);
        return result;
    }
    private static void paths(String path, org.bson.BsonValue before, org.bson.BsonValue after, Set<String> result) {
        if (java.util.Objects.equals(before, after)) return;
        if (before != null && after != null && before.isDocument() && after.isDocument()) {
            var keys = new TreeSet<>(before.asDocument().keySet()); keys.addAll(after.asDocument().keySet());
            for (String key : keys) paths(path + "/" + key.replace("~", "~0").replace("/", "~1"), before.asDocument().get(key), after.asDocument().get(key), result);
        } else {
            result.add(path);
        }
    }
    private static BsonDocument project(BsonDocument source) {
        var copy = source.clone(); var components = copy.getDocument("Components");
        // Ordinary locomotion/head steering is observed separately; it is expected to advance on active animals.
        for (String key : Set.of("Transform", "HeadRotation", "Velocity", "MarkedEntitySupport")) components.remove(key);
        var npc = components.getDocument("NPC"); npc.remove("RoleName"); npc.remove("PathManager");
        return copy;
    }
}
