package dev.ifelse.zirion.genesis;

import com.hypixel.hytale.server.core.plugin.JavaPlugin;
import com.hypixel.hytale.server.core.plugin.JavaPluginInit;
import dev.ifelse.zirion.genesis.control.ExternalNpcControl;
import dev.ifelse.zirion.genesis.control.TamingFoodRegistry;
import dev.ifelse.zirion.genesis.control.NpcControlRuntime;
import dev.ifelse.zirion.genesis.config.ConfigurationException;
import dev.ifelse.zirion.genesis.config.ConfigurationRuntime;
import dev.ifelse.zirion.genesis.config.NpcTamingCatalog;
import dev.ifelse.zirion.genesis.config.RuntimeBootstrap;
import dev.ifelse.zirion.genesis.prototype.AnatomyProbeCommand;
import dev.ifelse.zirion.genesis.prototype.CompatibilityProbeCommand;
import dev.ifelse.zirion.genesis.prototype.compatibility.RoleProbeSetup;

import javax.annotation.Nonnull;

/** Entry point for Genesis, developed by Zirion and published by if-else.dev. */
public final class GenesisPlugin extends JavaPlugin {
    private ConfigurationRuntime runtimeConfiguration;
    private NpcControlRuntime controlRuntime;
    private volatile dev.ifelse.zirion.genesis.persistence.StorageRuntime storage;
    public dev.ifelse.zirion.genesis.persistence.StorageRuntime storage() { return storage; }

    /**
     * Enroll a trusted server integration during setup, before Genesis starts.
     * Its source must cover every external owner and controller in the deployment.
     */
    public ExternalNpcControl.Registration registerExternalNpcControl(ExternalNpcControl.Source source) {
        if (controlRuntime == null) throw new IllegalStateException("Genesis setup has not completed");
        return controlRuntime.registerExternalControl(source);
    }

    /** Register a species-specific item binding in a dependent plugin's setup, before Genesis starts. */
    public void registerTamingFood(TamingFoodRegistry.Food food) {
        if (controlRuntime == null) throw new IllegalStateException("Genesis setup has not completed");
        controlRuntime.registerTamingFood(food);
    }

    public GenesisPlugin(@Nonnull JavaPluginInit init) {
        super(init);
    }

    @Override
    protected void setup() {
        controlRuntime = NpcControlRuntime.installForPlugin(() -> runtimeConfiguration == null ? null : runtimeConfiguration.snapshot());
        controlRuntime.installNativeTracking(this, () -> storage);
        RoleProbeSetup.install(this, controlRuntime.diagnosticObserver());
        if (Boolean.getBoolean("genesis.anatomyProbe")) {
            getCommandRegistry().registerCommand(new AnatomyProbeCommand());
            getLogger().atInfo().log("Genesis stage 0 anatomy probe enabled");
        }
        if (Boolean.getBoolean("genesis.compatibilityProbe")) {
            getCommandRegistry().registerCommand(new CompatibilityProbeCommand(getLogger()));
            getLogger().atInfo().log("Genesis read-only compatibility probe enabled");
        }
        try {
            var loaded = RuntimeBootstrap.load(getClass().getClassLoader(),
                    getDataDirectory().resolve(RuntimeBootstrap.CONFIG_FILENAME));
            NpcTamingCatalog.bundled().validateFounders(loaded.snapshot().catalogs());
            runtimeConfiguration = loaded;
        } catch (ConfigurationException failure) {
            getLogger().atWarning().log("Genesis v0.7 definitions unavailable [%s] at %s; prototype remains available",
                    failure.code(), failure.path());
        }
    }

    @Override
    protected void start() {
        if (runtimeConfiguration != null) {
            storage = dev.ifelse.zirion.genesis.persistence.StorageRuntime.start(getDataDirectory(), runtimeConfiguration.snapshot().config().storage(), java.time.Duration.ofSeconds(3));
            storage.ready().whenComplete((identity, failure) -> {
                if (failure == null) {
                    getLogger().atInfo().log("Genesis storage READY provider=%s identity=%s",
                            storage.provider().name().toLowerCase(java.util.Locale.ROOT), identity);
                } else if (storage.state() == dev.ifelse.zirion.genesis.persistence.StorageRuntime.State.CLOSING || storage.state() == dev.ifelse.zirion.genesis.persistence.StorageRuntime.State.CLOSED) {
                    getLogger().atInfo().log("Genesis storage startup stopped during shutdown");
                } else {
                    getLogger().atSevere().log("Genesis storage FAILED; gameplay unavailable; no fallback (%s)", failure.getClass().getSimpleName());
                }
            });
        }
        controlRuntime.startProjection();
        getLogger().atInfo().log("Genesis %s started; v0.7 definitions %s", getManifest().getVersion(),
                runtimeConfiguration == null ? "unavailable" : "loaded");
    }

    @Override
    protected void shutdown() {
        if (controlRuntime != null) controlRuntime.close();
        if (storage != null) {
            var closed = storage.closeAsync();
            if (Thread.currentThread().getName().startsWith("WorldThread")) {
                getLogger().atSevere().log("Genesis shutdown on world thread: storage drain continues asynchronously");
            } else {
                try { closed.get(30, java.util.concurrent.TimeUnit.SECONDS); getLogger().atInfo().log("Genesis storage CLOSED drained=true thread=%s", Thread.currentThread().getName()); }
                catch (Exception failure) { getLogger().atSevere().log("Genesis storage close FAILED (%s)", failure.getClass().getSimpleName()); }
            }
        }
        controlRuntime = null;
        runtimeConfiguration = null;
        getLogger().atInfo().log("Genesis stopped");
    }
}
