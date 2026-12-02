package com.yadony.api.matching;

import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.company.CompanyPolicy;
import com.yadony.api.company.CompanyProperties;
import com.yadony.api.company.StoreEntity;
import com.yadony.api.company.StoreRepository;
import com.yadony.api.company.StoreService;
import com.yadony.api.company.StoreStatus;
import com.yadony.api.company.StoreViews;
import com.yadony.api.company.dto.StoreView;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Magasins sur le trajet, au niveau unitaire : contrôle société + magasin ACTIVE de la société sous le verrou de la
 * ligne société ({@link StoreViews#claim}), copie de l'adresse et verrous de modification
 * ({@link TripStoreSelection}), drapeau éteint.
 */
class AnnouncementStoresTest {

    private final StoreRepository stores = mock(StoreRepository.class);
    private final UserRepository users = mock(UserRepository.class);
    private final CompanyPolicy policy = mock(CompanyPolicy.class);
    private final StoreService storeService = mock(StoreService.class);
    private final Clock clock = Clock.fixed(Instant.parse("2026-11-30T10:00:00Z"), ZoneOffset.UTC);

    private final UUID companyId = UUID.randomUUID();
    private final UUID plainId = UUID.randomUUID();
    private StoreEntity paris;
    private StoreEntity abidjan;
    private StoreViews views;

    private StoreEntity store(UUID owner, String name, String label, String lat, String lng) {
        StoreEntity s = new StoreEntity(owner, name, label, "Ville", "FR", new BigDecimal(lat), new BigDecimal(lng),
                "+33142000000", "Europe/Paris", "{}");
        ReflectionTestUtils.setField(s, "id", UUID.randomUUID());
        return s;
    }

    @BeforeEach
    void setUp() {
        paris = store(companyId, "Paris 18e", "12 rue Marcadet, 75018 Paris", "48.891200", "2.345600");
        abidjan = store(companyId, "Abidjan Plateau", "Avenue Chardy, Plateau", "5.320000", "-4.020000");
        when(policy.isCompany(companyId)).thenReturn(true);
        when(policy.isCompany(plainId)).thenReturn(false);
        for (StoreEntity s : new StoreEntity[] {paris, abidjan}) {
            when(stores.findByIdAndCompanyIdAndStatus(s.getId(), companyId, StoreStatus.ACTIVE)).thenReturn(Optional.of(s));
            when(stores.findById(s.getId())).thenReturn(Optional.of(s));
        }
        when(storeService.view(any(), any(), anyBoolean())).thenAnswer(inv -> {
            StoreEntity s = inv.getArgument(0);
            boolean withPhone = inv.getArgument(2);
            return new StoreView(s.getId(), s.getName(), s.getAddressLabel(), s.getCity(), s.getCountry(), s.getLat(),
                    s.getLng(), s.getTimezone(), null, true, null, withPhone ? s.getPhoneE164() : null);
        });
        views = new StoreViews(stores, users, policy, storeService, CompanyProperties.defaults(false, true), clock);
    }

    private static void assertBusiness(Runnable call, HttpStatus status, String code) {
        assertThatThrownBy(call::run).isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
            assertThat(e.getStatus()).isEqualTo(status);
            assertThat(e.getErrorCode()).isEqualTo(code);
        });
    }

    private AnnouncementEntity tripWithFreeAddresses() {
        AnnouncementEntity a = new AnnouncementEntity();
        ReflectionTestUtils.setField(a, "id", UUID.randomUUID());
        a.setTravelerId(companyId);
        a.setPickupAddressLabel("Gare de Lyon");
        a.setPickupLat(new BigDecimal("48.844000"));
        a.setPickupLng(new BigDecimal("2.374000"));
        a.setDeliveryAddressLabel("Cocody");
        a.setDeliveryLat(new BigDecimal("5.350000"));
        a.setDeliveryLng(new BigDecimal("-3.990000"));
        return a;
    }

    @Test
    void non_company_trip_with_store_is_403() {
        assertBusiness(() -> TripStoreSelection.forCreate(views, plainId, paris.getId(), null),
                HttpStatus.FORBIDDEN, "stores-company-only");
        verify(stores, never()).findByIdAndCompanyIdAndStatus(any(), any(), any());
    }

    @Test
    void store_of_other_company_is_404() {
        UUID otherCompany = UUID.randomUUID();
        when(policy.isCompany(otherCompany)).thenReturn(true);
        when(stores.findByIdAndCompanyIdAndStatus(paris.getId(), otherCompany, StoreStatus.ACTIVE))
                .thenReturn(Optional.empty());
        assertBusiness(() -> TripStoreSelection.forCreate(views, otherCompany, paris.getId(), null),
                HttpStatus.NOT_FOUND, "store-not-found");
    }

    @Test
    void archived_store_is_404() {
        when(stores.findByIdAndCompanyIdAndStatus(paris.getId(), companyId, StoreStatus.ACTIVE))
                .thenReturn(Optional.empty());
        assertBusiness(() -> TripStoreSelection.forCreate(views, companyId, null, paris.getId()),
                HttpStatus.NOT_FOUND, "store-not-found");
    }

    @Test
    void claim_locks_the_company_row_before_reading_the_store() {
        // Même verrou que StoreService#archive : un archivage simultané attend la fin de la création du trajet.
        views.claim(companyId, paris.getId());
        InOrder order = inOrder(users, stores);
        order.verify(users).lockForUpdate(companyId);
        order.verify(stores).findByIdAndCompanyIdAndStatus(paris.getId(), companyId, StoreStatus.ACTIVE);
    }

    @Test
    void departure_store_copies_address_and_coords() {
        AnnouncementEntity a = tripWithFreeAddresses();
        TripStoreSelection.Plan plan = TripStoreSelection.forCreate(views, companyId, paris.getId(), abidjan.getId());
        plan.applyTo(a);

        assertThat(a.getDepartureStoreId()).isEqualTo(paris.getId());
        assertThat(a.getPickupAddressLabel()).isEqualTo("12 rue Marcadet, 75018 Paris");
        assertThat(a.getPickupLat()).isEqualByComparingTo("48.891200");
        assertThat(a.getPickupLng()).isEqualByComparingTo("2.345600");
        assertThat(a.getArrivalStoreId()).isEqualTo(abidjan.getId());
        assertThat(a.getDeliveryAddressLabel()).isEqualTo("Avenue Chardy, Plateau");
        assertThat(a.getDeliveryLat()).isEqualByComparingTo("5.320000");
        assertThat(plan.changed()).isTrue();
    }

    @Test
    void arrival_only_keeps_free_pickup_address() {
        AnnouncementEntity a = tripWithFreeAddresses();
        TripStoreSelection.forCreate(views, companyId, null, abidjan.getId()).applyTo(a);

        assertThat(a.getDepartureStoreId()).isNull();
        assertThat(a.getPickupAddressLabel()).isEqualTo("Gare de Lyon");
        assertThat(a.getPickupLat()).isEqualByComparingTo("48.844000");
        assertThat(a.getArrivalStoreId()).isEqualTo(abidjan.getId());
        assertThat(a.getDeliveryAddressLabel()).isEqualTo("Avenue Chardy, Plateau");
    }

    @Test
    void no_store_plan_is_unchanged_and_does_not_lock() {
        AnnouncementEntity a = tripWithFreeAddresses();
        TripStoreSelection.Plan plan = TripStoreSelection.forCreate(views, plainId, null, null);
        plan.applyTo(a);
        assertThat(plan.changed()).isFalse();
        assertThat(a.getPickupAddressLabel()).isEqualTo("Gare de Lyon");
        verify(users, never()).lockForUpdate(any());
    }

    @Test
    void later_store_address_change_does_not_change_trip_address() {
        AnnouncementEntity a = tripWithFreeAddresses();
        TripStoreSelection.forCreate(views, companyId, paris.getId(), null).applyTo(a);
        paris.edit("Paris 18e", "1 boulevard Barbès", "Paris", "FR", new BigDecimal("48.880000"),
                new BigDecimal("2.350000"), null, "Europe/Paris", "{}");

        // Même magasin à la modification : l'adresse copiée reste figée, le magasin n'est pas réclamé à nouveau.
        TripStoreSelection.Plan plan = TripStoreSelection.forUpdate(views, a, paris.getId(), false, null, false,
                () -> 0, () -> 0);
        a.setPickupAddressLabel("adresse envoyée par le client");
        plan.applyTo(a);

        assertThat(a.getPickupAddressLabel()).isEqualTo("12 rue Marcadet, 75018 Paris");
        assertThat(a.getPickupLat()).isEqualByComparingTo("48.891200");
        assertThat(plan.changed()).isFalse();
    }

    @Test
    void change_departure_store_after_depart_is_409() {
        AnnouncementEntity a = tripWithFreeAddresses();
        TripStoreSelection.forCreate(views, companyId, paris.getId(), null).applyTo(a);

        assertBusiness(() -> TripStoreSelection.forUpdate(views, a, null, true, null, false, () -> 1, () -> 0),
                HttpStatus.CONFLICT, "departure-store-locked");
        assertBusiness(() -> TripStoreSelection.forUpdate(views, a, abidjan.getId(), false, null, false,
                () -> 1, () -> 0),
                HttpStatus.CONFLICT, "departure-store-locked");
        // Rien ne change d'un côté verrouillé : accepté.
        assertThat(TripStoreSelection.forUpdate(views, a, paris.getId(), false, null, false,
                () -> 1, () -> 0).changed()).isFalse();
    }

    @Test
    void change_arrival_store_after_arrival_or_delivery_is_409() {
        AnnouncementEntity a = tripWithFreeAddresses();
        TripStoreSelection.forCreate(views, companyId, null, abidjan.getId()).applyTo(a);

        assertBusiness(() -> TripStoreSelection.forUpdate(views, a, null, false, paris.getId(), false,
                () -> 0, () -> 1),
                HttpStatus.CONFLICT, "arrival-store-locked");
        // Le départ reste modifiable tant qu'aucun colis n'est remis.
        TripStoreSelection.Plan plan = TripStoreSelection.forUpdate(views, a, paris.getId(), false, abidjan.getId(), false,
                () -> 0, () -> 1);
        assertThat(plan.changed()).isTrue();
    }

    @Test
    void update_without_store_fields_keeps_stores() {
        AnnouncementEntity a = tripWithFreeAddresses();
        TripStoreSelection.forCreate(views, companyId, paris.getId(), abidjan.getId()).applyTo(a);
        org.mockito.Mockito.clearInvocations(users, stores);

        // Ancienne app : PUT complet sans champ magasin. Absent = inchangé, aucun verrou de modification consulté.
        java.util.concurrent.atomic.AtomicInteger lockReads = new java.util.concurrent.atomic.AtomicInteger();
        TripStoreSelection.Plan plan = TripStoreSelection.forUpdate(views, a, null, false, null, false,
                () -> { lockReads.incrementAndGet(); return 1; }, () -> { lockReads.incrementAndGet(); return 1; });
        a.setPickupAddressLabel("adresse renvoyée par l'ancienne app");
        plan.applyTo(a);

        assertThat(plan.changed()).isFalse();
        assertThat(lockReads).hasValue(0);
        assertThat(a.getDepartureStoreId()).isEqualTo(paris.getId());
        assertThat(a.getArrivalStoreId()).isEqualTo(abidjan.getId());
        assertThat(a.getPickupAddressLabel()).isEqualTo("12 rue Marcadet, 75018 Paris");
        verify(users, never()).lockForUpdate(any());
    }

    @Test
    void update_without_store_fields_after_depart_is_not_409() {
        AnnouncementEntity a = tripWithFreeAddresses();
        TripStoreSelection.forCreate(views, companyId, paris.getId(), abidjan.getId()).applyTo(a);
        assertThat(TripStoreSelection.forUpdate(views, a, null, false, null, false, () -> 1, () -> 1).changed())
                .isFalse();
    }

    @Test
    void remove_departure_store_explicitly() {
        AnnouncementEntity a = tripWithFreeAddresses();
        TripStoreSelection.forCreate(views, companyId, paris.getId(), abidjan.getId()).applyTo(a);

        TripStoreSelection.Plan plan = TripStoreSelection.forUpdate(views, a, null, true, null, false,
                () -> 0, () -> 0);
        a.setPickupAddressLabel("Gare de Lyon");
        plan.applyTo(a);

        assertThat(plan.changed()).isTrue();
        assertThat(a.getDepartureStoreId()).isNull();
        assertThat(a.getPickupAddressLabel()).isEqualTo("Gare de Lyon");
        assertThat(a.getArrivalStoreId()).isEqualTo(abidjan.getId());
    }

    @Test
    void remove_and_id_together_is_422() {
        AnnouncementEntity a = tripWithFreeAddresses();
        TripStoreSelection.forCreate(views, companyId, paris.getId(), null).applyTo(a);
        assertBusiness(() -> TripStoreSelection.forUpdate(views, a, abidjan.getId(), true, null, false,
                () -> 0, () -> 0), HttpStatus.UNPROCESSABLE_ENTITY, "store-selection-conflict");
        assertBusiness(() -> TripStoreSelection.forUpdate(views, a, null, false, paris.getId(), true,
                () -> 0, () -> 0), HttpStatus.UNPROCESSABLE_ENTITY, "store-selection-conflict");
    }

    @Test
    void flag_off_hides_store_fields_and_rejects_store_ids_silently() {
        StoreViews off = new StoreViews(stores, users, policy, storeService, CompanyProperties.defaults(false, false),
                clock);
        AnnouncementEntity a = tripWithFreeAddresses();
        // Même un compte qui n'est pas une société n'a pas d'erreur : les identifiants sont ignorés.
        TripStoreSelection.Plan plan = TripStoreSelection.forCreate(off, plainId, paris.getId(), abidjan.getId());
        plan.applyTo(a);

        assertThat(plan.changed()).isFalse();
        assertThat(a.getDepartureStoreId()).isNull();
        assertThat(a.getArrivalStoreId()).isNull();
        assertThat(a.getPickupAddressLabel()).isEqualTo("Gare de Lyon");
        assertThat(off.view(paris.getId(), true)).isNull();
        assertThat(off.forProfile(companyId)).isEmpty();
        verify(users, never()).lockForUpdate(any());
        verify(stores, never()).findByIdAndCompanyIdAndStatus(any(), any(), any());
    }

    @Test
    void view_without_phone_unless_asked() {
        assertThat(views.view(paris.getId(), false).phoneE164()).isNull();
        assertThat(views.view(paris.getId(), true).phoneE164()).isEqualTo("+33142000000");
        assertThat(views.view(null, true)).isNull();
        verify(storeService).view(eq(paris), eq(clock.instant()), eq(false));
    }

    @Test
    void public_profile_lists_active_stores_without_phone_and_is_empty_for_a_non_company() {
        when(stores.findByCompanyIdAndStatusOrderByNameAsc(companyId, StoreStatus.ACTIVE))
                .thenReturn(java.util.List.of(abidjan, paris));
        assertThat(views.forProfile(companyId)).extracting(com.yadony.api.company.dto.PublicStoreView::name)
                .containsExactly("Abidjan Plateau", "Paris 18e");
        assertThat(views.forProfile(plainId)).isEmpty();
        verify(storeService, never()).view(any(), any(), eq(true));
    }
}
