package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.logger.HytaleLogger;
import com.hypixel.hytale.protocol.FormattedMessage;
import com.hypixel.hytale.protocol.Packet;
import com.hypixel.hytale.protocol.packets.interface_.EventTitleStyle;
import com.hypixel.hytale.protocol.packets.interface_.HideEventTitle;
import com.hypixel.hytale.protocol.packets.interface_.ShowEventTitle;
import com.hypixel.hytale.server.core.Message;
import com.hypixel.hytale.server.core.io.adapter.PacketAdapters;
import com.hypixel.hytale.server.core.io.adapter.PacketFilter;
import com.hypixel.hytale.server.core.io.adapter.PlayerPacketWatcher;
import com.hypixel.hytale.server.core.modules.entity.component.ModelComponent;
import com.hypixel.hytale.server.core.modules.entity.component.TransformComponent;
import com.hypixel.hytale.server.core.modules.entity.damage.DeathComponent;
import com.hypixel.hytale.server.core.modules.i18n.I18nModule;
import com.hypixel.hytale.server.core.task.TaskRegistry;
import com.hypixel.hytale.server.core.universe.PlayerRef;
import com.hypixel.hytale.server.core.universe.world.ParticleUtil;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import com.hypixel.hytale.server.core.util.NotificationUtil;
import dev.ifelse.zirion.genesis.config.NpcTamingCatalog;
import org.joml.Vector3d;

import java.util.ArrayDeque;
import java.util.Map;
import java.util.Objects;
import java.util.WeakHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

/** Cosmetic pet reactions and admission to Hytale's shared event-title slot. */
final class PetPresentation implements AutoCloseable {
    private static final HytaleLogger LOGGER = HytaleLogger.forEnclosingClass();
    private static final String ADOPTION = "server.genesis.adoption.";
    private static final int CAPTIONS = 6;
    private static final long TITLE_GAP = TimeUnit.MILLISECONDS.toNanos(200);
    private final Map<PlayerRef, TitleSlot> titles = new WeakHashMap<>();
    private final TaskRegistry tasks;
    private final PacketFilter observer;
    private boolean closed;

    PetPresentation(TaskRegistry tasks) {
        this.tasks = tasks;
        observer = PacketAdapters.registerOutbound((PlayerPacketWatcher) this::observe);
    }

    static Message speciesName(String role) {
        return Message.translation(speciesNameKey(role));
    }

    static String speciesNameKey(String role) {
        var catalog = NpcTamingCatalog.bundled();
        var binding = catalog.forControlled(role);
        if (binding == null) binding = catalog.forSource(role);
        return binding == null ? "server.genesis.petMap.marker" : "server.genesis.observe.card." + binding.observation().cardKey();
    }

    static String plainText(FormattedMessage name, String language) {
        return name.rawText != null ? name.rawText : plainTranslation(name.messageId, language);
    }

    static String plainTranslation(String key, String language) {
        return Objects.requireNonNullElse(I18nModule.get().getMessage(language, key), key);
    }

    void adopted(PlayerRef actor, Ref<EntityStore> target, Store<EntityStore> store) {
        showEffect("Genesis_Pet_Bond", target, store, 0.35);
        var player = actor.getReference();
        if (player == null || !player.isValid() || player.getStore() != store) return;
        var caption = Message.translation(ADOPTION + "caption." + ThreadLocalRandom.current().nextInt(CAPTIONS));
        var title = new ShowEventTitle(0.35f, 0.6f, 4f, null, EventTitleStyle.Major,
                Message.translation(ADOPTION + "title").getFormattedMessage(), caption.getFormattedMessage());
        synchronized (titles) {
            if (closed) return;
            long now = System.nanoTime();
            var slot = titles.computeIfAbsent(actor, ignored -> new TitleSlot(now));
            slot.enqueue(title);
            schedule(actor, slot, Math.max(TITLE_GAP, slot.remaining(now)));
        }
    }

    static void offended(PlayerRef actor, Ref<EntityStore> target, Store<EntityStore> store) {
        showEffect("Angry", target, store, 1);
        try {
            if (actor.getPacketHandler().stillActive()) NotificationUtil.sendNotification(actor.getPacketHandler(),
                    Message.translation("server.genesis.petName.offended"));
        } catch (RuntimeException cosmetic) {
            LOGGER.atWarning().withCause(cosmetic).log("Genesis pet rename notification was not shown");
        }
    }

