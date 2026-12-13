package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.protocol.packets.interface_.CustomUIEventBindingType;
import com.hypixel.hytale.server.core.Message;
import com.hypixel.hytale.server.core.ui.builder.EventData;
import com.hypixel.hytale.server.core.ui.builder.UICommandBuilder;
import com.hypixel.hytale.server.core.ui.builder.UIEventBuilder;
import com.hypixel.hytale.server.core.universe.PlayerRef;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import dev.ifelse.zirion.genesis.core.genetics.ContentId;
import dev.ifelse.zirion.genesis.core.knowledge.KnowledgeService.AnalysisView;
import dev.ifelse.zirion.genesis.persistence.taming.TamingRepository;
import dev.ifelse.zirion.genesis.persistence.taming.TamingRepository.PetRename;

import javax.annotation.Nonnull;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

final class GeneCardPage extends AnimalCardPage {
    private static final String NAME = "server.genesis.petName.";
    private final AnalysisView analysis;
    private final String emptyMessage;
    private final NameEditor editor;
    private final String token = UUID.randomUUID().toString();
    private String petName;
    private boolean renamePending;

    record NameEditor(Message species, String name, Function<String, CompletableFuture<PetRename>> save) {}

    GeneCardPage(PlayerRef player, AnalysisView analysis, ContentId family, String emptyMessage) {
        this(player, analysis, family, emptyMessage, null);
    }

    GeneCardPage(PlayerRef player, AnalysisView analysis, ContentId family, String emptyMessage, NameEditor editor) {
        super(player, family);
        this.analysis = analysis;
        this.emptyMessage = emptyMessage;
        this.editor = editor;
        petName = editor == null ? "" : editor.name();
    }

    @Override
    public void build(@Nonnull UICommandBuilder builder) {
        builder.append("Genesis/GeneCard.ui");
        builder.append("#Food", "Genesis/AnimalFood.ui");
        builder.append("Genesis/DismissHint.ui");
        builder.set("#Title.Text", Message.translation("server.genesis.scan.card.title"));
        if (editor != null) {
            builder.set("#Rename.Visible", true);
            builder.set("#NameInput.PlaceholderText", editor.species());
            builder.set("#NameInput.Value", petName);
            builder.set("#RenameHint.Text", Message.translation(NAME + "warning")
                    .param("minutes", TamingRepository.PET_RENAME_SENSITIVITY.toMinutes()));
            builder.set("#RenameSave.Disabled", editor.save() == null);
            if (editor.save() == null) {
                builder.set("#RenameStatus.Text", Message.translation(NAME + "unavailable"));
                builder.set("#RenameStatus.Visible", true);
            }
        }
        builder.set("#Summary.Text", Message.translation(analysis.knownGenes().isEmpty()
                ? emptyMessage : "server.genesis.scan.card.summary")
                .param("count", analysis.knownGenes().size()));
        builder.set("#GeneHeading.Text", Message.translation("server.genesis.scan.card.gene"));
        builder.set("#PairHeading.Text", Message.translation("server.genesis.scan.card.pair"));
        builder.set("#Columns.Visible", !analysis.knownGenes().isEmpty());

        int index = 0;
        for (var entry : analysis.knownGenes().entrySet()) {
            builder.append("#Pairs", "Genesis/GeneCardRow.ui");
            String row = "#Pairs[" + index++ + "]";
            var pair = entry.getValue();
            builder.set(row + " #Gene.Text", entry.getKey().toString());
            builder.set(row + " #Pair.Text", pair.first() + " / " + pair.second());
        }
    }

    @Override void bind(UIEventBuilder events) {
        if (editor != null && editor.save() != null) {
            events.addEventBinding(CustomUIEventBindingType.Activating, "#RenameSave",
                    EventData.of("Token", token).append("@Name", "#NameInput.Value"), false);
        }
    }

    @Override public void handleDataEvent(Ref<EntityStore> ref, Store<EntityStore> store, NameSubmission input) {
        if (editor == null || editor.save() == null || renamePending || !token.equals(input.token()) || !current(ref, store)) return;
        final String name;
        try {
            if (input.name() == null) return;
            name = TamingRepository.normalizePetName(input.name());
        } catch (IllegalArgumentException invalid) {
            renameFeedback("invalid", false);
            return;
        }
        renamePending = true;
        var ui = new UICommandBuilder();
        ui.set("#RenameSave.Disabled", true);
        sendUpdate(ui);
        editor.save().apply(name).whenCompleteAsync((result, failure) -> {
            renamePending = false;
            if (!current(ref, store)) return;
            if (failure != null) {
                renameFeedback("unavailable", false);
                return;
            }
            var stored = result.name().orElse(null);
            petName = stored == null ? "" : stored.name();
            renameFeedback(result.changed() && stored != null && stored.offended() ? "offended" : "saved", true);
        }, store.getExternalData().getWorld());
    }

    private void renameFeedback(String key, boolean refreshInput) {
        var ui = new UICommandBuilder();
        if (refreshInput) ui.set("#NameInput.Value", petName);
        ui.set("#RenameSave.Disabled", false);
        ui.set("#RenameStatus.Text", Message.translation(NAME + key));
        ui.set("#RenameStatus.Visible", true);
        sendUpdate(ui);
    }
}
