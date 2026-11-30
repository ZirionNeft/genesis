package dev.ifelse.zirion.genesis.persistence;

import com.google.gson.*;
import dev.ifelse.zirion.genesis.core.code.ImmutableBytes;
import java.util.Base64;

public final class LedgerJson {
    public static final Gson CODEC = new GsonBuilder()
            .registerTypeAdapter(ImmutableBytes.class, (JsonSerializer<ImmutableBytes>) (bytes, type, context) ->
                    new JsonPrimitive(Base64.getEncoder().encodeToString(bytes.copy())))
            .registerTypeAdapter(ImmutableBytes.class, (JsonDeserializer<ImmutableBytes>) (value, type, context) ->
                    new ImmutableBytes(Base64.getDecoder().decode(value.getAsString())))
            .create();

    private LedgerJson() {}
}
