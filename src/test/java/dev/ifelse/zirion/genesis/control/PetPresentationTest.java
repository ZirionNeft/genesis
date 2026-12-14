package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.protocol.packets.interface_.EventTitleStyle;
import com.hypixel.hytale.protocol.packets.interface_.HideEventTitle;
import com.hypixel.hytale.protocol.packets.interface_.ShowEventTitle;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

class PetPresentationTest {
    @Test
    void waitsForNativeTitlesAndRetriesAnInterruptedAdoptionBeforeTheNextOne() {
        var slot = new PetPresentation.TitleSlot(0);
        var discovery = new ShowEventTitle(1, 1, 3, null, EventTitleStyle.Major, null, null);
        var breach = new ShowEventTitle(1, 1, 4, null, EventTitleStyle.GoblinBreach, null, null);
        var first = adoption();
        var next = adoption();

        slot.observe(discovery, 0);
        slot.enqueue(first);
        slot.enqueue(next);
        assertNull(slot.take(seconds(5)));
        assertSame(first, slot.take(seconds(6)));
        assertFalse(slot.observe(first, seconds(6)));

        slot.observe(breach, seconds(7));
        assertNull(slot.take(seconds(13)));
        assertSame(first, slot.take(seconds(14)));
        assertNull(slot.take(seconds(19)));
        assertSame(next, slot.take(seconds(20)));
        assertNull(slot.take(seconds(26)));
    }

    @Test
    void nativeHideFreesTheSlotAfterItsFadeAndDoesNotReplayACompletedAdoption() {
        var slot = new PetPresentation.TitleSlot(0);
        var adoption = adoption();
        slot.enqueue(adoption);
        assertSame(adoption, slot.take(0));
        slot.observe(new HideEventTitle(0.5f), Duration.ofMillis(4_500).toNanos());
        assertNull(slot.take(seconds(6)));

        slot.observe(new ShowEventTitle(1, 1, 30, null, EventTitleStyle.Major, null, null), seconds(10));
        slot.enqueue(adoption);
        slot.observe(new HideEventTitle(1), seconds(11));
        assertNull(slot.take(seconds(12)));
        assertSame(adoption, slot.take(seconds(13)));
    }

    private static ShowEventTitle adoption() {
        return new ShowEventTitle(0.35f, 0.6f, 4, null, EventTitleStyle.Major, null, null);
    }

    private static long seconds(long value) {
        return Duration.ofSeconds(value).toNanos();
    }
}
