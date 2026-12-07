package com.yadony.api.tracking;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.PublicNameFormatter;
import com.yadony.api.company.port.BidsAtStore.BidAtStore;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.matching.reception.BidRecipientLinkEntity;
import com.yadony.api.matching.reception.BidRecipientLinkRepository;
import com.yadony.api.matching.reception.ReceptionLinkStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Colis Yadony du guichet : noms courts, destinataire masqué s'il a refusé, étapes TRANSIT et STORE_ARRIVAL. */
@DisplayName("Colis Yadony vus par le guichet d'un magasin")
class BidsAtStoreAdapterTest {

    private final BidRepository bids = mock(BidRepository.class);
    private final AnnouncementRepository announcements = mock(AnnouncementRepository.class);
    private final UserRepository users = mock(UserRepository.class);
    private final BidRecipientLinkRepository links = mock(BidRecipientLinkRepository.class);
    private final TrackingEventRepository events = mock(TrackingEventRepository.class);
    private final BidsAtStoreAdapter adapter = new BidsAtStoreAdapter(bids, announcements, users, links, events);

    private AnnouncementEntity trip;
    private BidEntity bid;
    private UserEntity sender;

    @BeforeEach
    void setUp() {
        trip = new AnnouncementEntity();
        ReflectionTestUtils.setField(trip, "id", UUID.randomUUID());
        trip.setTravelerId(UUID.randomUUID());
        trip.setDepartureCity("Paris");
        trip.setArrivalCity("Abidjan");
        trip.setDepartureStoreId(UUID.randomUUID());
        trip.setArrivalStoreId(UUID.randomUUID());
        sender = new UserEntity();
        ReflectionTestUtils.setField(sender, "id", UUID.randomUUID());
        sender.setFirstName("Aïssata");
        sender.setLastName("Koné");
        bid = new BidEntity();
        ReflectionTestUtils.setField(bid, "id", UUID.randomUUID());
        bid.setAnnouncementId(trip.getId());
        bid.setSenderId(sender.getId());
        bid.setRecipientName("Éloïse Traoré");
        bid.setStatus(BidStatus.HANDED_OVER);
        bid.setTrackingNumber("DON-77B1MN3P");
        when(bids.findById(bid.getId())).thenReturn(Optional.of(bid));
        when(bids.findByTrackingNumber("DON-77B1MN3P")).thenReturn(Optional.of(bid));
        when(announcements.findById(trip.getId())).thenReturn(Optional.of(trip));
        when(users.findById(sender.getId())).thenReturn(Optional.of(sender));
        when(links.findByBidId(bid.getId())).thenReturn(Optional.empty());
    }

    @Test
    @DisplayName("par identifiant et par numéro : colis, trajet, magasins, société, noms courts")
    void byIdAndByNumber() {
        when(events.existsByBidIdAndEventType(bid.getId(), TrackingEventType.TRANSIT)).thenReturn(true);

        for (Optional<BidAtStore> found : java.util.List.of(adapter.byId(bid.getId()),
                adapter.byTrackingNumber("DON-77B1MN3P"))) {
            assertThat(found).hasValueSatisfying(b -> {
                assertThat(b.bidId()).isEqualTo(bid.getId());
                assertThat(b.status()).isEqualTo("HANDED_OVER");
                assertThat(b.announcementId()).isEqualTo(trip.getId());
                assertThat(b.companyId()).isEqualTo(trip.getTravelerId());
                assertThat(b.departureStoreId()).isEqualTo(trip.getDepartureStoreId());
                assertThat(b.arrivalStoreId()).isEqualTo(trip.getArrivalStoreId());
                assertThat(b.routeLabel()).isEqualTo("Paris → Abidjan");
                assertThat(b.senderShortName()).isEqualTo("Aïssata K.");
                assertThat(b.recipientShortName()).isEqualTo("Éloïse T.");
                assertThat(b.departed()).isTrue();
                assertThat(b.receivedAtArrivalStore()).isFalse();
            });
        }
    }

    @Test
    @DisplayName("étape STORE_ARRIVAL enregistrée : reçu au magasin d'arrivée")
    void storeArrivalRecorded() {
        when(events.existsByBidIdAndEventType(bid.getId(), TrackingEventType.STORE_ARRIVAL)).thenReturn(true);

        assertThat(adapter.byId(bid.getId())).hasValueSatisfying(b -> {
            assertThat(b.receivedAtArrivalStore()).isTrue();
            assertThat(b.departed()).isFalse();
        });
    }

    @Test
    @DisplayName("destinataire qui a refusé le colis : jamais de nom ; en attente ou confirmé : nom court")
    void declinedRecipientIsHidden() {
        BidRecipientLinkEntity declined = new BidRecipientLinkEntity(bid.getId(), UUID.randomUUID());
        declined.respond(ReceptionLinkStatus.DECLINED, OffsetDateTime.now(ZoneOffset.UTC));
        when(links.findByBidId(bid.getId())).thenReturn(Optional.of(declined));
        assertThat(adapter.byId(bid.getId()).orElseThrow().recipientShortName()).isNull();

        BidRecipientLinkEntity confirmed = new BidRecipientLinkEntity(bid.getId(), UUID.randomUUID());
        confirmed.respond(ReceptionLinkStatus.CONFIRMED, OffsetDateTime.now(ZoneOffset.UTC));
        when(links.findByBidId(bid.getId())).thenReturn(Optional.of(confirmed));
        assertThat(adapter.byId(bid.getId()).orElseThrow().recipientShortName()).isEqualTo("Éloïse T.");
    }

    @Test
    @DisplayName("sans nom de destinataire ni expéditeur connu : destinataire nul, expéditeur « non précisé »")
    void missingNames() {
        bid.setRecipientName("  ");
        when(users.findById(sender.getId())).thenReturn(Optional.empty());

        BidAtStore b = adapter.byId(bid.getId()).orElseThrow();

        assertThat(b.recipientShortName()).isNull();
        assertThat(b.senderShortName()).isEqualTo(PublicNameFormatter.UNKNOWN);
    }

    @Test
    @DisplayName("inconnu, sans trajet, identifiant ou numéro nul : vide")
    void unknownIsEmpty() {
        assertThat(adapter.byId(UUID.randomUUID())).isEmpty();
        assertThat(adapter.byId(null)).isEmpty();
        assertThat(adapter.byTrackingNumber("DON-NOPE0000")).isEmpty();
        assertThat(adapter.byTrackingNumber(" ")).isEmpty();
        assertThat(adapter.byTrackingNumber(null)).isEmpty();
        when(announcements.findById(trip.getId())).thenReturn(Optional.empty());
        assertThat(adapter.byId(bid.getId())).isEmpty();
    }
}
