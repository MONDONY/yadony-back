package com.yadony.api.tracking;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.matching.AnnouncementEntity;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class TrackingActorsTest {

    private final UUID creatorId = UUID.randomUUID();
    private final UUID carrierId = UUID.randomUUID();

    private UserEntity user(UUID id) {
        UserEntity u = new UserEntity();
        ReflectionTestUtils.setField(u, "id", id);
        return u;
    }

    private AnnouncementEntity announcement(UUID carrier) {
        AnnouncementEntity a = new AnnouncementEntity();
        a.setTravelerId(creatorId);
        ReflectionTestUtils.setField(a, "carrierId", carrier);
        return a;
    }

    @Test
    void creator_can_scan_when_no_carrier() {
        assertThat(TrackingActors.canScan(announcement(null), user(creatorId))).isTrue();
        assertThat(TrackingActors.scansAsCarrierOnly(announcement(null), user(creatorId))).isFalse();
    }

    @Test
    void carrier_can_scan_and_read() {
        AnnouncementEntity a = announcement(carrierId);
        assertThat(TrackingActors.canScan(a, user(carrierId))).isTrue();
        assertThat(TrackingActors.canRead(a, user(carrierId))).isTrue();
        assertThat(TrackingActors.scansAsCarrierOnly(a, user(carrierId))).isTrue();
    }

    @Test
    void creator_can_still_scan_when_carrier_assigned() {
        AnnouncementEntity a = announcement(carrierId);
        assertThat(TrackingActors.canScan(a, user(creatorId))).isTrue();
        assertThat(TrackingActors.canRead(a, user(creatorId))).isTrue();
        assertThat(TrackingActors.scansAsCarrierOnly(a, user(creatorId))).isFalse();
    }

    @Test
    void stranger_cannot_scan_nor_read() {
        UserEntity stranger = user(UUID.randomUUID());
        assertThat(TrackingActors.canScan(announcement(carrierId), stranger)).isFalse();
        assertThat(TrackingActors.canRead(announcement(null), stranger)).isFalse();
    }

    @Test
    void carrier_equal_to_creator_is_not_carrier_only() {
        assertThat(TrackingActors.scansAsCarrierOnly(announcement(creatorId), user(creatorId))).isFalse();
    }
}
