package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import com.hypixel.hytale.server.npc.components.messaging.BeaconSupport;
import com.hypixel.hytale.server.npc.corecomponents.entity.SensorBeacon;
import com.hypixel.hytale.server.npc.instructions.ExecutionSupport;
import com.hypixel.hytale.server.npc.instructions.Sensor;
import com.hypixel.hytale.server.npc.sensorinfo.EntityPositionProvider;
import com.hypixel.hytale.server.npc.sensorinfo.InfoProvider;
import com.hypixel.hytale.server.npc.util.ComponentInfo;
import com.hypixel.hytale.server.npc.util.IAnnotatedComponent;

/** Applies camouflage before the native flock alarm marks its candidate as a target. */
final class BushFlockSensor implements Sensor {
    private final SensorBeacon nativeSensor;
    private final BushDetectionFilter filter;
    private final int message;
    private final boolean consume;
    private final boolean once;

    BushFlockSensor(SensorBeacon nativeSensor, BushDetectionFilter filter, int message, boolean consume, boolean once) {
        this.nativeSensor = nativeSensor;
        this.filter = filter;
        this.message = message;
        this.consume = consume;
        this.once = once;
    }

    @Override public boolean matches(Ref<EntityStore> npc, ExecutionSupport support, double seconds, Store<EntityStore> store) {
        if (!once || !nativeSensor.isTriggered()) {
            var beacons = store.getComponent(npc, BeaconSupport.getComponentType());
            if (beacons != null && beacons.isMessageQueued(message)) {
                var target = beacons.peekMessage(message);
                if (target != null && !filter.matchesEntity(npc, target, support, store)) {
                    if (consume) beacons.pollMessage(message);
                    ((EntityPositionProvider) nativeSensor.getSensorInfo()).clear();
                    return false;
                }
            }
        }
        return nativeSensor.matches(npc, support, seconds, store);
    }

    @Override public InfoProvider getSensorInfo() { return nativeSensor.getSensorInfo(); }
    @Override public void done() { nativeSensor.done(); }
    @Override public void clearOnce() { nativeSensor.clearOnce(); }
    @Override public void setOnce() { nativeSensor.setOnce(); }
    @Override public boolean isTriggered() { return nativeSensor.isTriggered(); }
    @Override public boolean processDelay(float dt) { return nativeSensor.processDelay(dt); }
    @Override public IAnnotatedComponent getParent() { return nativeSensor.getParent(); }
    @Override public int getIndex() { return nativeSensor.getIndex(); }
    @Override public String getLabel() { return nativeSensor.getLabel(); }
    @Override public void setContext(IAnnotatedComponent parent, int index) { nativeSensor.setContext(parent, index); }
    @Override public void getInfo(ExecutionSupport support, ComponentInfo info) { nativeSensor.getInfo(support, info); }
}
