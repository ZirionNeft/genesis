package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.protocol.packets.interface_.CustomPageLifetime;
import com.hypixel.hytale.server.core.Message;
import com.hypixel.hytale.server.core.entity.entities.player.pages.BasicCustomUIPage;
import com.hypixel.hytale.server.core.ui.builder.UICommandBuilder;
import com.hypixel.hytale.server.core.universe.PlayerRef;

import javax.annotation.Nonnull;

/** Opens only after the caller decodes current disclosure rights from server state. */
final class GenesisCodePage extends BasicCustomUIPage {
    private final String code;

    GenesisCodePage(PlayerRef player, String code) {
        super(player, CustomPageLifetime.CanDismiss);
        this.code = code;
    }

    @Override
    public void build(@Nonnull UICommandBuilder builder) {
        builder.append("Genesis/GenesisCode.ui");
        builder.append("Genesis/DismissHint.ui");
        builder.set("#Title.Text", Message.translation("server.genesis.code.title"));
        builder.set("#Help.Text", Message.translation("server.genesis.code.copy"));
        builder.set("#Code.Value", code);
    }
}
