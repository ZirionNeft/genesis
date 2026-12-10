package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.server.core.permissions.PermissionsModule;
import com.hypixel.hytale.server.core.permissions.PermissionQuery;
import com.hypixel.hytale.server.core.permissions.provider.HytalePermissionsProvider;
import dev.ifelse.zirion.genesis.core.control.AdoptionEvidence.*;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** Versions a complete supported decision read-set, not a boolean, clock or inspection count. No native writes. */
final class NativePermissionVersions implements AutoCloseable {
    record Decision(Gate permission,Optional<StateVersion> version) {}
    private static final String NODE=HytaleContactAuthorization.PERMISSION;
    private static final class Abi {
        static final Class<?> STATE=type("$State"), GROUP=type("$GroupData");
        static final Field PROVIDERS=field(PermissionsModule.class,"providers"), BUILTIN=field(PermissionsModule.class,"standardProvider"),
                DATA=field(HytalePermissionsProvider.class,"state");
        static final VarHandle VIRTUAL=virtualField();
        static final boolean VERIFIED=verify();
        private static Class<?> type(String suffix){try{return Class.forName(HytalePermissionsProvider.class.getName()+suffix,false,HytalePermissionsProvider.class.getClassLoader());}catch(Exception e){throw new ExceptionInInitializerError(e);}}
        private static Field field(Class<?> owner,String name){try{var f=owner.getDeclaredField(name);if(!f.trySetAccessible())throw new IllegalStateException("Native permission ABI inaccessible");return f;}catch(Exception e){throw new ExceptionInInitializerError(e);}}
        private static VarHandle virtualField() {
            try {
                return MethodHandles.privateLookupIn(PermissionsModule.class, MethodHandles.lookup())
                        .findVarHandle(PermissionsModule.class, "virtualGroups", Map.class);
            } catch (ReflectiveOperationException failure) {
                throw new ExceptionInInitializerError(failure);
            }
        }
        private static boolean verify(){
            try {
                var pins=Map.of(PermissionsModule.class,"756dc46e46b27f12883ce0df1f9aefa3e78375df2628fd722c574d64888dc6b8",
                        PermissionQuery.class,"20e34d889322287a8584c4e21152e218d670547c2a17eb03973130cae2d7c260",
                        HytalePermissionsProvider.class,"7447a98089c08ee80176b7b3f537d236ffe110604fa900ec74a81eee1f947cea",
                        STATE,"2d0a40468309e259757452eec94a7169fccfdf38d7fee913641c0d8c94ed5486",
                        GROUP,"c1b3e8a1caa47ff8ab40ec45fc647b1f0cdd20b95714a2e71672d8c17d64f777");
                for(var e:pins.entrySet()) {
                    try(var in=e.getKey().getResourceAsStream("/"+e.getKey().getName().replace('.','/')+".class")){
                        if(in==null || !HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(in.readAllBytes())).equals(e.getValue()))return false;
                    }
                }
                if(!Modifier.isVolatile(DATA.getModifiers()))return false;
                // COW sublists retain the actual immutable array generation, including add/remove ABA.
                var list=new CopyOnWriteArrayList<>(List.of(new Object()));var fence=list.subList(0,1);list.add(new Object());list.remove(1);
                try{fence.size();return false;}catch(ConcurrentModificationException expected){return true;}
            }catch(Exception failure){return false;}
        }
    }
    /** Internal seam for native tests; production reads these fields from the pinned PermissionsModule. */
    record Backend(Object identity,CopyOnWriteArrayList<?> providers,HytalePermissionsProvider builtin,
                   Supplier<Map<String,Set<String>>> virtual, BooleanSupplier current) {}
    private record Capture(Backend backend,Object data,Map<String,Set<String>> virtual,List<?> fence,Gate permission) {
        boolean current() {
            try{return backend.current().getAsBoolean() && fence.size()==1 && fence.getFirst()==backend.builtin()
                    && Abi.DATA.get(backend.builtin())==data && backend.virtual().get()==virtual;}catch(Exception invalid){return false;}
        }
        boolean same(Capture other){return backend.identity()==other.backend.identity() && backend.providers()==other.backend.providers()
                && backend.builtin()==other.backend.builtin() && data==other.data && virtual==other.virtual && permission==other.permission;}
    }
    private record Tracked(Capture capture,Object[] actorScope,StateVersion version) {
        boolean sameScope(Object[] fresh) {
            if (actorScope.length != fresh.length) return false;
            for (int i = 0; i < fresh.length; i++) {
                if (actorScope[i] != fresh[i]) return false;
            }
            return true;
        }
    }
    // Warm up the artifact check during plugin setup, before a world executor needs the collector.
    private final boolean qualified = qualifiedArtifact();
    private final UUID epoch=UUID.randomUUID();
    private long revision;
    private boolean closed;
    private final Map<UUID,Tracked> subjects=new LinkedHashMap<>();
    private static boolean qualifiedArtifact() {
        try {
            return Abi.VERIFIED;
        } catch (LinkageError unsupported) {
            return false;
        }
    }
    private static Backend nativeBackend(){
        try {
            if(!Abi.VERIFIED)return null;
            var module=PermissionsModule.get();if(module==null || module.getClass()!=PermissionsModule.class)return null;
            var raw=Abi.PROVIDERS.get(module);var builtin=Abi.BUILTIN.get(module);
            if(raw==null || raw.getClass()!=CopyOnWriteArrayList.class || builtin==null || builtin.getClass()!=HytalePermissionsProvider.class)return null;
            @SuppressWarnings("unchecked") var providers=(CopyOnWriteArrayList<Object>)raw;
            return new Backend(module,providers,(HytalePermissionsProvider)builtin,()->virtual(module),()->PermissionsModule.get()==module
                    && sameField(Abi.PROVIDERS,module,providers) && !module.areProvidersTampered());
        }catch(Exception | LinkageError unavailable){return null;}
    }
    private static boolean sameField(Field field,Object owner,Object expected){try{return field.get(owner)==expected;}catch(Exception failure){return false;}}
    @SuppressWarnings("unchecked")
    private static Map<String, Set<String>> virtual(PermissionsModule module) {
        return (Map<String, Set<String>>) Abi.VIRTUAL.getVolatile(module);
    }

    private static final Set<Class<?>> IMMUTABLE_SETS = List.of(
            Set.of(), Set.of("x"), Set.of("x", "y", "z"), Collections.emptySet(), Collections.singleton("x"))
            .stream().map(Object::getClass).collect(java.util.stream.Collectors.toUnmodifiableSet());

    /** Same lookup order as the pinned native evaluator, restricted to the captured built-in provider.
     *  Calling the live module here could execute a newly registered provider before the fence check. */
    private static Gate evaluate(HytalePermissionsProvider provider, UUID actor, Map<String, Set<String>> virtual) {
        var direct = PermissionsModule.hasPermission(provider.getUserPermissions(actor), NODE);
        if (direct != null) return direct ? Gate.PASS : Gate.BLOCKED;
        var groups = provider.getGroupsForUser(actor);
        if (groups.size() > 128) return Gate.UNKNOWN;
        for (String start : groups) {
            String group = start;
            for (int depth = 0; group != null && depth <= 32; depth++) {
                var decision = PermissionsModule.hasPermission(provider.getGroupPermissions(group), NODE);
                if (decision != null) return decision ? Gate.PASS : Gate.BLOCKED;
                if (virtual.containsKey(group)) {
                    var permissions = virtual.get(group);
                    if (permissions == null || !IMMUTABLE_SETS.contains(permissions.getClass())) return Gate.UNKNOWN;
                    decision = PermissionsModule.hasPermission(permissions, NODE);
                    if (decision != null) return decision ? Gate.PASS : Gate.BLOCKED;
                }
                group = provider.getGroupParent(group);
            }
        }
        return Gate.BLOCKED;
    }

    private static Capture capture(Backend backend, UUID actor) {
        try {
            if (backend == null || !Abi.VERIFIED || !backend.current().getAsBoolean()) return null;
            var fence = backend.providers().subList(0, backend.providers().size());
            if (fence.size() != 1 || fence.getFirst() != backend.builtin()
                    || backend.builtin().getClass() != HytalePermissionsProvider.class) return null;
            var state = Abi.DATA.get(backend.builtin());
            var virtual = backend.virtual().get();
            if (state == null || virtual == null) return null;
            var decision = evaluate(backend.builtin(), actor, virtual);
            if (decision == Gate.UNKNOWN) return null;
            var captured = new Capture(backend, state, virtual, fence, decision);
            return captured.current() ? captured : null;
        } catch (Exception | LinkageError unavailable) {
            return null;
        }
    }
    static Gate inspect(UUID actor){var value=capture(nativeBackend(),actor);return value==null?Gate.UNKNOWN:value.permission();}
    synchronized Decision collect(UUID actor,Object... actorScope){return collect(nativeBackend(),actor,actorScope);}
    synchronized Decision collect(Backend backend,UUID actor,Object... actorScope){
        if(closed || !qualified)return new Decision(Gate.UNKNOWN,Optional.empty());
        var fresh=capture(backend,actor);
        if(fresh==null){subjects.remove(actor);return new Decision(Gate.UNKNOWN,Optional.empty());}
        var old=subjects.get(actor);
        if (old != null && old.capture().same(fresh) && old.sameScope(actorScope) && old.capture().current()) {
            return new Decision(fresh.permission(), Optional.of(old.version()));
        }
        if (!fresh.current()) {
            subjects.remove(actor);
            return new Decision(Gate.UNKNOWN, Optional.empty());
        }
        revision=Math.incrementExact(revision);var version=new StateVersion(epoch,revision);
        if(subjects.size()>=4096 && !subjects.containsKey(actor))subjects.remove(subjects.keySet().iterator().next());
        subjects.put(actor,new Tracked(fresh,actorScope.clone(),version));return new Decision(fresh.permission(),Optional.of(version));
    }
    @Override public synchronized void close(){closed=true;subjects.clear();}
}
