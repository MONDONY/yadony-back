package com.yadony.api.company;

import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.common.i18n.TestMessages;
import com.yadony.api.matching.TransportMode;
import com.yadony.api.tracking.TrackingEventType;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Activités d'un membre : drapeau, propriété du lien, pages plafonnées, libellés des étapes. */
class MemberActivityQueryTest {

    private final CompanyMemberRepository members = mock(CompanyMemberRepository.class);
    private final UUID companyId = UUID.randomUUID();
    private final UUID memberId = UUID.randomUUID();

    private MemberActivityQuery query(boolean stores) {
        return new MemberActivityQuery(members, CompanyProperties.defaults(false, stores), TestMessages.resolver());
    }

    private CompanyMemberEntity link(CompanyMemberRole role) {
        CompanyMemberEntity l = role == CompanyMemberRole.STOREKEEPER
                ? new CompanyMemberEntity(companyId, memberId, OffsetDateTime.now(), role, UUID.randomUUID())
                : new CompanyMemberEntity(companyId, memberId, OffsetDateTime.now());
        UUID id = UUID.randomUUID();
        org.springframework.test.util.ReflectionTestUtils.setField(l, "id", id);
        when(members.findById(id)).thenReturn(Optional.of(l));
        return l;
    }

    private static CompanyMemberRepository.MemberActivityRow row(TrackingEventType step, String store,
                                                                 UUID departureStore, TransportMode mode) {
        return new CompanyMemberRepository.MemberActivityRow() {
            public UUID getBidId() { return UUID.randomUUID(); }
            public String getTrackingNumber() { return "DNY1"; }
            public TrackingEventType getStep() { return step; }
            public LocalDateTime getScannedAt() { return LocalDateTime.of(2026, 12, 1, 10, 0); }
            public UUID getStoreId() { return store != null ? UUID.randomUUID() : null; }
            public String getStoreName() { return store; }
            public TransportMode getTransportMode() { return mode; }
            public UUID getDepartureStoreId() { return departureStore; }
        };
    }

    @Test
    void storekeeper_link_is_404_when_flag_off_traveler_link_still_readable() {
        CompanyMemberEntity keeper = link(CompanyMemberRole.STOREKEEPER);
        assertThatThrownBy(() -> query(false).activity(companyId, keeper.getId(), 0, 50))
                .isInstanceOfSatisfying(YadonyBusinessException.class,
                        e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.NOT_FOUND));

        CompanyMemberEntity traveler = link(CompanyMemberRole.TRAVELER);
        UUID dep = UUID.randomUUID();
        when(members.findMemberActivity(eq(companyId), eq(memberId), any())).thenReturn(new PageImpl<>(
                List.of(row(TrackingEventType.DEPART, "Magasin de Paris", dep, TransportMode.PLANE),
                        row(TrackingEventType.TRANSIT, "Magasin de Paris", dep, TransportMode.PLANE)),
                PageRequest.of(0, 50), 2));
        var page = query(false).activity(companyId, traveler.getId(), 0, 50);
        // drapeau éteint : libellés et champs d'avant, aucun nom de magasin
        assertThat(page.content()).extracting("stepLabel").containsExactly("Colis remis au voyageur", "En transit");
        assertThat(page.content()).extracting("storeName").containsOnlyNulls();
    }

    @Test
    void link_of_another_company_is_404() {
        CompanyMemberEntity l = link(CompanyMemberRole.TRAVELER);
        assertThatThrownBy(() -> query(true).activity(UUID.randomUUID(), l.getId(), 0, 50))
                .isInstanceOfSatisfying(YadonyBusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo("company-member-not-found"));
    }

    @Test
    void labels_and_page_cap() {
        CompanyMemberEntity l = link(CompanyMemberRole.STOREKEEPER);
        UUID dep = UUID.randomUUID();
        when(members.findMemberActivity(eq(companyId), eq(memberId), any())).thenReturn(new PageImpl<>(List.of(
                row(TrackingEventType.DEPART, "Magasin de Paris", dep, TransportMode.PLANE),
                row(TrackingEventType.TRANSIT, "Magasin de Paris", dep, TransportMode.PLANE),
                row(TrackingEventType.STORE_ARRIVAL, "Magasin d'Abidjan", dep, TransportMode.PLANE),
                row(TrackingEventType.STORE_ARRIVAL, null, dep, TransportMode.PLANE),
                row(TrackingEventType.ARRIVEE, null, dep, TransportMode.PLANE),
                row(TrackingEventType.DEPART, null, null, TransportMode.BOAT),
                row(TrackingEventType.TRANSIT, null, null, TransportMode.BOAT)), PageRequest.of(0, 100), 7));

        var page = query(true).activity(companyId, l.getId(), -3, 1000);

        verify(members).findMemberActivity(companyId, memberId, PageRequest.of(0, 100));
        assertThat(page.content()).extracting("stepLabel").containsExactly(
                "Au magasin · Magasin de Paris", "En route", "Arrivé au magasin · Magasin d'Abidjan",
                "Arrivé au magasin", "Arrivée confirmée", "Dépôt à l'entrepôt", "En transit");
    }
}
