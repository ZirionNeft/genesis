package dev.ifelse.zirion.genesis.control;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Every refused input has one player-facing message; fatigue is the stored cooldown, not a generic refusal. */
class TamingEmotesTest {
    @Test void anActiveCooldownIsReportedAsFatigue() {
        assertEquals("tired", TamingEmotes.messageKey("TIRED INTERRUPTED RETRY_AT 2026-12-04T00:00:00Z"));
        assertEquals("tired", TamingEmotes.messageKey("TIRED FEAR_FAILURE RETRY_AT 2026-12-04T00:00:00Z"));
        assertEquals("tired", TamingEmotes.messageKey("TIRED"));
        assertEquals("unverified", TamingEmotes.messageKey("ADMISSION_DENIED details"));
    }

    @Test void finishedAndRefusedInputsKeepTheirOwnMessage() {
        assertEquals("turnLimit", TamingEmotes.messageKey("TURN_LIMIT_FAILURE RETRY_AT 2026-12-04T00:00:00Z"));
        assertEquals("interrupted", TamingEmotes.messageKey("INTERRUPTED"));
        assertEquals("outOfRange", TamingEmotes.messageKey("OUT_OF_RANGE TURN 3"));
        assertEquals("giveSpace", TamingEmotes.messageKey("PANICKING"));
        assertEquals("adopted", TamingEmotes.messageKey("ADOPTED"));
        assertEquals("wildRoleStorageUnavailable", TamingEmotes.messageKey("WILD_ROLE_STORAGE_UNAVAILABLE"));
        assertEquals("unavailable", TamingEmotes.messageKey("CANDIDATE_UNAVAILABLE"));
    }
}
