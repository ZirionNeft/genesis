package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.protocol.packets.interface_.CustomPageLifetime;
import com.hypixel.hytale.server.core.Message;
import com.hypixel.hytale.server.core.entity.entities.player.pages.BasicCustomUIPage;
import com.hypixel.hytale.server.core.ui.builder.UICommandBuilder;
import com.hypixel.hytale.server.core.universe.PlayerRef;
import dev.ifelse.zirion.genesis.core.knowledge.KnowledgeService.AnalysisView;

import javax.annotation.Nonnull;

final class GeneCardPage extends BasicCustomUIPage {
    private final AnalysisView analysis;
    private final String emptyMessage;

    GeneCardPage(PlayerRef player, AnalysisView analysis) {
        this(player, analysis, "server.genesis.scan.card.empty");
    }

    GeneCardPage(PlayerRef player, AnalysisView analysis, String emptyMessage) {
        super(player, CustomPageLifetime.CanDismiss);
        this.analysis = analysis;
        this.emptyMessage = emptyMessage;
    }

    @Override
    public void build(@Nonnull UICommandBuilder builder) {
        builder.append("Genesis/GeneCard.ui");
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
