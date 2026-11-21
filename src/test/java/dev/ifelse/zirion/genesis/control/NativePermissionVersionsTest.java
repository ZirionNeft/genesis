package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.server.core.permissions.provider.HytalePermissionsProvider;
import dev.ifelse.zirion.genesis.core.control.AdoptionEvidence.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.*;
import static org.junit.jupiter.api.Assertions.*;

class NativePermissionVersionsTest {
    @TempDir Path directory;
    final UUID actor=UUID.randomUUID();
    final Object connection=new Object();
    final NativePermissionVersions versions=new NativePermissionVersions();
    final AtomicReference<Map<String,Set<String>>> virtual=new AtomicReference<>(Map.of());
    final AtomicBoolean live=new AtomicBoolean(true);
    HytalePermissionsProvider provider;
    CopyOnWriteArrayList<Object> providers;
    NativePermissionVersions.Backend backend(){
        if(provider==null){provider=new HytalePermissionsProvider(directory.resolve("permissions.json"));providers=new CopyOnWriteArrayList<>(List.of(provider));}
        return new NativePermissionVersions.Backend(this, providers, provider, virtual::get, live::get);
    }
    NativePermissionVersions.Decision read(){return versions.collect(backend(),actor,connection);}
    @Test void stableNativeStateReusesVersionAndNativeGrantRevokeChangeIt(){
        var denied=read();assertEquals(Gate.BLOCKED,denied.permission());assertTrue(denied.version().isPresent());assertEquals(denied,read());
        provider.addUserPermissions(actor,Set.of(HytaleContactAuthorization.PERMISSION));var granted=read();
        assertEquals(Gate.PASS,granted.permission());assertNotEquals(denied.version(),granted.version());
        provider.removeUserPermissions(actor,Set.of(HytaleContactAuthorization.PERMISSION));var revoked=read();
        assertEquals(Gate.BLOCKED,revoked.permission());assertNotEquals(denied.version(),revoked.version());assertNotEquals(granted.version(),revoked.version());
    }
    @Test void grantRevokeBetweenReadsCannotReuseOldDeniedVersion(){
        var before=read();provider.addUserPermissions(actor,Set.of(HytaleContactAuthorization.PERMISSION));provider.removeUserPermissions(actor,Set.of(HytaleContactAuthorization.PERMISSION));
        var after=read();assertEquals(before.permission(),after.permission());assertNotEquals(before.version(),after.version());
    }
    @Test void providerAddRemoveBetweenReadsInvalidatesTheNativeArrayGeneration(){
        var before=read();providers.add(new Object());providers.removeLast();
        assertNotEquals(before.version(),read().version());
    }
    @Test void unknownProviderCannotQualifyAndRecoveryGetsNewVersion(){
        var before=read();providers.add(new Object());var unknown=read();
        assertEquals(Gate.UNKNOWN,unknown.permission());assertTrue(unknown.version().isEmpty());
        providers.removeLast();assertNotEquals(before.version(),read().version());
    }
    @Test void groupMembershipAndGroupEditsInvalidateEvenIfTheBooleanIsUnchanged(){
        var before=read();provider.addUserToGroup(actor,"Keepers");var group=read();assertNotEquals(before.version(),group.version());
        provider.addGroupPermissions("Keepers",Set.of("other.permission"));assertNotEquals(group.version(),read().version());
        var next=read();provider.removeUserFromGroup(actor,"Keepers");assertNotEquals(next.version(),read().version());
    }
    @Test void equalVirtualMapReplacementIsANewDependencyGeneration(){
        var before=read();virtual.set(new HashMap<>());assertNotEquals(before.version(),read().version());
    }
    @Test void reachableMutableVirtualPermissionsDenyButAnUnrelatedSetDoesNot(){
        read();provider.setUserGroup(actor,"Keepers");virtual.set(Map.of("Keepers",new HashSet<>(Set.of(HytaleContactAuthorization.PERMISSION))));
        assertEquals(Gate.UNKNOWN,read().permission());
        virtual.set(Map.of("Other",new HashSet<>()));assertTrue(read().version().isPresent());
        virtual.set(Map.of("Keepers",Set.of(HytaleContactAuthorization.PERMISSION)));assertEquals(Gate.PASS,read().permission());assertTrue(read().version().isPresent());
    }
    @Test void explicitDirectDecisionDoesNotDependOnMutableVirtualGroups(){
        read();provider.setUserGroup(actor,"Keepers");provider.addUserPermissions(actor,Set.of(HytaleContactAuthorization.PERMISSION));
        virtual.set(Map.of("Keepers",new HashSet<>()));assertEquals(Gate.PASS,read().permission());assertTrue(read().version().isPresent());
    }
    @Test void connectionReplacementAndBackendLifetimeInvalidateDecision(){
        var before=read();var replacement=versions.collect(backend(),actor,new Object());assertNotEquals(before.version(),replacement.version());
        live.set(false);assertTrue(read().version().isEmpty());live.set(true);assertNotEquals(before.version(),read().version());
    }
    @Test void mutationDuringCaptureCannotProduceAVersion() {
        backend();
        var changing = new NativePermissionVersions.Backend(this, providers, provider, () -> {
            provider.addUserPermissions(actor, Set.of(HytaleContactAuthorization.PERMISSION));
            return virtual.get();
        }, live::get);
        var result = versions.collect(changing, actor, connection);
        assertEquals(Gate.UNKNOWN, result.permission());
        assertTrue(result.version().isEmpty());
    }
    @Test void backendErrorAndClosedRuntimeNeverProduceAnAuthorizationVersion(){
        var b=backend();var broken=new NativePermissionVersions.Backend(this,providers,provider,()->{throw new IllegalStateException("unavailable");},live::get);
        assertTrue(versions.collect(broken,actor,connection).version().isEmpty());
        var before=read();versions.close();assertTrue(read().version().isEmpty());
        try(var restarted=new NativePermissionVersions()){assertNotEquals(before.version(),restarted.collect(b,actor,connection).version());}
    }
}
