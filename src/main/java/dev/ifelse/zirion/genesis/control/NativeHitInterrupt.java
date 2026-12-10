package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.server.core.asset.AssetModule;
import com.hypixel.hytale.server.core.asset.type.entityeffect.config.EntityEffect;
import org.bson.BsonDocument;
import org.bson.BsonString;

/** Update 8 predators refresh this built-in, one-second AI flag every quarter second. */
public final class NativeHitInterrupt {
    private static final String ELIGIBLE = "Hit_Interrupt_Eligible";
    private static final BsonString EFFECT_ID = new BsonString(ELIGIBLE);

    private NativeHitInterrupt() {}

    /** Changes a comparison snapshot only. Native effect components and persisted images stay intact. */
    public static void ignoreEligibility(BsonDocument snapshot) {
        var controller = snapshot.getDocument("Components").getDocument("EffectController", null);
        if (controller == null || !controller.containsKey("ActiveEntityEffects")) return;
        var assets = EntityEffect.getAssetMap();
        var asset = assets.getAsset(ELIGIBLE);
        if (asset == null || asset.getDuration() != 1
                || !AssetModule.get().getBaseAssetPack().getName().equals(assets.getAssetPack(ELIGIBLE))) return;
        var effects = controller.getArray("ActiveEntityEffects");
        if (effects.removeIf(effect -> effect.isDocument() && EFFECT_ID.equals(effect.asDocument().get("EntityEffectId")))
                && effects.isEmpty()) controller.remove("ActiveEntityEffects");
    }
}
