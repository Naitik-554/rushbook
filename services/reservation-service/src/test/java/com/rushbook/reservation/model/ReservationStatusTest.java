package com.rushbook.reservation.model;

import static com.rushbook.reservation.model.ReservationStatus.CONFIRMED;
import static com.rushbook.reservation.model.ReservationStatus.HELD;
import static com.rushbook.reservation.model.ReservationStatus.PAYMENT_PENDING;
import static com.rushbook.reservation.model.ReservationStatus.RELEASED;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.EnumSet;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

class ReservationStatusTest {

    @ParameterizedTest(name = "{0} -> {1} allowed={2}")
    @CsvSource({
            "HELD,            PAYMENT_PENDING, true",
            "HELD,            RELEASED,        true",
            "HELD,            CONFIRMED,       false",
            "HELD,            HELD,            false",
            "PAYMENT_PENDING, CONFIRMED,       true",
            "PAYMENT_PENDING, RELEASED,        true",
            "PAYMENT_PENDING, HELD,            false",
            "CONFIRMED,       RELEASED,        true",
            "CONFIRMED,       HELD,            false",
            "CONFIRMED,       PAYMENT_PENDING, false",
    })
    void canTransitionTo_matchesStateMachine(ReservationStatus from, ReservationStatus to, boolean allowed) {
        assertThat(from.canTransitionTo(to)).isEqualTo(allowed);
    }

    @ParameterizedTest
    @EnumSource(ReservationStatus.class)
    void canTransitionTo_fromReleased_isAlwaysFalse(ReservationStatus target) {
        assertThat(RELEASED.canTransitionTo(target)).isFalse();
    }

    @Test
    void canReleaseWith_eachStatus_allowsOnlyItsReasons() {
        assertThat(allowedReasons(HELD)).containsExactlyInAnyOrder(ReleaseReason.EXPIRED, ReleaseReason.USER_RELEASED);
        assertThat(allowedReasons(PAYMENT_PENDING)).containsExactlyInAnyOrder(
                ReleaseReason.EXPIRED, ReleaseReason.PAYMENT_FAILED, ReleaseReason.ORDER_CANCELLED);
        assertThat(allowedReasons(CONFIRMED)).containsExactly(ReleaseReason.REFUNDED);
        assertThat(allowedReasons(RELEASED)).isEmpty();
    }

    @Test
    void isActive_onlyHeldAndPaymentPending_returnsTrue() {
        assertThat(EnumSet.allOf(ReservationStatus.class).stream().filter(ReservationStatus::isActive))
                .containsExactlyInAnyOrder(HELD, PAYMENT_PENDING);
    }

    private static Set<ReleaseReason> allowedReasons(ReservationStatus status) {
        Set<ReleaseReason> reasons = EnumSet.noneOf(ReleaseReason.class);
        for (ReleaseReason reason : ReleaseReason.values()) {
            if (status.canReleaseWith(reason)) {
                reasons.add(reason);
            }
        }
        return reasons;
    }
}
