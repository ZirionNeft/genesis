package dev.ifelse.zirion.genesis.prototype.compatibility;

import com.hypixel.hytale.server.npc.asset.builder.BuilderSupport;
import com.hypixel.hytale.server.npc.corecomponents.timer.SensorTimer;
import com.hypixel.hytale.server.npc.corecomponents.timer.builders.BuilderSensorTimer;
import com.hypixel.hytale.server.npc.util.IAnnotatedComponent;
import com.hypixel.hytale.server.npc.util.Timer;
import com.hypixel.hytale.server.core.asset.type.attitude.Attitude;
import com.hypixel.hytale.server.npc.corecomponents.entity.filters.EntityFilterAttitude;
import com.hypixel.hytale.server.npc.corecomponents.combat.ActionAttack;
import com.hypixel.hytale.server.npc.corecomponents.combat.builders.BuilderActionAttack;
import com.hypixel.hytale.server.npc.corecomponents.audiovisual.ActionSpawnParticles;
import com.hypixel.hytale.server.npc.corecomponents.audiovisual.builders.BuilderActionSpawnParticles;
import com.hypixel.hytale.server.npc.corecomponents.PositionSource;
import org.joml.Vector3d;
import org.joml.Vector3f;
import org.joml.Vector3fc;
import com.hypixel.hytale.protocol.ModelParticle;
import com.hypixel.hytale.protocol.Color;
import com.hypixel.hytale.protocol.Direction;
import com.hypixel.hytale.protocol.EntityPart;
import com.hypixel.hytale.server.npc.corecomponents.movement.SensorNav;
import com.hypixel.hytale.server.npc.corecomponents.movement.builders.BuilderSensorNav;
import com.hypixel.hytale.server.npc.movement.NavState;
import com.hypixel.hytale.server.npc.role.Role;
import com.hypixel.hytale.server.npc.util.expression.ExecutionContext;
import com.hypixel.hytale.server.npc.components.Timers;
import com.hypixel.hytale.server.npc.corecomponents.utility.ActionResetInstructions;
import com.hypixel.hytale.server.npc.corecomponents.utility.builders.BuilderActionResetInstructions;
import org.bson.*;
import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.util.*;

import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.component.ComponentAccessor;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import com.hypixel.hytale.server.npc.instructions.ExecutionSupport;
import com.hypixel.hytale.server.npc.corecomponents.ISensorEntityCollector;
import com.hypixel.hytale.builtin.encountermanager.npc.EncounterMemberCollector;
import com.hypixel.hytale.builtin.tagset.TagSetPlugin;
import com.hypixel.hytale.builtin.tagset.config.NPCGroup;
import com.hypixel.hytale.server.npc.corecomponents.entity.filters.EntityFilterNPCGroup;
import com.hypixel.hytale.server.npc.corecomponents.entity.filters.builders.BuilderEntityFilterNPCGroup;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;

import static org.junit.jupiter.api.Assertions.*;

