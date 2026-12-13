package dev.ifelse.zirion.genesis.control;

import com.google.gson.JsonParser;
import com.hypixel.hytale.server.core.Message;
import com.hypixel.hytale.server.core.ui.builder.UICommandBuilder;
import com.hypixel.hytale.server.core.ui.builder.UIEventBuilder;
import dev.ifelse.zirion.genesis.core.genetics.AllelePair;
import dev.ifelse.zirion.genesis.core.genetics.ContentId;
import dev.ifelse.zirion.genesis.core.knowledge.KnowledgeService.AnalysisView;
import dev.ifelse.zirion.genesis.core.knowledge.KnowledgeSubject;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

class GeneCardPageTest {
    private static final KnowledgeSubject SUBJECT = new KnowledgeSubject(KnowledgeSubject.Kind.CREATURE, UUID.randomUUID());
    private static final ContentId FAMILY = ContentId.parse("genesis:canids");

    @Test
    void emitsOnlyRowsFromAnalysisAndIncludesBothCopiesOfTheAllele() {
        var gene = ContentId.parse("genesis:temper");
        var allele = ContentId.parse("genesis:cautious");
        var builder = new UICommandBuilder();

        new GeneCardPage(null, new AnalysisView(SUBJECT, Map.of(gene, new AllelePair(allele, allele)), false),
                FAMILY, "server.genesis.scan.card.empty").build(builder);

        assertEquals(1, rows(builder));
        assertEquals("genesis:temper", value(builder, "#Pairs[0] #Gene.Text"));
        assertEquals("genesis:cautious / genesis:cautious", value(builder, "#Pairs[0] #Pair.Text"));
    }

    @Test
    void codePageSendsTheCompleteCodeToOneCopyableField() {
        var code = "GEN1." + "A".repeat(3500) + ".deadbeef";
        var builder = new UICommandBuilder();

        new GenesisCodePage(null, code).build(builder);

        assertEquals(code, value(builder, "#Code.Value"));
        assertEquals(5, builder.getCommands().length);
    }

    @Test
    void emptyAnalysisEmitsNoGeneRows() {
        var builder = new UICommandBuilder();

        new GeneCardPage(null, new AnalysisView(SUBJECT, Map.of(), false), FAMILY, "server.genesis.scan.card.empty").build(builder);

        assertEquals(0, rows(builder));
        assertEquals("false", value(builder, "#Columns.Visible"));
    }

    @Test
    void saveNameBindsTheLiveTextFieldValue() {
        var editor = new GeneCardPage.NameEditor(Message.translation("server.genesis.observe.card.fox"), "", name -> null);
        var page = new GeneCardPage(null, new AnalysisView(SUBJECT, Map.of(), false),
                FAMILY, "server.genesis.scan.card.empty", editor);
        var events = new UIEventBuilder();
        page.bind(events);

        assertEquals(1, events.getEvents().length);
        var event = events.getEvents()[0];
        assertEquals("#RenameSave", event.selector);
        assertEquals("#NameInput.Value", JsonParser.parseString(event.data).getAsJsonObject().get("@Name").getAsString());
    }

    private static long rows(UICommandBuilder builder) {
        return Arrays.stream(builder.getCommands()).filter(command -> "#Pairs".equals(command.selector)).count();
    }

    private static String value(UICommandBuilder builder, String selector) {
        var data = Arrays.stream(builder.getCommands()).filter(command -> selector.equals(command.selector))
                .findFirst().orElseThrow().data;
        return JsonParser.parseString(data).getAsJsonObject().get("0").getAsString();
    }
}