    private static void showEffect(String id, Ref<EntityStore> target, Store<EntityStore> store, double relativeHeight) {
        try {
            if (target == null || !target.isValid() || target.getStore() != store
                    || store.getComponent(target, DeathComponent.getComponentType()) != null) return;
            var transform = store.getComponent(target, TransformComponent.getComponentType());
            if (transform == null || !transform.getPosition().isFinite()) return;
            var component = store.getComponent(target, ModelComponent.getComponentType());
            var model = component == null ? null : component.getModel();
            double height = model == null ? 0.6 : model.getEyeHeight();
            ParticleUtil.spawnParticleEffect(id, new Vector3d(transform.getPosition()).add(0, height * relativeHeight, 0), store);
        } catch (RuntimeException cosmetic) {
            LOGGER.atWarning().withCause(cosmetic).log("Genesis pet particle effect %s was not shown", id);
        }
    }

    private void observe(PlayerRef actor, Packet packet) {
        if (actor == null || !(packet instanceof ShowEventTitle || packet instanceof HideEventTitle)) return;
        synchronized (titles) {
            if (closed) return;
            long now = System.nanoTime();
            var slot = titles.computeIfAbsent(actor, ignored -> new TitleSlot(now));
            if (slot.observe(packet, now)) schedule(actor, slot, slot.remaining(now));
        }
    }

    private void sendWhenFree(PlayerRef actor, TitleSlot slot, long wakeId) {
        synchronized (titles) {
            if (closed || titles.get(actor) != slot || slot.wakeId != wakeId) return;
            slot.wake = null;
            if (!actor.getPacketHandler().stillActive()) {
                titles.remove(actor);
                return;
            }
            long now = System.nanoTime();
            var title = slot.take(now);
            if (title != null) {
                // The outbound watcher runs synchronously. Keep admission and the packet write together.
                try {
                    actor.getPacketHandler().writeNoCache(title);
                } catch (RuntimeException cosmetic) {
                    LOGGER.atWarning().withCause(cosmetic).log("Genesis adoption title was not shown");
                }
            }
            schedule(actor, slot, slot.remaining(now));
        }
    }

    private void schedule(PlayerRef actor, TitleSlot slot, long delay) {
        if (slot.pending.isEmpty()) return;
        long wakeAt = System.nanoTime() + delay;
        if (slot.wake != null) {
            if (slot.wakeAt - wakeAt <= 0) return;
            slot.wake.cancel(false);
        }
        slot.wakeAt = wakeAt;
        long wakeId = ++slot.wakeId;
        try {
            slot.wake = tasks.schedule(() -> sendWhenFree(actor, slot, wakeId), delay, TimeUnit.NANOSECONDS);
        } catch (RejectedExecutionException stopping) {
            titles.remove(actor);
        }
    }

    /** One shared title slot per connection; a native title always takes priority. */
    static final class TitleSlot {
        private final ArrayDeque<ShowEventTitle> pending = new ArrayDeque<>();
        private ShowEventTitle showing;
        private long holdUntil;
        private long busyUntil;
        private ScheduledFuture<?> wake;
        private long wakeId;
        private long wakeAt;

        TitleSlot(long now) {
            busyUntil = now;
        }

        void enqueue(ShowEventTitle title) {
            pending.addLast(title);
        }

        boolean observe(Packet packet, long now) {
            if (packet == showing) return false;
            float seconds = switch (packet) {
                case ShowEventTitle title -> title.fadeInDuration + title.duration + title.fadeOutDuration;
                case HideEventTitle hide -> hide.fadeOutDuration;
                default -> Float.NaN;
            };
            if (!Float.isFinite(seconds)) return false;
            if (showing != null && holdUntil - now > 0) pending.addFirst(showing);
            showing = null;
            busyUntil = now + durationNanos(seconds) + TITLE_GAP;
            return true;
        }

        long remaining(long now) {
            return Math.max(0, busyUntil - now);
        }

        ShowEventTitle take(long now) {
            if (remaining(now) > 0 || pending.isEmpty()) return null;
            showing = pending.removeFirst();
            holdUntil = now + durationNanos(showing.fadeInDuration + showing.duration);
            busyUntil = holdUntil + durationNanos(showing.fadeOutDuration) + TITLE_GAP;
            return showing;
        }

        private static long durationNanos(float seconds) {
            return Math.round(Math.max(0, seconds) * 1_000_000_000.0);
        }
    }

    @Override public void close() {
        synchronized (titles) {
            closed = true;
            for (var slot : titles.values()) {
                if (slot.wake != null) slot.wake.cancel(false);
            }
            titles.clear();
        }
        PacketAdapters.deregisterOutbound(observer);
    }
}