class NativeParameterPinsTest {
    @Test void equalGroupIndexDoesNotProveEqualMembers() throws Exception {
        var sourceGroups = groups("Fox"); var targetGroups = groups("Wolf");
        var source = groupPins(groupFilter(7), sourceGroups); var target = groupPins(groupFilter(7), targetGroups);
        assertTrue(sourceGroups.tagInSet(7, 2));
        assertFalse(targetGroups.tagInSet(7, 2));
        assertEquals(source.contextSha256(), target.contextSha256());
        assertEquals(source.objects(), target.objects());
        assertThrows(IllegalArgumentException.class, () -> source.requireMatch(target));
    }
    @Test void nativeNestedGroupIncludesExcludesAndSpecialMembersAreCaptured() throws Exception {
        var base = npcGroup("Base", "F*", "Wolf"); var removed = npcGroup("Removed", "Wolf");
        var root = npcGroup("ProbeTargets", "Player", "Self");
        groupField(root, "includedGroupTags", new String[]{"Base"}); groupField(root, "excludedGroupTags", new String[]{"Removed"});
        var indices = groupIndices(); indices.put("Base", 8); indices.put("Removed", 9);
        var symbols = groupSymbols(); symbols.put("Player", 0); symbols.put("Self", 1);
        var lookup = new TagSetPlugin.TagSetLookup(); lookup.putAssetSets(Map.of("Base", base, "Removed", removed, "ProbeTargets", root), indices, symbols);
        var snapshot = groupPins(groupFilter(7), lookup); var group = snapshot.npcGroups().get(7);
        assertEquals(Set.of(0, 1, 2), group.members().keySet());
        assertFalse(lookup.tagInSet(7, 3));
        assertEquals(NativeNpcGroups.Kind.PLAYER, group.members().get(0).kind());
        assertEquals(NativeNpcGroups.Kind.SELF, group.members().get(1).kind());
        assertEquals("Fox", group.members().get(2).name());
        assertEquals(snapshot, NativeParameterPins.Snapshot.decode(copy(snapshot.bson())));
    }
    @Test void groupCopiesDistinguishEmptyFromMissingAndBindMemberNames() throws Exception {
        var lookup = groups("Fox"); var captured = groupPins(groupFilter(7), lookup);
        lookup.getSet(7).clear();
        assertEquals("Fox", captured.npcGroups().get(7).members().get(2).name());
        var empty = groupPins(groupFilter(7), lookup);
        assertTrue(empty.npcGroups().get(7).members().isEmpty());
        assertThrows(IllegalArgumentException.class, () -> captured.requireMatch(empty));
        assertThrows(UnsupportedOperationException.class, () -> captured.npcGroups().clear());
        assertThrows(UnsupportedOperationException.class, () -> captured.npcGroups().get(7).members().clear());
        assertThrows(IllegalArgumentException.class, () -> groupPins(groupFilter(8), lookup));
        var changedName = new NativeNpcGroups.Group(7, "ProbeTargets", Map.of(2, new NativeNpcGroups.Member(2, NativeNpcGroups.Kind.BUILDER, "DifferentBuilder")));
        var remapped = new NativeParameterPins.Snapshot(captured.contextSha256(), captured.objects(), Map.of(7, changedName));
        assertThrows(IllegalArgumentException.class, () -> captured.requireMatch(remapped));
    }
    @Test void incompleteExtraneousAndMismatchedGroupDefinitionsAreRejected() throws Exception {
        var snapshot = groupPins(groupFilter(7), groups("Fox")); var group = snapshot.npcGroups().get(7);
        assertThrows(IllegalArgumentException.class, () -> new NativeParameterPins.Snapshot(snapshot.contextSha256(), snapshot.objects()));
        var extra = new NativeNpcGroups.Group(8, "Other", Map.of());
        assertThrows(IllegalArgumentException.class, () -> new NativeParameterPins.Snapshot(snapshot.contextSha256(), snapshot.objects(), Map.of(7, group, 8, extra)));
        assertThrows(IllegalArgumentException.class, () -> new NativeParameterPins.Snapshot(snapshot.contextSha256(), snapshot.objects(), Map.of(7, extra)));
        assertThrows(IllegalArgumentException.class, () -> groupPins(groupFilter(-1), groups("Fox")));
        assertThrows(IllegalArgumentException.class, () -> groupPins(groupFilter(65536), groups("Fox")));
    }
    @Test void groupReplacementDuringNativeCaptureIsRejected() throws Exception {
        var lookup = groups("Fox"); var target = npcGroup("ProbeTargets", "Wolf");
        var artifact = NativeTimerCheckpoint.verifyArtifact();
        assertThrows(IllegalArgumentException.class, () -> NativeNpcGroups.capture(artifact, Set.of(7), lookup, i -> {
            lookup.putAssetSets(Map.of("ProbeTargets", target), groupIndices(), groupSymbols());
            return "ProbeTargets";
        }, i -> new NativeNpcGroups.Member(i, NativeNpcGroups.Kind.BUILDER, "Fox")));
        var foreign = new TagSetPlugin.TagSetLookup() {
            @Override public it.unimi.dsi.fastutil.ints.IntSet getSet(int id) { throw new AssertionError("Do not call foreign lookup"); }
        };
        assertThrows(IllegalArgumentException.class, () -> NativeNpcGroups.capture(artifact, Set.of(7), foreign, i -> "ProbeTargets",
                i -> new NativeNpcGroups.Member(i, NativeNpcGroups.Kind.BUILDER, "Fox")));
    }
    @Test void changedGroupMembershipStopsPreparedTimerRestoration() throws Exception {
        var source = groupPins(groupFilter(7), groups("Fox")); var target = groupPins(groupFilter(7), groups("Wolf"));
        var timer = new Timer(); timer.start(37, 37, 12, 80, 2, false); var timers = new Timers(new Timer[]{timer});
        var scope = new NativeTimerCheckpoint.Scope(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), RoleProbeProfile.FOX);
        var checkpoint = NativeTimerCheckpoint.capture(NativeTimerCheckpoint.verifyArtifact(), scope, timers); timer.setValue(4);
        assertThrows(IllegalArgumentException.class, () -> NativeAiCheckpoint.applyAfterPreflight(List.of(
                () -> checkpoint.prepareRestore(scope, timers), () -> { source.requireMatch(target); return () -> { }; })));
        assertEquals(4, timer.getValue());
    }
    @Test void groupCodecIsClosedAndRejectsDuplicateOrForgedMembers() throws Exception {
        var valid = groupPins(groupFilter(7), groups("Fox")).bson();
        var missing = copy(valid); missing.remove("NpcGroups");
        var duplicate = copy(valid); duplicate.getArray("NpcGroups").add(duplicate.getArray("NpcGroups").getFirst());
        var unknown = copy(valid); unknown.getArray("NpcGroups").getFirst().asDocument().put("Unknown", BsonNull.VALUE);
        var repeatedMember = copy(valid); var members = repeatedMember.getArray("NpcGroups").getFirst().asDocument().getArray("Members"); members.add(members.getFirst());
        var forged = copy(valid); forged.getArray("NpcGroups").getFirst().asDocument().getArray("Members").getFirst().asDocument().put("Kind", new BsonString("PLAYER"));
        for (var invalid : List.of(missing, duplicate, unknown, repeatedMember, forged)) assertThrows(IllegalArgumentException.class, () -> NativeParameterPins.Snapshot.decode(invalid));
        assertThrows(IllegalArgumentException.class, () -> new NativeNpcGroups.Member(2, NativeNpcGroups.Kind.SELF, "Self"));
        assertThrows(IllegalArgumentException.class, () -> new NativeNpcGroups.Member(0, NativeNpcGroups.Kind.BUILDER, "Player"));
        assertThrows(IllegalArgumentException.class, () -> new NativeNpcGroups.Group(7, "ProbeTargets", Map.of(3, new NativeNpcGroups.Member(2, NativeNpcGroups.Kind.BUILDER, "Fox"))));
    }
    @Test void groupReferenceAndMembershipCountsAreBounded() {
        var tooManyReferences = groupObjects(java.util.stream.IntStream.range(0, 257).boxed().toList());
        assertThrows(IllegalArgumentException.class, () -> NativeNpcGroups.references(tooManyReferences));
        var members = new TreeMap<Integer, NativeNpcGroups.Member>();
        for (int i = 2; i < 4098; i++) members.put(i, new NativeNpcGroups.Member(i, NativeNpcGroups.Kind.BUILDER, "Builder" + i));
        var groups = new TreeMap<Integer, NativeNpcGroups.Group>();
        for (int i = 0; i < 16; i++) groups.put(i, new NativeNpcGroups.Group(i, "Group" + i, members));
        var refs = new ArrayList<>(groups.keySet()); var atLimit = new NativeParameterPins.Snapshot("a".repeat(64), groupObjects(refs), groups);
        assertEquals(65536, atLimit.npcGroups().values().stream().mapToInt(g -> g.members().size()).sum());
        groups.put(16, new NativeNpcGroups.Group(16, "Group16", members)); refs.add(16);
        assertThrows(IllegalArgumentException.class, () -> new NativeParameterPins.Snapshot("a".repeat(64), groupObjects(refs), groups));
        members.put(4098, new NativeNpcGroups.Member(4098, NativeNpcGroups.Kind.BUILDER, "Builder4098"));
        assertThrows(IllegalArgumentException.class, () -> new NativeNpcGroups.Group(7, "ProbeTargets", members));
    }
    private static Map<String, NativeParameterPins.Values> groupObjects(List<Integer> indices) {
        var pin = new NativeParameterPins.ArrayPin(EntityFilterNPCGroup.class.getName(), "includeGroups", "int[]", indices.stream().map(Object::toString).toList());
        return Map.of("node/0", new NativeParameterPins.Values(EntityFilterNPCGroup.class.getName(), List.of(), List.of(pin)));
    }
    private static EntityFilterNPCGroup groupFilter(int group) {
        return new EntityFilterNPCGroup(new BuilderEntityFilterNPCGroup() {
            @Override public int[] getIncludeGroups(BuilderSupport ignored) { return new int[]{group}; }
            @Override public int[] getExcludeGroups(BuilderSupport ignored) { return null; }
        }, null);
    }
    private static TagSetPlugin.TagSetLookup groups(String... included) throws ReflectiveOperationException {
        var group = npcGroup("ProbeTargets", included);
        var lookup = new TagSetPlugin.TagSetLookup(); lookup.putAssetSets(Map.of("ProbeTargets", group), groupIndices(), groupSymbols());
        return lookup;
    }
    private static NPCGroup npcGroup(String id, String... included) throws ReflectiveOperationException {
        var group = new NPCGroup(id); groupField(group, "includedRoles", included); return group;
    }
    private static void groupField(NPCGroup group, String name, String[] value) throws ReflectiveOperationException {
        var field = NPCGroup.class.getDeclaredField(name); field.setAccessible(true); field.set(group, value);
    }
    private static Object2IntOpenHashMap<String> groupIndices() { var result = new Object2IntOpenHashMap<String>(); result.put("ProbeTargets", 7); return result; }
    private static Object2IntOpenHashMap<String> groupSymbols() { var result = new Object2IntOpenHashMap<String>(); result.put("Fox", 2); result.put("Wolf", 3); return result; }
    private static NativeParameterPins.Snapshot groupPins(IAnnotatedComponent root, TagSetPlugin.TagSetLookup lookup) throws IOException {
        var artifact = NativeTimerCheckpoint.verifyArtifact(); var context = NativeBindingContext.read(artifact, roots(root), Map.of());
        var objects = NativeParameterPins.readObjects(artifact, context, Map.of());
        var groups = NativeNpcGroups.capture(artifact, NativeNpcGroups.references(objects), lookup, i -> "ProbeTargets", i -> switch (i) {
            case 0 -> new NativeNpcGroups.Member(0, NativeNpcGroups.Kind.PLAYER, "Player");
            case 1 -> new NativeNpcGroups.Member(1, NativeNpcGroups.Kind.SELF, "Self");
            case 2 -> new NativeNpcGroups.Member(2, NativeNpcGroups.Kind.BUILDER, "Fox");
            case 3 -> new NativeNpcGroups.Member(3, NativeNpcGroups.Kind.BUILDER, "Wolf");
            default -> throw new IllegalArgumentException("Unknown fixture symbol");
        });
        var snapshot = new NativeParameterPins.Snapshot(context.snapshot().sha256(), objects, groups); snapshot.validateContext(context.snapshot()); return snapshot;
    }
    @Test void sensorPriorityOrderAndItsDerivedMappingArePinnedIndependentlyOfFilterMembership() {
        var source = selection("HOSTILE", "NEUTRAL"); var target = selection("NEUTRAL", "HOSTILE");
        assertEquals(new HashSet<>(source.attitudes()), new HashSet<>(target.attitudes()));
        assertNotEquals(source, target);
        assertEquals(0, source.priorities().get(Attitude.HOSTILE.ordinal()));
        assertEquals(1, target.priorities().get(Attitude.HOSTILE.ordinal()));
        assertEquals(source, NativeSensorSelection.Pin.decode(copy(source.bson())));
        assertThrows(UnsupportedOperationException.class, () -> source.attitudes().clear());
        assertThrows(UnsupportedOperationException.class, () -> source.priorities().clear());
        var badMapping = new ArrayList<>(source.priorities()); badMapping.set(Attitude.HOSTILE.ordinal(), 1);
        assertThrows(IllegalArgumentException.class, () -> new NativeSensorSelection.Pin(source.owner(), source.name(), source.type(), source.attitudes(), badMapping, null));
        assertThrows(IllegalArgumentException.class, () -> selection("HOSTILE", "HOSTILE"));
        assertThrows(IllegalArgumentException.class, () -> selection("UNKNOWN"));
    }
    @Test void nativeCollectorDurationIsPinnedWithoutExecutingTheCollector() throws Exception {
        var field = sensorField("collector");
        var source = NativeSensorSelection.read(field, new EncounterMemberCollector(12.5f));
        var equivalent = NativeSensorSelection.read(field, new EncounterMemberCollector(12.5f));
        var target = NativeSensorSelection.read(field, new EncounterMemberCollector(24));
        assertEquals(source, equivalent); assertNotEquals(source, target); assertEquals("41480000", source.rememberFor());
        var defaults = NativeSensorSelection.read(field, ISensorEntityCollector.DEFAULT);
        assertEquals(NativeSensorSelection.DEFAULT_COLLECTOR, defaults.type());
        assertTrue(defaults.attitudes().isEmpty()); assertNull(defaults.rememberFor());
        for (var pin : List.of(source, defaults)) assertEquals(pin, NativeSensorSelection.Pin.decode(copy(pin.bson())));
    }
    @Test void missingAndForeignSensorDependenciesAreRejectedBeforeTheirMethodsRun() throws Exception {
        var field = sensorField("collector");
        assertThrows(IllegalArgumentException.class, () -> NativeSensorSelection.read(field, null));
        var foreign = new ISensorEntityCollector() {
            @Override public void init(Ref<EntityStore> ref,
                    ExecutionSupport support, ComponentAccessor<EntityStore> accessor) { throw new AssertionError("Do not invoke collector"); }
            @Override public void collectMatching(Ref<EntityStore> ref,
                    Ref<EntityStore> target, ComponentAccessor<EntityStore> accessor) { throw new AssertionError("Do not invoke collector"); }
            @Override public void collectNonMatching(Ref<EntityStore> target,
                    ComponentAccessor<EntityStore> accessor) { throw new AssertionError("Do not invoke collector"); }
            @Override public boolean terminateOnFirstMatch() { throw new AssertionError("Do not invoke collector"); }
            @Override public void cleanup() { throw new AssertionError("Do not invoke collector"); }
        };
        assertThrows(IllegalArgumentException.class, () -> NativeSensorSelection.read(field, foreign));
        assertTrue(NativeSensorSelection.parameter(sensorField("prioritiser")));
        assertFalse(NativeSensorSelection.parameter(sensorField("npcPrioritiser")));
        assertFalse(NativeSensorSelection.parameter(sensorField("playerPrioritiser")));
    }
    @Test void selectionMismatchStopsAllPreparedNativeWrites() throws IOException {
        var source = selectionSnapshot(selection("HOSTILE", "NEUTRAL")); var target = selectionSnapshot(selection("NEUTRAL", "HOSTILE"));
        var timer = new Timer(); timer.start(37, 37, 12, 80, 2, false); var timers = new Timers(new Timer[]{timer});
        var scope = new NativeTimerCheckpoint.Scope(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), RoleProbeProfile.FOX);
        var checkpoint = NativeTimerCheckpoint.capture(NativeTimerCheckpoint.verifyArtifact(), scope, timers); timer.setValue(4);
        assertThrows(IllegalArgumentException.class, () -> NativeAiCheckpoint.applyAfterPreflight(List.of(
                () -> checkpoint.prepareRestore(scope, timers), () -> { source.requireMatch(target); return () -> { }; })));
        assertEquals(4, timer.getValue());
    }
    @Test void selectionCodecRejectsMissingUnknownDuplicateAndInconsistentData() {
        var pin = selection("HOSTILE", "NEUTRAL"); var valid = selectionSnapshot(pin).bson();
        var missing = copy(valid); missing.getArray("Objects").getFirst().asDocument().remove("Selections");
        var unknown = copy(valid); firstSelection(unknown).put("Unknown", BsonNull.VALUE);
        var duplicate = copy(valid); var pins = duplicate.getArray("Objects").getFirst().asDocument().getArray("Selections"); pins.add(pins.getFirst());
        var wrongMapping = copy(valid); firstSelection(wrongMapping).getArray("Priorities").set(Attitude.HOSTILE.ordinal(), new BsonInt32(-1));
        var wrongName = copy(valid); firstSelection(wrongName).put("Name", new BsonString("collector"));
        var unknownType = copy(valid); firstSelection(unknownType).put("Type", new BsonString("Other"));
        var unknownAttitude = copy(valid); firstSelection(unknownAttitude).getArray("Attitudes").set(0, new BsonString("OTHER"));
        var oversized = copy(valid); firstSelection(oversized).put("Attitudes", new BsonArray(Collections.nCopies(1024, new BsonString("HOSTILE"))));
        for (var invalid : List.of(missing, unknown, duplicate, wrongMapping, wrongName, unknownType, unknownAttitude, oversized)) {
            assertThrows(IllegalArgumentException.class, () -> NativeParameterPins.Snapshot.decode(invalid));
        }
        var scalar = new NativeParameterPins.Pin(pin.owner(), pin.name(), "int", "1");
        assertThrows(IllegalArgumentException.class, () -> new NativeParameterPins.Values("Native", List.of(scalar), List.of(), List.of(), List.of(), List.of(), List.of(pin)));
    }
    @Test void selectionValuesAreIncludedInTheSharedElementLimit() {
        var selection = selection("IGNORE", "HOSTILE", "NEUTRAL", "FRIENDLY", "REVERED");
        assertEquals(10, selection.elementCount());
        var array = array("int[]", Collections.nCopies(1024, "0"));
        var values = new NativeParameterPins.Values("Native", List.of(), List.of(array), List.of(), List.of(), List.of(), List.of(selection));
        var objects = new TreeMap<String, NativeParameterPins.Values>(); for (int i = 0; i < 63; i++) objects.put("node/" + i, values);
        var atLimit = new NativeParameterPins.Snapshot("a".repeat(64), objects);
        assertEquals(atLimit, NativeParameterPins.Snapshot.decode(copy(atLimit.bson())));
        var tooLarge = atLimit.bson(); var next = copy(tooLarge.getArray("Objects").getFirst().asDocument()); next.put("Key", new BsonString("node/63")); tooLarge.getArray("Objects").add(next);
        assertThrows(IllegalArgumentException.class, () -> NativeParameterPins.Snapshot.decode(tooLarge));
        objects.put("node/63", values);
        assertThrows(IllegalArgumentException.class, () -> new NativeParameterPins.Snapshot("a".repeat(64), objects));
    }
    private static NativeSensorSelection.Pin selection(String... order) {
        var mapping = new ArrayList<>(Collections.nCopies(Attitude.values().length, -1));
        for (int i = 0; i < order.length; i++) mapping.set(Attitude.valueOf(order[i]).ordinal(), i);
        return new NativeSensorSelection.Pin(NativeSensorSelection.OWNER, "prioritiser", NativeSensorSelection.ATTITUDE_PRIORITISER, Arrays.asList(order), mapping, null);
    }
    private static NativeParameterPins.Snapshot selectionSnapshot(NativeSensorSelection.Pin pin) {
        return new NativeParameterPins.Snapshot("a".repeat(64), Map.of("node/0", new NativeParameterPins.Values("Native", List.of(), List.of(), List.of(), List.of(), List.of(), List.of(pin))));
    }
    private static java.lang.reflect.Field sensorField(String name) throws ReflectiveOperationException {
        return Class.forName(NativeSensorSelection.OWNER, false, SensorTimer.class.getClassLoader()).getDeclaredField(name);
    }
    private static BsonDocument firstSelection(BsonDocument doc) { return doc.getArray("Objects").getFirst().asDocument().getArray("Selections").getFirst().asDocument(); }
    @Test void differentParticleAttachmentNodesCannotShareParameterPins() throws IOException {
        var source = particles(new Vector3d(1, 2, 3), "Head", false);
        var target = particles(new Vector3d(1, 2, 3), "Tail", false);
        var sourcePins = pins(source); var targetPins = pins(target);
        assertEquals(sourcePins.contextSha256(), targetPins.contextSha256());
        assertEquals(sourcePins.objects().get("node/0").fields(), targetPins.objects().get("node/0").fields());
        assertEquals(sourcePins.objects().get("node/0").arrays(), targetPins.objects().get("node/0").arrays());
        assertThrows(IllegalArgumentException.class, () -> sourcePins.requireMatch(targetPins));
    }
    @Test void doubleOffsetsRemainDistinctWhenTheNativeFloatPacketsAreEqual() throws Exception {
        var source = particles(new Vector3d(1, 2, 3), "Head", false);
        var target = particles(new Vector3d(Math.nextUp(1.0), 2, 3), "Head", false);
        assertEquals(packet(source).positionOffset, packet(target).positionOffset);
        var sourcePins = pins(source); var targetPins = pins(target);
        assertEquals(sourcePins.objects().get("node/0").structures().getFirst(), targetPins.objects().get("node/0").structures().getFirst());
        assertThrows(IllegalArgumentException.class, () -> sourcePins.requireMatch(targetPins));
    }
    @Test void particleObjectsAreCopiedAndScratchMemoryDoesNotBecomeConfiguration() throws Exception {
        var source = fullParticles(); var equivalent = fullParticles(); var baseline = pins(source);
        baseline.requireMatch(pins(equivalent));
        var structures = baseline.objects().get("node/0").structures();
        assertEquals(2, structures.size());
        var model = structures.getFirst().values().getFirst();
        assertEquals("Head", model.fields().get("targetNodeName"));
        assertEquals("7fc00001", model.fields().get("scale"));
        assertEquals("80000000", model.children().get("positionOffset").fields().get("x"));
        assertEquals("-128", model.children().get("color").fields().get("red"));
        assertEquals("7fc00002", model.children().get("rotationOffset").fields().get("yaw"));
        var scratchField = ActionSpawnParticles.class.getSuperclass().getDeclaredField("scratch"); scratchField.setAccessible(true);
        ((Vector3d)scratchField.get(source)).set(99, 98, 97);
        baseline.requireMatch(pins(source));
        packet(source).color.red = 12; packet(source).positionOffset = new Vector3f();
        assertEquals("-128", model.children().get("color").fields().get("red"));
        assertThrows(IllegalArgumentException.class, () -> baseline.requireMatch(pins(source)));
        assertEquals(baseline, NativeParameterPins.Snapshot.decode(copy(baseline.bson())));
        assertThrows(UnsupportedOperationException.class, () -> model.fields().clear());
        assertThrows(UnsupportedOperationException.class, () -> model.children().clear());
        assertThrows(UnsupportedOperationException.class, () -> structures.getFirst().values().clear());
        assertFalse(NativeParameterObjects.parameter(scratchField));
        var aim = Class.forName("com.hypixel.hytale.server.npc.corecomponents.combat.HeadMotionAim", false, SensorTimer.class.getClassLoader());
        for (var name : List.of("startPosition", "startOffset", "targetPosition", "targetOffset", "targetVelocity", "spreadOffset")) {
            assertFalse(NativeParameterObjects.parameter(aim.getDeclaredField(name)));
        }
    }
    @Test void everyParticlePacketFieldParticipatesInTheGuard() throws Exception {
        var baseline = pins(fullParticles());
        var mutations = List.<java.util.function.Consumer<ModelParticle>>of(
                p -> p.systemId = "Other", p -> p.scale = Float.intBitsToFloat(0x7fc00003),
                p -> p.targetEntityPart = null, p -> p.targetNodeName = "Tail", p -> p.detachedFromModel = true,
                p -> p.clearParticlesOnRemove = true, p -> p.color.red = 0, p -> p.color.green = 0, p -> p.color.blue = 0,
                p -> p.color = null, p -> ((Vector3f)p.positionOffset).x = 0,
                p -> ((Vector3f)p.positionOffset).y = 0, p -> ((Vector3f)p.positionOffset).z = 0,
                p -> p.positionOffset = null, p -> p.rotationOffset.yaw = 0,
                p -> p.rotationOffset.pitch = 0, p -> p.rotationOffset.roll = 0, p -> p.rotationOffset = null);
        for (var mutation : mutations) {
            var target = fullParticles(); mutation.accept(packet(target));
            assertThrows(IllegalArgumentException.class, () -> baseline.requireMatch(pins(target)));
        }
    }
    @Test void objectMismatchRejectsBeforeAnyPreparedTimerWrite() throws IOException {
        var baseline = pins(particles(new Vector3d(1, 2, 3), "Head", false));
        var target = pins(particles(new Vector3d(1, 2, 3), "Tail", false));
        var timer = new Timer(); timer.start(37, 37, 12, 80, 2, false); var timers = new Timers(new Timer[]{timer});
        var scope = new NativeTimerCheckpoint.Scope(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), RoleProbeProfile.FOX);
        var memory = NativeTimerCheckpoint.capture(NativeTimerCheckpoint.verifyArtifact(), scope, timers); timer.setValue(4);
        assertThrows(IllegalArgumentException.class, () -> NativeAiCheckpoint.applyAfterPreflight(List.of(
                () -> memory.prepareRestore(scope, timers), () -> { baseline.requireMatch(target); return () -> { }; })));
        assertEquals(4, timer.getValue());
    }
    @Test void objectReaderRejectsForeignImplementationsBeforeCallingAnyGetters() throws Exception {
        var source = fullParticles();
        packet(source).positionOffset = (Vector3fc)java.lang.reflect.Proxy.newProxyInstance(Vector3fc.class.getClassLoader(), new Class<?>[]{Vector3fc.class},
                (proxy, method, args) -> { throw new AssertionError("Do not call foreign vector"); });
        assertThrows(IllegalArgumentException.class, () -> pins(source));
        var foreign = particles(new Vector3d() { @Override public double x() { throw new AssertionError("Do not call foreign vector"); } }, "Head", false);
        assertThrows(IllegalArgumentException.class, () -> pins(foreign));
        var field = ActionSpawnParticles.class.getDeclaredField("modelParticlesProtocol");
        assertThrows(IllegalArgumentException.class, () -> NativeParameterObjects.read(field, new ModelParticle[]{new ModelParticle() { }}));
    }
    @Test void objectArraysPreserveNullEmptyOrderAndNestedNulls() throws Exception {
        var field = ActionSpawnParticles.class.getDeclaredField("modelParticlesProtocol");
        var first = packet(fullParticles()); var second = new ModelParticle(); second.targetNodeName = "null";
        var captured = NativeParameterObjects.read(field, new ModelParticle[]{first, null, second});
        assertNotEquals(captured, NativeParameterObjects.read(field, new ModelParticle[]{second, null, first}));
        assertNull(captured.values().get(1));
        assertNull(captured.values().get(2).children().get("positionOffset"));
        assertEquals("null", captured.values().get(2).fields().get("targetNodeName"));
        var absent = NativeParameterObjects.read(field, null); var empty = NativeParameterObjects.read(field, new ModelParticle[0]);
        assertNotEquals(absent, empty);
        for (var pin : List.of(captured, absent, empty, NativeParameterObjects.read(ActionSpawnParticles.class.getDeclaredField("offset"), null))) {
            assertEquals(pin, NativeParameterObjects.Pin.decode(copy(pin.bson())));
        }
    }
    @Test void structuredCodecRejectsUnknownShapesMissingFieldsAndNestedTypeChanges() throws Exception {
        var valid = pins(fullParticles()).bson();
        var missing = copy(valid); missing.getArray("Objects").getFirst().asDocument().remove("Structures");
        var unknown = copy(valid); firstStructure(unknown).put("Unknown", BsonNull.VALUE);
        var type = copy(valid); firstStructure(type).put("Type", new BsonString("Object[]"));
        var field = copy(valid); firstStructure(field).getArray("Values").getFirst().asDocument().getDocument("Fields").remove("targetNodeName");
        var child = copy(valid); firstStructure(child).getArray("Values").getFirst().asDocument().getDocument("Children").getDocument("color").put("Type", new BsonString(ModelParticle.class.getName()));
        var bits = copy(valid); firstStructure(bits).getArray("Values").getFirst().asDocument().getDocument("Fields").put("scale", new BsonString("NaN"));
        var duplicate = copy(valid); var structures = duplicate.getArray("Objects").getFirst().asDocument().getArray("Structures"); structures.add(structures.getFirst());
        for (var invalid : List.of(missing, unknown, type, field, child, bits, duplicate)) {
            assertThrows(IllegalArgumentException.class, () -> NativeParameterPins.Snapshot.decode(invalid));
        }
        var pin = NativeParameterObjects.read(ActionSpawnParticles.class.getDeclaredField("offset"), new Vector3d());
        assertThrows(IllegalArgumentException.class, () -> new NativeParameterPins.Values("Native", List.of(),
                List.of(new NativeParameterPins.ArrayPin(pin.owner(), pin.name(), "int[]", List.of())), List.of(), List.of(), List.of(pin)));
    }
    @Test void structuredValuesAndArrayElementsShareTheAggregateBounds() throws Exception {
        var field = ActionSpawnParticles.class.getDeclaredField("modelParticlesProtocol");
        assertThrows(IllegalArgumentException.class, () -> NativeParameterObjects.read(field, new ModelParticle[1025]));
        var packets = new ModelParticle[1024]; Arrays.fill(packets, packet(fullParticles()));
        var pin = NativeParameterObjects.read(field, packets);
        assertEquals(16384, pin.elementCount());
        var values = new NativeParameterPins.Values("Native", List.of(), List.of(), List.of(), List.of(), List.of(pin));
        var objects = new TreeMap<String, NativeParameterPins.Values>(); for (int i = 0; i < 4; i++) objects.put("node/" + i, values);
        var atLimit = new NativeParameterPins.Snapshot("a".repeat(64), objects);
        assertEquals(atLimit, NativeParameterPins.Snapshot.decode(copy(atLimit.bson())));
        var tooLarge = atLimit.bson(); var next = copy(tooLarge.getArray("Objects").getFirst().asDocument()); next.put("Key", new BsonString("node/4")); tooLarge.getArray("Objects").add(next);
        assertThrows(IllegalArgumentException.class, () -> NativeParameterPins.Snapshot.decode(tooLarge));
        objects.put("node/4", values);
        assertThrows(IllegalArgumentException.class, () -> new NativeParameterPins.Snapshot("a".repeat(64), objects));
    }
    @Test void differentAttitudeFiltersCannotShareParameterPins() throws IOException {
        var attitudes = Attitude.values();
        var source = new EntityFilterAttitude(new Attitude[]{attitudes[0]});
        var target = new EntityFilterAttitude(new Attitude[]{attitudes[1]});
        var sourcePins = pins(source); var targetPins = pins(target);
        assertEquals(sourcePins.contextSha256(), targetPins.contextSha256());
        assertEquals(sourcePins.objects().get("node/0").fields(), targetPins.objects().get("node/0").fields());
        assertThrows(IllegalArgumentException.class, () -> sourcePins.requireMatch(targetPins));
    }
    @Test void equalContextDoesNotProveEqualSensorThresholds() throws IOException {
        var artifact = NativeTimerCheckpoint.verifyArtifact();
        var source = sensor(0, Timer.TimerState.ANY); var target = sensor(2, Timer.TimerState.ANY);
        var sourceContext = NativeBindingContext.inspect(artifact, roots(source), Map.of());
        var targetContext = NativeBindingContext.inspect(artifact, roots(target), Map.of());
        boolean sourceMatches = source.matches(null, null, 0, null);
        boolean targetMatches = target.matches(null, null, 0, null);
        assertEquals(sourceContext, targetContext);
        assertTrue(sourceMatches);
        assertFalse(targetMatches);
        assertThrows(IllegalArgumentException.class, () -> pins(source).requireMatch(pins(target)));
    }
    @Test void inheritedFinalFieldsAndEnumValuesArePinned() throws IOException {
        var source = pins(sensor(0, Timer.TimerState.ANY));
        var fields = source.objects().get("node/0").fields();
        assertTrue(fields.stream().anyMatch(f -> f.name().equals("once") && f.type().equals("boolean")));
        assertTrue(fields.stream().anyMatch(f -> f.name().equals("minTimeRemaining") && f.type().equals("double")));
        assertTrue(fields.stream().anyMatch(f -> f.name().equals("timerState") && f.value().equals("ANY")));
        assertThrows(IllegalArgumentException.class, () -> source.requireMatch(pins(sensor(0, Timer.TimerState.STOPPED))));
        assertFalse(fields.stream().anyMatch(f -> f.name().equals("timer") || f.name().equals("triggered")));
    }
    @Test void equivalentRebuildAndMutableMemoryLeaveScalarPinsUnchanged() throws IOException {
        var source = sensor(0, Timer.TimerState.ANY); var target = sensor(0, Timer.TimerState.ANY);
        var baseline = pins(source); source.setOnce();
        baseline.requireMatch(pins(source)); baseline.requireMatch(pins(target));
        assertTrue(source.isTriggered()); assertFalse(target.isTriggered());
        assertEquals(baseline, NativeParameterPins.Snapshot.decode(BsonDocument.parse(baseline.bson().toJson())));
        assertThrows(UnsupportedOperationException.class, () -> baseline.objects().clear());
        assertThrows(UnsupportedOperationException.class, () -> baseline.objects().get("node/0").fields().clear());
    }
    @Test void motionMemoryAndChildArraysDoNotBecomeConfigurationPins() throws IOException {
        var motion = NativeMotionStateTest.sequence(false, false, NativeMotionStateTest.timer(1, 1, NativeMotionStateTest.nothing()));
        var baseline = pins(motion); motion.activate(null, null, null); NativeMotionStateTest.tick(motion, 0.25);
        baseline.requireMatch(pins(motion));
        assertFalse(baseline.objects().get("node/0").fields().stream().anyMatch(f -> f.name().equals("steps") || f.name().equals("index")));
    }
    @Test void parameterMismatchPreventsAlreadyPreparedMemoryWrite() throws IOException {
        var artifact = NativeTimerCheckpoint.verifyArtifact();
        var baseline = pins(sensor(0, Timer.TimerState.ANY)); var target = pins(sensor(2, Timer.TimerState.ANY));
        var timer = new Timer(); timer.start(37, 37, 12, 80, 2, false); var timers = new Timers(new Timer[]{timer});
        var scope = new NativeTimerCheckpoint.Scope(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), RoleProbeProfile.FOX);
        var memory = NativeTimerCheckpoint.capture(artifact, scope, timers); timer.setValue(4);
        assertThrows(IllegalArgumentException.class, () -> NativeAiCheckpoint.applyAfterPreflight(List.of(
                () -> memory.prepareRestore(scope, timers),
                () -> { baseline.requireMatch(target); return () -> { }; })));
        assertEquals(4, timer.getValue());
    }
    @Test void parentOnlyNodesAndAnchorsHaveTheirOwnPins() throws IOException {
        var artifact = NativeTimerCheckpoint.verifyArtifact();
        var root = NativeMotionStateTest.nothing(); var parent = sensor(0, Timer.TimerState.ANY); var anchor = sensor(1, Timer.TimerState.STOPPED);
        root.setContext(parent, 0); parent.setContext(anchor, 0);
        var context = NativeBindingContext.read(artifact, roots(root), Map.of("role", anchor));
        var snapshot = NativeParameterPins.read(artifact, context, Map.of("role", anchor));
        assertEquals(Set.of("node/0", "node/1", "anchor/role"), snapshot.objects().keySet());
        assertFalse(snapshot.objects().get("node/1").fields().isEmpty());
        assertNotEquals(snapshot.objects().get("node/1"), snapshot.objects().get("anchor/role"));
        snapshot.validateContext(context.snapshot());
    }
    @Test void parameterObjectsCannotBeOmittedOrAssignedToAnotherContext() throws IOException {
        var artifact = NativeTimerCheckpoint.verifyArtifact(); var root = sensor(0, Timer.TimerState.ANY);
        var context = NativeBindingContext.inspect(artifact, roots(root), Map.of()); var snapshot = pins(root);
        assertThrows(IllegalArgumentException.class, () -> new NativeParameterPins.Snapshot(snapshot.contextSha256(), Map.of()).validateContext(context));
        assertThrows(IllegalArgumentException.class, () -> new NativeParameterPins.Snapshot("b".repeat(64), snapshot.objects()).validateContext(context));
        var values = snapshot.objects().get("node/0");
        assertThrows(IllegalArgumentException.class, () -> new NativeParameterPins.Snapshot(snapshot.contextSha256(),
                Map.of("node/1", values)).validateContext(context));
        assertThrows(IllegalArgumentException.class, () -> new NativeParameterPins.Snapshot(snapshot.contextSha256(),
                Map.of("node/0", new NativeParameterPins.Values("OtherClass", values.fields()))).validateContext(context));
    }
    @Test void scalarEncodingKeepsLongPrecisionFloatBitsAndNullString() {
        assertEquals("9223372036854775807", pin("long", "9223372036854775807").value());
        assertNotEquals(pin("double", "0000000000000000"), pin("double", "8000000000000000"));
        assertNotEquals(pin("float", "7fc00001"), pin("float", "7fc00002"));
        assertNotEquals(pin("java.lang.String", null), pin("java.lang.String", "null"));
        for (var invalid : List.of(pinInput("long", "9223372036854775808"), pinInput("int", "01"), pinInput("byte", "128"),
                pinInput("char", "65536"), pinInput("boolean", "True"), pinInput("double", "NaN"), pinInput("float", "0000000G"), pinInput("int", null), pinInput("Object", "arbitrary"))) {
            assertThrows(IllegalArgumentException.class, () -> pin(invalid.get(0), invalid.get(1)));
        }
    }
    @Test void parameterCodecIsClosedAndRejectsDuplicateObjectsAndFields() throws IOException {
        var valid = pins(sensor(0, Timer.TimerState.ANY)).bson();
        var unknown = copy(valid); unknown.put("Unknown", BsonNull.VALUE);
        var version = copy(valid); version.put("Schema", new BsonInt32(7));
        var duplicate = copy(valid); duplicate.getArray("Objects").add(duplicate.getArray("Objects").getFirst());
        var nested = copy(valid); nested.getArray("Objects").getFirst().asDocument().getArray("Fields").getFirst().asDocument().put("Unknown", BsonNull.VALUE);
        var repeatedField = copy(valid); var fields = repeatedField.getArray("Objects").getFirst().asDocument().getArray("Fields"); fields.add(fields.getFirst());
        for (var invalid : List.of(unknown, version, duplicate, nested, repeatedField)) {
            assertThrows(IllegalArgumentException.class, () -> NativeParameterPins.Snapshot.decode(invalid));
        }
    }
    @Test void parameterPayloadAndStringsAreBounded() {
        var field = pin("int", "1");
        assertThrows(IllegalArgumentException.class, () -> pin("java.lang.String", "x".repeat(4097)));
        assertThrows(IllegalArgumentException.class, () -> new NativeParameterPins.Values("Native", Collections.nCopies(129, field)));
        var objects = new TreeMap<String, NativeParameterPins.Values>();
        for (int i = 0; i < 4105; i++) objects.put("node/" + i, new NativeParameterPins.Values("Native", List.of()));
        assertThrows(IllegalArgumentException.class, () -> new NativeParameterPins.Snapshot("a".repeat(64), objects));
    }
    @Test void equalScalarPinsDoNotProveEqualInstructionTargets() throws Exception {
        var source = resetInstructions(1, 2); var target = resetInstructions(1, 3);
        var sourcePins = pins(source); var targetPins = pins(target);
        var field = ActionResetInstructions.class.getDeclaredField("instructions"); field.setAccessible(true);
        int[] sourceTargets = (int[])field.get(source); int[] targetTargets = (int[])field.get(target);
        boolean sameScalar = sourcePins.objects().get("node/0").fields().equals(targetPins.objects().get("node/0").fields());
        assertTrue(sameScalar);
        assertEquals(2, sourceTargets[1]);
        assertEquals(3, targetTargets[1]);
        assertThrows(IllegalArgumentException.class, () -> sourcePins.requireMatch(targetPins));
    }
    @Test void configurationArraysAreCopiedAndEquivalentNewArraysAreAccepted() throws IOException {
        int[] targets = {1, 2}; var action = resetInstructions(targets); var baseline = pins(action);
        baseline.requireMatch(pins(resetInstructions(1, 2)));
        assertArrayEquals(new int[]{1, 2}, targets);
        var array = baseline.objects().get("node/0").arrays().getFirst();
        assertEquals(List.of("1", "2"), array.elements());
        targets[1] = 9;
        assertEquals(List.of("1", "2"), array.elements());
        assertThrows(IllegalArgumentException.class, () -> baseline.requireMatch(pins(action)));
        assertThrows(UnsupportedOperationException.class, () -> array.elements().clear());
        assertThrows(UnsupportedOperationException.class, () -> baseline.objects().get("node/0").arrays().clear());
        assertEquals(baseline, NativeParameterPins.Snapshot.decode(copy(baseline.bson())));
    }
    @Test void arrayMismatchPreventsAlreadyPreparedMemoryWriteWithEqualScalarPins() throws IOException {
        var artifact = NativeTimerCheckpoint.verifyArtifact();
        var baseline = pins(resetInstructions(1, 2)); var target = pins(resetInstructions(1, 3));
        assertEquals(baseline.contextSha256(), target.contextSha256());
        assertEquals(baseline.objects().get("node/0").fields(), target.objects().get("node/0").fields());
        var timer = new Timer(); timer.start(37, 37, 12, 80, 2, false); var timers = new Timers(new Timer[]{timer});
        var scope = new NativeTimerCheckpoint.Scope(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), RoleProbeProfile.FOX);
        var memory = NativeTimerCheckpoint.capture(artifact, scope, timers); timer.setValue(4);
        assertThrows(IllegalArgumentException.class, () -> NativeAiCheckpoint.applyAfterPreflight(List.of(
                () -> memory.prepareRestore(scope, timers),
                () -> { baseline.requireMatch(target); return () -> { }; })));
        assertEquals(4, timer.getValue());
    }
    @Test void finalRuntimeArraysAreNotMistakenForConfiguration() throws Exception {
        String movement = "com.hypixel.hytale.server.npc.corecomponents.movement.";
        var distance = Class.forName(movement + "BodyMotionMaintainDistance", false, SensorTimer.class.getClassLoader());
        assertTrue(NativeParameterPins.arrayParameter(distance.getDeclaredField("initialDesiredDistanceRange")));
        assertFalse(NativeParameterPins.arrayParameter(distance.getDeclaredField("desiredDistanceRange")));
        assertFalse(NativeParameterPins.arrayParameter(distance.getDeclaredField("thresholdDistanceRangeSquared")));
        var wander = Class.forName(movement + "BodyMotionWanderBase", false, SensorTimer.class.getClassLoader());
        assertTrue(NativeParameterPins.arrayParameter(wander.getDeclaredField("preOrderedDirections")));
        assertFalse(NativeParameterPins.arrayParameter(wander.getDeclaredField("walkDistances")));
        assertFalse(NativeParameterPins.arrayParameter(wander.getDeclaredField("walkDirections")));
        assertTrue(NativeParameterPins.arrayParameter(Role.class.getDeclaredField("headPitchAngleRange")));
        assertTrue(NativeParameterPins.arrayParameter(Role.class.getDeclaredField("armor")));
        assertFalse(NativeParameterPins.arrayParameter(Role.class.getDeclaredField("flockSpawnTypeIndices")));
        assertTrue(NativeParameterPins.mapParameter(Role.class.getDeclaredField("interactionVars")));
        assertFalse(NativeParameterPins.mapParameter(Role.class.getDeclaredField("motionControllers")));
        assertFalse(NativeParameterPins.setParameter(wander.getDeclaredField("cachedEffectiveConstraints")));
    }
    @Test void arrayCodecPreservesNullEmptyOrderBitsAndNullStringElements() {
        var nullArray = array("java.lang.String[]", null); var emptyArray = array("java.lang.String[]", List.of());
        assertNotEquals(nullArray, emptyArray);
        var strings = new ArrayList<String>(Arrays.asList(null, "null", ""));
        var captured = array("java.lang.String[]", strings); strings.set(1, "changed");
        assertEquals(Arrays.asList(null, "null", ""), captured.elements());
        assertNotEquals(array("int[]", List.of("1", "2")), array("int[]", List.of("2", "1")));
        for (var pin : List.of(nullArray, emptyArray, captured, array("byte[]", List.of("-128", "127")),
                array("float[]", List.of("80000000", "7fc00001")), array("double[]", List.of("8000000000000000", "7ff8000000000001")))) {
            var snapshot = new NativeParameterPins.Snapshot("a".repeat(64), Map.of("node/0", new NativeParameterPins.Values("Native", List.of(), List.of(pin))));
            assertEquals(snapshot, NativeParameterPins.Snapshot.decode(copy(snapshot.bson())));
        }
    }
    @Test void arrayCodecRejectsOldSchemaUnknownFieldsDuplicateAndConflictingSlots() throws IOException {
        var valid = pins(resetInstructions(1, 2)).bson();
        var old = copy(valid); old.put("Schema", new BsonInt32(1));
        var nested = copy(valid); nested.getArray("Objects").getFirst().asDocument().getArray("Arrays").getFirst().asDocument().put("Unknown", BsonNull.VALUE);
        var duplicate = copy(valid); var arrays = duplicate.getArray("Objects").getFirst().asDocument().getArray("Arrays"); arrays.add(arrays.getFirst());
        var missing = copy(valid); missing.getArray("Objects").getFirst().asDocument().remove("Arrays");
        for (var invalid : List.of(old, nested, duplicate, missing)) assertThrows(IllegalArgumentException.class, () -> NativeParameterPins.Snapshot.decode(invalid));
        assertThrows(IllegalArgumentException.class, () -> new NativeParameterPins.Values("Native", List.of(pin("int", "1")), List.of(array("int[]", List.of("1")))));
    }
    @Test void arrayTypesElementValuesAndAggregateCountsAreBounded() {
        assertThrows(IllegalArgumentException.class, () -> array("Object[]", List.of()));
        assertThrows(IllegalArgumentException.class, () -> array("int[][]", List.of()));
        assertThrows(IllegalArgumentException.class, () -> array("int[]", Arrays.asList((String)null)));
        assertThrows(IllegalArgumentException.class, () -> array("byte[]", List.of("128")));
        assertThrows(IllegalArgumentException.class, () -> array("int[]", Collections.nCopies(1025, "0")));
        var values = new NativeParameterPins.Values("Native", List.of(), List.of(array("int[]", Collections.nCopies(1024, "0"))));
        var objects = new TreeMap<String, NativeParameterPins.Values>();
        for (int i = 0; i < 65; i++) objects.put("node/" + i, values);
        assertThrows(IllegalArgumentException.class, () -> new NativeParameterPins.Snapshot("a".repeat(64), objects));
    }
    @Test void navigationSetsPreserveMembershipWithoutPinningCollectionIdentityOrIterationOrder() throws IOException {
        var states = EnumSet.allOf(NavState.class); var source = nav(states); var baseline = pins(source);
        var equivalent = EnumSet.noneOf(NavState.class);
        var reversed = new ArrayList<>(states); Collections.reverse(reversed); equivalent.addAll(reversed);
        baseline.requireMatch(pins(nav(equivalent)));
        var captured = baseline.objects().get("node/0").sets().getFirst();
        assertEquals(NavState.class.getName(), captured.enumType());
        assertEquals(states.stream().map(Enum::name).sorted().toList(), captured.elements());
        states.clear();
        assertFalse(captured.elements().isEmpty());
        assertThrows(IllegalArgumentException.class, () -> baseline.requireMatch(pins(source)));
        assertThrows(UnsupportedOperationException.class, () -> captured.elements().clear());
        assertEquals(baseline, NativeParameterPins.Snapshot.decode(copy(baseline.bson())));
        assertNotEquals(pins(nav(null)), pins(nav(EnumSet.noneOf(NavState.class))));
    }
    @Test void interactionMapsAreCopiedAndCompareEntriesRatherThanMapClassOrOrder() throws IOException {
        var entries = new LinkedHashMap<String, String>(); entries.put("z", "Last"); entries.put("a", null);
        var action = attack(entries); var baseline = pins(action);
        var otherOrder = new TreeMap<String, String>(entries);
        baseline.requireMatch(pins(attack(otherOrder)));
        baseline.requireMatch(pins(attack(Collections.unmodifiableMap(entries))));
        var captured = baseline.objects().get("node/0").maps().getFirst();
        assertEquals(List.of("a", "z"), new ArrayList<>(captured.entries().keySet()));
        assertTrue(captured.entries().containsKey("a")); assertNull(captured.entries().get("a"));
        entries.put("z", "Changed");
        assertEquals("Last", captured.entries().get("z"));
        assertThrows(IllegalArgumentException.class, () -> baseline.requireMatch(pins(action)));
        assertThrows(UnsupportedOperationException.class, () -> captured.entries().clear());
        assertEquals(baseline, NativeParameterPins.Snapshot.decode(copy(baseline.bson())));
        assertNotEquals(pins(attack(null)), pins(attack(Map.of())));
        assertNotEquals(pins(attack(Collections.singletonMap("a", null))), pins(attack(Map.of("a", "null"))));
        assertEquals(1, baseline.objects().get("node/0").maps().size());
    }
    @Test void mapAndSetChangesRejectBeforeAnyPreparedTimerWrite() throws IOException {
        var baselines = List.of(pins(attack(Map.of("Attack", "A"))), pins(nav(EnumSet.noneOf(NavState.class))));
        var changed = List.of(pins(attack(Map.of("Attack", "B"))), pins(nav(EnumSet.allOf(NavState.class))));
        for (int i = 0; i < baselines.size(); i++) {
            var baseline = baselines.get(i); var target = changed.get(i);
            assertEquals(baseline.contextSha256(), target.contextSha256());
            assertEquals(baseline.objects().get("node/0").fields(), target.objects().get("node/0").fields());
            var timer = new Timer(); timer.start(37, 37, 12, 80, 2, false); var timers = new Timers(new Timer[]{timer});
            var scope = new NativeTimerCheckpoint.Scope(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), RoleProbeProfile.FOX);
            var memory = NativeTimerCheckpoint.capture(NativeTimerCheckpoint.verifyArtifact(), scope, timers); timer.setValue(4);
            assertThrows(IllegalArgumentException.class, () -> NativeAiCheckpoint.applyAfterPreflight(List.of(
                    () -> memory.prepareRestore(scope, timers), () -> { baseline.requireMatch(target); return () -> { }; })));
            assertEquals(4, timer.getValue());
        }
    }
    @Test void foreignMapImplementationsAndNonStringEntriesAreRejectedWithoutCallingThem() {
        var foreign = new HashMap<String, String>() {
            @Override public int size() { throw new AssertionError("Do not call foreign map"); }
            @Override public Set<Map.Entry<String, String>> entrySet() { throw new AssertionError("Do not call foreign map"); }
        };
        assertThrows(IllegalArgumentException.class, () -> pins(attack(foreign)));
        var invalid = new HashMap<String, String>(); invalid.put(null, "A");
        assertThrows(IllegalArgumentException.class, () -> pins(attack(invalid)));
    }
    @Test void containerCodecIsClosedAndRejectsOldSchemasAndDuplicateSlotsOrMembers() throws IOException {
        var valid = pins(attack(Collections.singletonMap("a", null))).bson();
        for (int schema : List.of(1, 2, 3, 4, 5, 7)) {
            var old = copy(valid); old.put("Schema", new BsonInt32(schema));
            assertThrows(IllegalArgumentException.class, () -> NativeParameterPins.Snapshot.decode(old));
        }
        for (String key : List.of("Maps", "Sets")) {
            var missing = copy(valid); missing.getArray("Objects").getFirst().asDocument().remove(key);
            assertThrows(IllegalArgumentException.class, () -> NativeParameterPins.Snapshot.decode(missing));
        }
        var duplicate = copy(valid); var entries = firstMap(duplicate).getArray("Entries"); entries.add(entries.getFirst());
        var unknown = copy(valid); firstMap(unknown).put("Unknown", BsonNull.VALUE);
        var unknownPair = copy(valid); firstMap(unknownPair).getArray("Entries").getFirst().asDocument().put("Unknown", BsonNull.VALUE);
        var wrongType = copy(valid); firstMap(wrongType).getArray("Entries").getFirst().asDocument().put("Value", new BsonInt32(1));
        for (var invalid : List.of(duplicate, unknown, unknownPair, wrongType)) {
            assertThrows(RuntimeException.class, () -> NativeParameterPins.Snapshot.decode(invalid));
        }
        var setDoc = pins(nav(EnumSet.allOf(NavState.class))).bson();
        var duplicateSet = copy(setDoc); var members = firstSet(duplicateSet).getArray("Elements"); members.add(members.getFirst());
        var unknownSet = copy(setDoc); firstSet(unknownSet).put("Unknown", BsonNull.VALUE);
        for (var invalid : List.of(duplicateSet, unknownSet)) assertThrows(IllegalArgumentException.class, () -> NativeParameterPins.Snapshot.decode(invalid));
        var map = new NativeParameterPins.MapPin("Native", "field", null);
        var set = new NativeParameterPins.EnumSetPin("Native", "field", NavState.class.getName(), List.of());
        assertThrows(IllegalArgumentException.class, () -> new NativeParameterPins.Values("Native", List.of(pin("int", "1")), List.of(), List.of(map), List.of()));
        assertThrows(IllegalArgumentException.class, () -> new NativeParameterPins.Values("Native", List.of(), List.of(), List.of(map), List.of(set)));
    }
    @Test void mapAndSetMetadataElementsAndAggregateCountsAreBounded() {
        assertThrows(IllegalArgumentException.class, () -> new NativeParameterPins.MapPin("Native", "field", Map.of("x".repeat(4097), "a")));
        assertThrows(IllegalArgumentException.class, () -> new NativeParameterPins.MapPin("Native", "field", Map.of("a", "x".repeat(4097))));
        assertThrows(IllegalArgumentException.class, () -> new NativeParameterPins.EnumSetPin("Native", "field", "bad/type", List.of()));
        assertThrows(IllegalArgumentException.class, () -> new NativeParameterPins.EnumSetPin("Native", "field", null, List.of()));
        assertThrows(IllegalArgumentException.class, () -> new NativeParameterPins.EnumSetPin("Native", "field", NavState.class.getName(), List.of("B", "A")));
        assertThrows(IllegalArgumentException.class, () -> new NativeParameterPins.EnumSetPin("Native", "field", NavState.class.getName(), List.of("A", "A")));
        var entries = new TreeMap<String, String>(); for (int i = 0; i < 1024; i++) entries.put("k" + i, "value");
        var map = new NativeParameterPins.MapPin("Native", "field", entries);
        var values = new NativeParameterPins.Values("Native", List.of(), List.of(), List.of(map), List.of());
        entries.put("extra", "value");
        assertThrows(IllegalArgumentException.class, () -> new NativeParameterPins.MapPin("Native", "field", entries));
        var objects = new TreeMap<String, NativeParameterPins.Values>(); for (int i = 0; i < 32; i++) objects.put("node/" + i, values);
        var atLimit = new NativeParameterPins.Snapshot("a".repeat(64), objects);
        assertEquals(atLimit, NativeParameterPins.Snapshot.decode(copy(atLimit.bson())));
        var tooLarge = atLimit.bson(); var next = copy(tooLarge.getArray("Objects").getFirst().asDocument()); next.put("Key", new BsonString("node/32"));
        tooLarge.getArray("Objects").add(next);
        assertThrows(IllegalArgumentException.class, () -> NativeParameterPins.Snapshot.decode(tooLarge));
        objects.put("node/32", values);
        assertThrows(IllegalArgumentException.class, () -> new NativeParameterPins.Snapshot("a".repeat(64), objects));
    }
    private static BsonDocument firstMap(BsonDocument doc) { return doc.getArray("Objects").getFirst().asDocument().getArray("Maps").getFirst().asDocument(); }
    private static BsonDocument firstSet(BsonDocument doc) { return doc.getArray("Objects").getFirst().asDocument().getArray("Sets").getFirst().asDocument(); }
    private static SensorNav nav(EnumSet<NavState> states) {
        return new SensorNav(new BuilderSensorNav() {
            @Override public EnumSet<NavState> getNavStates(BuilderSupport ignored) { return states; }
            @Override public double getThrottleDuration(BuilderSupport ignored) { return 0; }
            @Override public double getTargetDelta(BuilderSupport ignored) { return 0; }
        }, null);
    }
    private static ActionAttack attack(Map<String, String> entries) {
        var builder = new BuilderActionAttack() {
            @Override public String getAttack(BuilderSupport ignored) { return "Attack"; }
            @Override public ActionAttack.AttackType getAttackType(BuilderSupport ignored) { return ActionAttack.AttackType.values()[0]; }
            @Override public float getChargeTime(BuilderSupport ignored) { return 0; }
            @Override public double[] getAttackPauseRange(BuilderSupport ignored) { return new double[]{0, 1}; }
            @Override public double[] getAimingTimeRange(BuilderSupport ignored) { return new double[]{0, 1}; }
            @Override public double getChargeDistance(BuilderSupport ignored) { return 0; }
            @Override public int getAttackParameterSlot(BuilderSupport ignored) { return -1; }
            @Override public Map<String, String> getInteractionVars() { return entries; }
        };
        return new ActionAttack(builder, new BuilderSupport(null, null, new ExecutionContext(), builder, null));
    }
    private static ActionSpawnParticles particles(Vector3d configuredOffset, String node, boolean detached) {
        return new ActionSpawnParticles(new BuilderActionSpawnParticles() {
            @Override public String getParticleSystem(BuilderSupport ignored) { return "Particle"; }
            @Override public Vector3d getOffset(BuilderSupport ignored) { return configuredOffset; }
            @Override public double getRange(BuilderSupport ignored) { return 75; }
            @Override public float getScale(BuilderSupport ignored) { return 1; }
            @Override public PositionSource getPositionSource() { return PositionSource.Self; }
            @Override public String getTargetNodeName(BuilderSupport ignored) { return node; }
            @Override public boolean isDetachedFromModel(BuilderSupport ignored) { return detached; }
            @Override public double[] getDelayRange(BuilderSupport ignored) { return null; }
        }, null);
    }
    private static BsonDocument firstStructure(BsonDocument doc) { return doc.getArray("Objects").getFirst().asDocument().getArray("Structures").getFirst().asDocument(); }
    private static ModelParticle packet(ActionSpawnParticles action) throws ReflectiveOperationException {
        var field = ActionSpawnParticles.class.getDeclaredField("modelParticlesProtocol"); field.setAccessible(true);
        return ((ModelParticle[])field.get(action))[0];
    }
    private static ActionSpawnParticles fullParticles() throws ReflectiveOperationException {
        var action = particles(new Vector3d(-0.0, 2, 3), "Head", false); var packet = packet(action);
        packet.scale = Float.intBitsToFloat(0x7fc00001);
        packet.color = new Color((byte)-128, (byte)127, (byte)1);
        packet.positionOffset = new Vector3f(-0.0f, 2, 3);
        packet.rotationOffset = new Direction(Float.intBitsToFloat(0x7fc00002), 2, 3);
        packet.targetEntityPart = EntityPart.Self;
        return action;
    }
    private static NativeParameterPins.ArrayPin array(String type, List<String> values) { return new NativeParameterPins.ArrayPin("Native", "field", type, values); }
    private static ActionResetInstructions resetInstructions(int... targets) {
        return new ActionResetInstructions(new BuilderActionResetInstructions() {
            @Override public int[] getInstructions(BuilderSupport ignored) { return targets; }
        }, null);
    }
    private static BsonDocument copy(BsonDocument value) { return BsonDocument.parse(value.toJson()); }
    private static List<String> pinInput(String type, String value) { return Arrays.asList(type, value); }
    private static NativeParameterPins.Pin pin(String type, String value) { return new NativeParameterPins.Pin("Native", "field", type, value); }
    private static NativeParameterPins.Snapshot pins(IAnnotatedComponent root) throws IOException {
        var artifact = NativeTimerCheckpoint.verifyArtifact(); var context = NativeBindingContext.read(artifact, roots(root), Map.of());
        return NativeParameterPins.read(artifact, context, Map.of());
    }
    static SensorTimer sensor(double min, Timer.TimerState state) {
        return new SensorTimer(new BuilderSensorTimer() {
            @Override public boolean getOnce() { return false; }
            @Override public Timer getTimer(BuilderSupport ignored) { return new Timer(); }
            @Override public double[] getRemainingTimeRange(BuilderSupport ignored) { return new double[]{min, 10}; }
            @Override public Timer.TimerState getTimerState() { return state; }
        }, null);
    }
    static Map<String, IAnnotatedComponent> roots(IAnnotatedComponent root) {
        var roots = new TreeMap<String, IAnnotatedComponent>(); roots.put("main", root); roots.put("interaction", null); roots.put("death", null); return roots;
    }
}
