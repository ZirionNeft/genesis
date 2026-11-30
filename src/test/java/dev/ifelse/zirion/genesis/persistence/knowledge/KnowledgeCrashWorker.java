package dev.ifelse.zirion.genesis.persistence.knowledge;

import com.google.gson.JsonParser;
import dev.ifelse.zirion.genesis.config.CatalogLoader;
import dev.ifelse.zirion.genesis.core.config.ServerConfig;
import dev.ifelse.zirion.genesis.core.code.v2.*;
import dev.ifelse.zirion.genesis.core.genetics.ContentId;
import dev.ifelse.zirion.genesis.core.knowledge.*;
import dev.ifelse.zirion.genesis.persistence.StorageRuntime;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;

public final class KnowledgeCrashWorker {
    static final dev.ifelse.zirion.genesis.core.content.v2.CatalogBundle BUNDLE =
            new CatalogLoader().loadBundled(KnowledgeCrashWorker.class.getClassLoader());
    static final KnowledgeService POLICY = new KnowledgeService(BUNDLE, BUNDLE.defaults().genesisCode());
    static final UUID VIEWER = new UUID(10, 1), OPERATION = new UUID(10, 2);
    static final KnowledgeSubject SUBJECT = new KnowledgeSubject(KnowledgeSubject.Kind.WILD_CANDIDATE, new UUID(10, 3));
    static final DisclosureAccess ACCESS = access(VIEWER, SUBJECT);
    static final ContentId PATTERN = ContentId.parse("genesis:pattern");
    static final GenesisBlueprint WOLF = blueprint(0);

    static GenesisBlueprint blueprint(int index) {
        try (var in = new InputStreamReader(Objects.requireNonNull(KnowledgeCrashWorker.class.getResourceAsStream("/genesis-code-v2-vectors.json")), StandardCharsets.UTF_8)) {
            var code = JsonParser.parseReader(in).getAsJsonObject().getAsJsonArray("cases").get(index).getAsJsonObject().get("code").getAsString();
            return new GenesisCodeCodec(BUNDLE.defaults().genesisCode().limits()).decode(code);
        } catch (java.io.IOException failure) { throw new IllegalStateException(failure); }
    }

    static DisclosureAccess access(UUID viewer, KnowledgeSubject subject) {
        return new DisclosureAccess(viewer, subject, 0, EnumSet.allOf(DisclosureAccess.Permission.class));
    }

    static StorageRuntime open(Path path) {
        var settings = BUNDLE.defaults().storage();
        var sqlite = new ServerConfig.Storage(
                ServerConfig.Provider.SQLITE, settings.requiredConsistency(),
                settings.failIfUnavailable(), settings.allowExperimental(), settings.nativeStorage(), settings.sqlite(),
                settings.postgresql(), settings.backup(), settings.migration());
        var runtime = StorageRuntime.start(path, sqlite, Duration.ofSeconds(3));
        runtime.ready().join();
        return runtime;
    }

    public static void main(String[] args) {
        var runtime = open(Path.of(args[0]));
        long first = runtime.useKnowledge(POLICY, repo -> repo.observe(OPERATION, WOLF, ACCESS, Set.of("pattern"))).join();
        if (first != 1) throw new AssertionError("Historical receipt changed");
        if (args[1].equals("crash")) {
            long second = runtime.useKnowledge(POLICY, repo -> repo.analyze(new UUID(10, 4), WOLF, ACCESS, Set.of(PATTERN))).join();
            if (second != 2) throw new AssertionError("Analysis missing");
            Runtime.getRuntime().halt(73);
        }
        var passport = runtime.useKnowledge(POLICY, repo -> repo.passport(WOLF, ACCESS)).join();
        var analysis = runtime.useKnowledge(POLICY, repo -> repo.analysis(WOLF, ACCESS)).join();
        if (!passport.observedVisualTraits().keySet().equals(Set.of("pattern"))
                || !analysis.knownGenes().keySet().equals(Set.of(PATTERN))) throw new AssertionError("Lost facts");
        runtime.closeAsync().join();
    }
}
