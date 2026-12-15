package com.yadony.api.shopping;

import com.yadony.api.common.AuditService;
import com.yadony.api.common.StorageService;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.matching.ParcelKind;
import com.yadony.api.matching.dto.ShoppingView;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Articles de la sélection servis avec la fiche : aux deux parties, à tout statut, dans une liste comme au détail (ils
 * ne portent aucune donnée personnelle), image en URL signée d'une heure ; rien pour un tiers.
 */
@DisplayName("Vue d'un colis achat en ligne : articles de la sélection")
class ShoppingViewServiceItemsTest {

    private static final String ROBE_URL = "https://www.zara.com/fr/fr/robe-midi-p02731.html";
    private static final String PULL_URL = "https://www.zara.com/fr/fr/pull-col-rond-p01234.html";

    private final ShoppingParcelRepository parcels = mock(ShoppingParcelRepository.class);
    private final ShoppingOrderRepository orders = mock(ShoppingOrderRepository.class);
    private final ShoppingParcelItemRepository items = mock(ShoppingParcelItemRepository.class);
    private final StorageService storage = mock(StorageService.class);
    private final AuditService audit = mock(AuditService.class);
    private final PlatformTransactionManager transactionManager = mock(PlatformTransactionManager.class);
    private final ShoppingViewService service = new ShoppingViewService(parcels, orders, items, storage, audit,
            transactionManager);

    private final UUID senderId = UUID.randomUUID();
    private final String robeKey = "bids/" + senderId + "/robe.jpg";
    private BidEntity bid;
    private ShoppingParcelEntity parcel;
    private ShoppingParcelItemEntity robe;

    @BeforeEach
    void setUp() {
        bid = new BidEntity();
        ReflectionTestUtils.setField(bid, "id", UUID.randomUUID());
        bid.setAnnouncementId(UUID.randomUUID());
        bid.setSenderId(senderId);
        bid.setStatus(BidStatus.PENDING);
        bid.setParcelKind(ParcelKind.SHOPPING);

        parcel = new ShoppingParcelEntity(bid.getId(), "Zara", LocalDate.now().plusDays(3));
        ReflectionTestUtils.setField(parcel, "id", UUID.randomUUID());
        when(parcels.findByBidId(bid.getId())).thenReturn(Optional.of(parcel));
        when(orders.findByBidIdOrderByCreatedAtAsc(bid.getId())).thenReturn(List.of());

        robe = new ShoppingParcelItemEntity(bid.getId(), 0, "Robe midi satinée", ROBE_URL);
        ReflectionTestUtils.setField(robe, "id", UUID.randomUUID());
        robe.setPriceAmount(new BigDecimal("39.95"));
        robe.setPriceCurrency("EUR");
        robe.setImageKey(robeKey);
        ShoppingParcelItemEntity pull = new ShoppingParcelItemEntity(bid.getId(), 1, "Pull col rond", PULL_URL);
        ReflectionTestUtils.setField(pull, "id", UUID.randomUUID());
        when(items.findByBidIdOrderByPositionAsc(bid.getId())).thenReturn(List.of(robe, pull));
        when(storage.generatePresignedUrl(anyString(), any(Duration.class)))
                .thenAnswer(call -> "https://r2.test/signed/" + call.getArgument(0));
    }

    @Test
    @DisplayName("demande en attente : l'expéditeur et le voyageur lisent les articles, image signée une heure")
    void itemsServedToBothPartiesWhilePending() {
        for (boolean[] caller : new boolean[][]{{true, false}, {false, true}}) {
            ShoppingView view = service.viewFor(bid, caller[0], caller[1], true).orElseThrow();

            assertThat(view.items()).hasSize(2);
            ShoppingView.ItemView first = view.items().get(0);
            assertThat(first.id()).isEqualTo(robe.getId());
            assertThat(first.position()).isZero();
            assertThat(first.name()).isEqualTo("Robe midi satinée");
            assertThat(first.priceAmount()).isEqualByComparingTo("39.95");
            assertThat(first.priceCurrency()).isEqualTo("EUR");
            assertThat(first.productUrl()).isEqualTo(ROBE_URL);
            assertThat(first.imageUrl()).isEqualTo("https://r2.test/signed/" + robeKey);
            ShoppingView.ItemView second = view.items().get(1);
            assertThat(second.position()).isEqualTo(1);
            assertThat(second.name()).isEqualTo("Pull col rond");
            assertThat(second.priceAmount()).isNull();
            assertThat(second.imageUrl()).as("sans image").isNull();
        }
        verify(storage, org.mockito.Mockito.times(2)).generatePresignedUrl(robeKey, Duration.ofHours(1));
    }

    @Test
    @DisplayName("quantité et précisions servies aux deux parties ; ligne sans précisions : quantité 1, précisions nulles")
    void itemViewCarriesQuantityAndOptions() {
        robe.setQuantity(3);
        robe.setOptions("M, bleu");

        for (boolean[] caller : new boolean[][]{{true, false}, {false, true}}) {
            ShoppingView view = service.viewFor(bid, caller[0], caller[1], false).orElseThrow();

            assertThat(view.items()).extracting(ShoppingView.ItemView::quantity).containsExactly(3, 1);
            assertThat(view.items()).extracting(ShoppingView.ItemView::options).containsExactly("M, bleu", null);
        }
    }

    @Test
    @DisplayName("vue d'article construite sans quantité ni précisions (7 arguments) : quantité 1, précisions nulles")
    void sevenArgumentItemViewDefaultsToOneAndNoOptions() {
        ShoppingView.ItemView view = new ShoppingView.ItemView(UUID.randomUUID(), 0, "Robe", null, null, ROBE_URL,
                null);

        assertThat(view.quantity()).isEqualTo(1);
        assertThat(view.options()).isNull();
    }

    @Test
    @DisplayName("tiers (ni expéditeur ni voyageur) : aucun article, rien de lu ni signé")
    void itemsHiddenFromThirdParty() {
        ShoppingView view = service.viewFor(bid, false, false, true).orElseThrow();

        assertThat(view.items()).isEmpty();
        verify(items, never()).findByBidIdOrderByPositionAsc(any());
        verifyNoInteractions(storage);
    }

    @Test
    @DisplayName("image purgée : l'article reste, sans URL d'image")
    void purgedImageHasNullUrl() {
        robe.setImagePurgedAt(LocalDateTime.now());

        ShoppingView view = service.viewFor(bid, false, true, true).orElseThrow();

        assertThat(view.items()).extracting(ShoppingView.ItemView::name)
                .containsExactly("Robe midi satinée", "Pull col rond");
        assertThat(view.items().get(0).imageUrl()).isNull();
        verify(storage, never()).generatePresignedUrl(eq(robeKey), any());
    }

    @Test
    @DisplayName("liste (colis accepté, lu par l'expéditeur) : articles présents, adresse absente, rien de révélé")
    void listViewCarriesItemsButNoAddress() {
        bid.setStatus(BidStatus.ACCEPTED);
        parcel.setConsentAt(LocalDateTime.now());
        parcel.setReceptionStreet("12 rue des Lilas");
        parcel.setReceptionCity("Paris");
        parcel.setReceptionRecipientName("Fatou Sylla");

        ShoppingView view = service.viewFor(bid, true, false, false).orElseThrow();

        assertThat(view.items()).hasSize(2);
        assertThat(view.receptionAddress()).isNull();
        verify(parcels, never()).markAddressRevealed(any(), any());
        verifyNoInteractions(audit);
    }
}
