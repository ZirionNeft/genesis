package dev.ifelse.zirion.genesis.config;

import dev.ifelse.zirion.genesis.core.content.v2.CatalogBundle;
import dev.ifelse.zirion.genesis.core.genetics.ContentId;
import dev.ifelse.zirion.genesis.core.genetics.RegistryFingerprint;
import dev.ifelse.zirion.genesis.core.genetics.RulesetVersion;
import dev.ifelse.zirion.genesis.core.wild.ObservableCanid;
import dev.ifelse.zirion.genesis.persistence.taming.ControlRoleBinding;

import java.io.InputStream;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Bundled bindings for the Hytale predator adapter. Resource data is immutable for a server run. */
public final class NpcTamingCatalog {
    private static final String RESOURCE = "/genesis/hytale/taming-npcs-v1.json";
    private static final ContentId CANIDS = ContentId.parse("genesis:canids");
    private static final Set<String> BINDING_FIELDS = Set.of("storageId", "sourceRole", "ownedRole", "founder",
            "wildRoleSha256", "ownedFingerprintId", "ownedRoleSha256", "baseWildRole", "wildRounds", "releasedRounds",
            "attackRoot", "calmReaction", "observation");
    private static final Set<String> OBSERVATION_FIELDS = Set.of("cardKey", "traitsKey", "texture", "distributionId",
            "pigmentPercent", "affinityDomain");

    private final Map<String, ControlRoleBinding> byId;
    private final Map<String, ControlRoleBinding> bySource;
    private final Map<String, ControlRoleBinding> byOwned;
    private final List<ControlRoleBinding> bindings;

    private NpcTamingCatalog(Map<String, ControlRoleBinding> byId, Map<String, ControlRoleBinding> bySource,
                             Map<String, ControlRoleBinding> byOwned) {
        this.byId = Map.copyOf(byId);
        this.bySource = Map.copyOf(bySource);
        this.byOwned = Map.copyOf(byOwned);
        this.bindings = List.copyOf(byId.values());
    }

    private static final class Bundled {
        private static final NpcTamingCatalog INSTANCE = load(NpcTamingCatalog.class.getResourceAsStream(RESOURCE));
    }

    public static NpcTamingCatalog bundled() { return Bundled.INSTANCE; }
    public List<ControlRoleBinding> bindings() { return bindings; }
    public ControlRoleBinding forId(String id) { return byId.get(id); }
    public ControlRoleBinding forSource(String role) { return role == null ? null : bySource.get(role); }
    public ControlRoleBinding forControlled(String role) { return role == null ? null : byOwned.get(role); }

    public void validateFounders(CatalogBundle catalogs) {
        for (int index = 0; index < bindings.size(); index++) {
            var observation = bindings.get(index).observation();
            var form = catalogs.hybridGraph().forms().get(observation.founder());
            if (form == null || !CANIDS.equals(form.familyId()) || !form.roots().equals(Set.of(form.id()))) {
                throw StrictJson.error("TAMING_NPCS", RESOURCE + "#/bindings/" + index + "/founder",
                        "Expected a founder in the canid family");
            }
            try {
                observation.distribution(catalogs).validate(catalogs);
            } catch (IllegalArgumentException incompatible) {
                throw StrictJson.error("TAMING_NPCS", RESOURCE + "#/bindings/" + index + "/observation",
                        "Wild distribution does not match the canid gene schema");
            }
        }
    }

