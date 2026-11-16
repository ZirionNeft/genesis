package dev.ifelse.zirion.genesis.prototype.compatibility;

import com.hypixel.hytale.codec.Codec;
import com.hypixel.hytale.codec.KeyedCodec;
import com.hypixel.hytale.codec.builder.BuilderCodec;
import com.hypixel.hytale.component.Component;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;

/** Independent synthetic data witness; never provenance, ownership or gameplay progress. */
public final class ContactPreservationWitness implements Component<EntityStore> {
    public static final String ID = "genesis:contact_preservation_witness_v1";
    public static final BuilderCodec<ContactPreservationWitness> CODEC = BuilderCodec.builder(ContactPreservationWitness.class, ContactPreservationWitness::new)
            .append(new KeyedCodec<>("Payload", Codec.STRING), (w, value) -> w.payload = value, w -> w.payload).add().build();
    private String payload = "inert";
    public ContactPreservationWitness() {}
    public ContactPreservationWitness(String payload) { this.payload = java.util.Objects.requireNonNull(payload); }
    public String payload() { return payload; }
    @Override public ContactPreservationWitness clone() { return new ContactPreservationWitness(payload); }
}
