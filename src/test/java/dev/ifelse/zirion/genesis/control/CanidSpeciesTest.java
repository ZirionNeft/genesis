package dev.ifelse.zirion.genesis.control;

import dev.ifelse.zirion.genesis.core.wild.ObservableCanid;
import dev.ifelse.zirion.genesis.persistence.taming.ControlRoleBinding;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;

class CanidSpeciesTest {
    @Test void everyWildWolfRoleHasObservationAndOwnedBinding() {
        assertEquals(Optional.of(ObservableCanid.BLACK_WOLF), ObservableCanid.forRole("Wolf_Black"));
        assertEquals(Optional.of(ObservableCanid.WHITE_WOLF), ObservableCanid.forRole("Wolf_White"));
        assertEquals(ControlRoleBinding.WOLF_BLACK, ControlRoleBinding.forSource("Wolf_Black"));
        assertEquals(ControlRoleBinding.WOLF_WHITE, ControlRoleBinding.forSource("Wolf_White"));
        assertEquals(ControlRoleBinding.WOLF_WHITE,
                ControlRoleBinding.forControlled("Genesis_Owned_Wolf_White"));
        assertEquals(ObservableCanid.BLACK_WOLF.founder(), ObservableCanid.WHITE_WOLF.founder());
    }
}