    static NpcTamingCatalog load(InputStream input) {
        var root = new JsonNode(StrictJson.read(input, RESOURCE), RESOURCE + "#");
        root.keys(Set.of("version", "bindings"), "TAMING_NPCS");
        var version = root.field("version");
        version.require(version.integer() == 1, "TAMING_NPCS", "Unsupported NPC catalog version");
        var bindings = root.field("bindings");
        var byId = new LinkedHashMap<String, ControlRoleBinding>();
        var bySource = new HashMap<String, ControlRoleBinding>();
        var byOwned = new HashMap<String, ControlRoleBinding>();
        var fingerprints = new HashSet<RulesetVersion>();
        for (var entry : bindings.array()) {
            var binding = readBinding(entry);
            entry.require(byId.putIfAbsent(binding.storageId(), binding) == null, "DUPLICATE", "Duplicate storageId");
            entry.require(bySource.putIfAbsent(binding.source(), binding) == null, "DUPLICATE", "Duplicate source role");
            entry.require(byOwned.putIfAbsent(binding.controlled(), binding) == null, "DUPLICATE", "Duplicate owned role");
            entry.require(fingerprints.add(binding.wildFingerprint().reference())
                    && fingerprints.add(binding.ownedFingerprint().reference()), "DUPLICATE", "Duplicate role fingerprint ID");
        }
        bindings.require(!byId.isEmpty() && Collections.disjoint(bySource.keySet(), byOwned.keySet()),
                "TAMING_NPCS", "Expected bindings with distinct wild and owned roles");
        for (var binding : byId.values()) {
            if (binding.baseWildRole() == null) continue;
            var base = bySource.get(binding.baseWildRole());
            bindings.require(base != null && base.baseWildRole() == null, "TAMING_NPCS", "Invalid base role for " + binding.source());
        }
        return new NpcTamingCatalog(byId, bySource, byOwned);
    }

    private static ControlRoleBinding readBinding(JsonNode entry) {
        entry.keys(BINDING_FIELDS, "TAMING_NPCS");
        var storage = entry.field("storageId");
        var storageId = storage.string();
        if (!storageId.matches("[A-Z][A-Z0-9_]*")) storage.id();
        var source = assetId(entry.field("sourceRole"));
        var owned = assetId(entry.field("ownedRole"));
        var base = entry.field("baseWildRole");
        var wildId = ContentId.parse("genesis:wild_focus_" + source.toLowerCase(Locale.ROOT));
        return new ControlRoleBinding(storageId, owned, readObservation(entry.field("observation"), source, entry.field("founder").id()),
                fingerprint(wildId, 2, entry.field("wildRoleSha256")),
                fingerprint(entry.field("ownedFingerprintId").id(), 3, entry.field("ownedRoleSha256")),
                base.value().isJsonNull() ? null : assetId(base),
                positive(entry.field("wildRounds")), positive(entry.field("releasedRounds")),
                assetId(entry.field("attackRoot")), assetId(entry.field("calmReaction")));
    }

    private static ObservableCanid readObservation(JsonNode node, String source, ContentId founder) {
        node.keys(OBSERVATION_FIELDS, "TAMING_NPCS");
        var pigment = node.field("pigmentPercent");
        var weights = pigment.array().stream().map(JsonNode::integer).toList();
        pigment.require(weights.size() == 3 && weights.stream().allMatch(weight -> weight >= 0 && weight <= 100)
                && weights.stream().mapToInt(Integer::intValue).sum() == 100,
                "TAMING_NPCS", "Expected three pigment percentages summing to 100");
        var texture = node.field("texture");
        return new ObservableCanid(source, founder, node.field("cardKey").string(), node.field("traitsKey").string(),
                texture.value().isJsonNull() ? null : texture.string(), node.field("distributionId").id(), weights,
                node.field("affinityDomain").string());
    }

    private static int positive(JsonNode node) {
        int value = node.integer();
        node.require(value > 0, "TAMING_NPCS", "Expected a positive round limit");
        return value;
    }

    private static String assetId(JsonNode node) {
        var value = node.string();
        node.require(value.matches("[A-Za-z][A-Za-z0-9_]*"), "TAMING_NPCS", "Invalid Hytale asset ID");
        return value;
    }

    private static RegistryFingerprint fingerprint(ContentId id, int revision, JsonNode node) {
        var digest = node.string();
        node.require(digest.matches("[0-9a-f]{64}"), "TAMING_NPCS", "Invalid role SHA-256");
        return new RegistryFingerprint(new RulesetVersion(id, revision), digest);
    }
}
