package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.server.core.Message;
import com.hypixel.hytale.server.core.ui.builder.UICommandBuilder;
import com.hypixel.hytale.server.core.universe.PlayerRef;
import dev.ifelse.zirion.genesis.core.genetics.ContentId;
import dev.ifelse.zirion.genesis.core.knowledge.KnowledgeService.AnalysisView;

import javax.annotation.Nonnull;

final class GeneCardPage extends AnimalCardPage {
    private final AnalysisView analysis;
    private final String emptyMessage;

    GeneCardPage(PlayerRef player, AnalysisView analysis, ContentId family, String emptyMessage) {
        super(player, family);
        this.analysis = analysis;
        this.emptyMessage = emptyMessage;
    }

    @Override
    public void build(@Nonnull UICommandBuilder builder) {
        builder.append("Genesis/GeneCard.ui");
        builder.append("#Food", "Genesis/AnimalFood.ui");
        builder.append("Genesis/DismissHint.ui");
        builder.set("#Title.Text", Message.translation("server.genesis.scan.card.title"));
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
}
