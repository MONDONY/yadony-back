package com.yadony.api.tracking;

import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.company.CompanyMemberEntity;
import com.yadony.api.company.CompanyMemberRepository;
import com.yadony.api.company.CompanyMemberRole;
import com.yadony.api.company.CompanyMemberStatus;
import com.yadony.api.company.CompanyProperties;
import com.yadony.api.company.StoreEntity;
import com.yadony.api.company.StoreRepository;
import com.yadony.api.company.StoreStatus;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.tracking.TrackingActorPolicy.ActorKind;
import com.yadony.api.tracking.TrackingActorPolicy.ReadAccess;
import com.yadony.api.tracking.TrackingActorPolicy.ScanActor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;

/**
 * Droits sur le suivi d'un colis, par côté (spec §5, points tranchés 4, 6, 8). Reprend tous les cas de l'ancien
 * {@code TrackingActorsTest} (créateur, porteur, inconnu, porteur = créateur), magasins éteints comme allumés.
 */
class TrackingActorPolicyTest {

    private final UUID creatorId = UUID.randomUUID();
    private final UUID carrierId = UUID.randomUUID();
    private final UUID otherCompanyId = UUID.randomUUID();

    private CompanyMemberRepository members;
    private StoreRepository stores;
    private final List<CompanyMemberEntity> links = new ArrayList<>();
    private final Map<UUID, StoreEntity> storesById = new HashMap<>();

    private StoreEntity departureStore;
    private StoreEntity arrivalStore;
    private StoreEntity otherStoreSameCompany;
    private StoreEntity otherCompanyStore;

    @BeforeEach
    void setUp() {
        members = mock(CompanyMemberRepository.class);
        stores = mock(StoreRepository.class);
        lenient().when(members.findByMemberIdAndRoleAndStatus(any(), eq(CompanyMemberRole.STOREKEEPER),
                eq(CompanyMemberStatus.ACCEPTED))).thenAnswer(inv -> links.stream()
                .filter(l -> l.getMemberId().equals(inv.getArgument(0)))
                .filter(l -> l.getRole() == CompanyMemberRole.STOREKEEPER)
                .filter(l -> l.getStatus() == CompanyMemberStatus.ACCEPTED).toList());
        lenient().when(stores.findAllById(anyCollection())).thenAnswer(inv -> {
            Collection<UUID> ids = inv.getArgument(0);
            return ids.stream().map(storesById::get).filter(java.util.Objects::nonNull).toList();
        });
        lenient().when(stores.findById(any())).thenAnswer(inv ->
                java.util.Optional.ofNullable(storesById.get(inv.<UUID>getArgument(0))));
        departureStore = store(creatorId, "Paris 18e");
        arrivalStore = store(creatorId, "Abidjan Cocody");
        otherStoreSameCompany = store(creatorId, "Lyon 3e");
        otherCompanyStore = store(otherCompanyId, "Bamako Centre");
    }

    // ── Aides ──────────────────────────────────────────────────────────────────

    private TrackingActorPolicy policy(boolean storesEnabled) {
        return new TrackingActorPolicy(members, stores, CompanyProperties.defaults(false, storesEnabled));
    }

    private StoreEntity store(UUID companyId, String name) {
        StoreEntity s = new StoreEntity(companyId, name, "1 rue X", "Paris", "FR", new BigDecimal("48.000000"),
                new BigDecimal("2.000000"), null, "Europe/Paris", "{}");
        ReflectionTestUtils.setField(s, "id", UUID.randomUUID());
        storesById.put(s.getId(), s);
        return s;
    }

    private UserEntity user(UUID id, KycStatus kyc) {
        UserEntity u = new UserEntity();
        ReflectionTestUtils.setField(u, "id", id);
        u.setKycStatus(kyc);
        return u;
    }

    private UserEntity user(UUID id) {
        return user(id, KycStatus.VERIFIED);
    }

    private AnnouncementEntity announcement(UUID carrier) {
        AnnouncementEntity a = new AnnouncementEntity();
        ReflectionTestUtils.setField(a, "id", UUID.randomUUID());
        a.setTravelerId(creatorId);
        ReflectionTestUtils.setField(a, "carrierId", carrier);
        return a;
    }

    private AnnouncementEntity tripWithStores() {
        AnnouncementEntity a = announcement(null);
        a.setDepartureStoreId(departureStore.getId());
        a.setArrivalStoreId(arrivalStore.getId());
        return a;
    }

    private UserEntity keeperOf(StoreEntity store, KycStatus kyc) {
        UserEntity keeper = user(UUID.randomUUID(), kyc);
        CompanyMemberEntity link = new CompanyMemberEntity(store.getCompanyId(), keeper.getId(),
                OffsetDateTime.now(), CompanyMemberRole.STOREKEEPER, store.getId());
        link.moveTo(CompanyMemberStatus.ACCEPTED, OffsetDateTime.now());
        links.add(link);
        return keeper;
    }

    private UserEntity keeperOf(StoreEntity store) {
        return keeperOf(store, KycStatus.VERIFIED);
    }

    /**
     * Droit de geste sans le contrôle du KYC (l'ancien {@code canScan}, supprimé faute d'appelant) : le geste passe, ou
     * n'est refusé que pour le KYC.
     */
    private static boolean canScan(TrackingActorPolicy p, AnnouncementEntity a, UserEntity user, TrackingSide side) {
        try {
            p.assertCanScan(a, user, side, "forbidden", "problem.not-bid-traveler");
            return true;
        } catch (YadonyBusinessException e) {
            return "carrier-kyc-required".equals(e.getErrorCode())
                    || TrackingActorPolicy.STOREKEEPER_KYC_REQUIRED.equals(e.getErrorCode());
        }
    }

    private static YadonyBusinessException denied(Runnable call) {
        Throwable thrown = catchThrowable(call::run);
        assertThat(thrown).isInstanceOf(YadonyBusinessException.class);
        return (YadonyBusinessException) thrown;
    }

    // ── Créateur, porteur, inconnu (cas repris de TrackingActorsTest) ─────────

    @Test
    void creator_scans_both_sides() {
        for (boolean flag : new boolean[]{false, true}) {
            TrackingActorPolicy p = policy(flag);
            for (AnnouncementEntity a : List.of(announcement(null), announcement(carrierId), tripWithStores())) {
                for (TrackingSide side : TrackingSide.values()) {
                    // le créateur n'a besoin d'aucun KYC, même porteur assigné
                    UserEntity creator = user(creatorId, KycStatus.NOT_STARTED);
                    assertThat(canScan(p, a, creator, side)).isTrue();
                    ScanActor actor = p.assertCanScan(a, creator, side, "forbidden", "problem.not-bid-traveler");
                    assertThat(actor.kind()).isEqualTo(ActorKind.CREATOR);
                    assertThat(actor.actorId()).isEqualTo(creatorId);
                }
            }
            // magasin du côté noté même pour le créateur ; aucun magasin = null
            assertThat(p.assertCanScan(tripWithStores(), user(creatorId), TrackingSide.DEPARTURE, "f", "k")
                    .storeIdOrNull()).isEqualTo(departureStore.getId());
            assertThat(p.assertCanScan(tripWithStores(), user(creatorId), TrackingSide.ARRIVAL, "f", "k")
                    .storeIdOrNull()).isEqualTo(arrivalStore.getId());
            assertThat(p.assertCanScan(announcement(null), user(creatorId), TrackingSide.ARRIVAL, "f", "k")
                    .storeIdOrNull()).isNull();
        }
    }

    @Test
    void carrier_scans_both_sides_kyc_required() {
        TrackingActorPolicy p = policy(true);
        AnnouncementEntity a = announcement(carrierId);
        for (TrackingSide side : TrackingSide.values()) {
            assertThat(canScan(p, a, user(carrierId), side)).isTrue();
            ScanActor actor = p.assertCanScan(a, user(carrierId), side, "forbidden", "problem.not-bid-traveler");
            assertThat(actor.kind()).isEqualTo(ActorKind.CARRIER);
            assertThat(actor.actorId()).isEqualTo(carrierId);
            assertThat(actor.storeIdOrNull()).isNull();

            YadonyBusinessException e = denied(() -> p.assertCanScan(a, user(carrierId, KycStatus.REJECTED), side,
                    "forbidden", "problem.not-bid-traveler"));
            assertThat(e.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(e.getErrorCode()).isEqualTo("carrier-kyc-required");
        }
        // porteur = créateur : il agit en créateur, sans KYC
        AnnouncementEntity self = announcement(creatorId);
        assertThat(p.assertCanScan(self, user(creatorId, KycStatus.NOT_STARTED), TrackingSide.ARRIVAL, "f", "k")
                .kind()).isEqualTo(ActorKind.CREATOR);
        // le porteur garde le magasin du côté dans la trace
        AnnouncementEntity withStores = tripWithStores();
        ReflectionTestUtils.setField(withStores, "carrierId", carrierId);
        assertThat(p.assertCanScan(withStores, user(carrierId), TrackingSide.ARRIVAL, "f", "k").storeIdOrNull())
                .isEqualTo(arrivalStore.getId());
    }

    @Test
    void stranger_cannot_scan_nor_read() {
        TrackingActorPolicy p = policy(true);
        UserEntity stranger = user(UUID.randomUUID());
        assertThat(canScan(p, announcement(carrierId), stranger, TrackingSide.DEPARTURE)).isFalse();
        assertThat(p.readAccess(announcement(null), stranger)).isEqualTo(ReadAccess.NONE);
        YadonyBusinessException e = denied(() -> p.assertCanScan(announcement(carrierId), stranger,
                TrackingSide.DEPARTURE, "not-bid-traveler", "problem.not-bid-traveler"));
        assertThat(e.getErrorCode()).isEqualTo("not-bid-traveler");
        assertThat(e.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    // ── Magasinier ────────────────────────────────────────────────────────────

    @Test
    void departure_storekeeper_scans_departure_only() {
        TrackingActorPolicy p = policy(true);
        AnnouncementEntity a = tripWithStores();
        UserEntity keeper = keeperOf(departureStore);

        assertThat(canScan(p, a, keeper, TrackingSide.DEPARTURE)).isTrue();
        ScanActor actor = p.assertCanScan(a, keeper, TrackingSide.DEPARTURE, "forbidden", "problem.not-bid-traveler");
        assertThat(actor).isEqualTo(new ScanActor(keeper.getId(), departureStore.getId(), ActorKind.STOREKEEPER));

        assertThat(canScan(p, a, keeper, TrackingSide.ARRIVAL)).isFalse();
        YadonyBusinessException e = denied(() -> p.assertCanScan(a, keeper, TrackingSide.ARRIVAL, "forbidden",
                "problem.not-bid-traveler"));
        assertThat(e.getErrorCode()).isEqualTo("wrong-store");
        assertThat(e.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(e.getProperties()).containsEntry("expectedStoreName", "Abidjan Cocody");
    }

    @Test
    void arrival_storekeeper_scans_arrival_only() {
        TrackingActorPolicy p = policy(true);
        AnnouncementEntity a = tripWithStores();
        UserEntity keeper = keeperOf(arrivalStore);

        ScanActor actor = p.assertCanScan(a, keeper, TrackingSide.ARRIVAL, "forbidden", "problem.not-bid-traveler");
        assertThat(actor).isEqualTo(new ScanActor(keeper.getId(), arrivalStore.getId(), ActorKind.STOREKEEPER));

        YadonyBusinessException e = denied(() -> p.assertCanScan(a, keeper, TrackingSide.DEPARTURE, "forbidden",
                "problem.not-bid-traveler"));
        assertThat(e.getErrorCode()).isEqualTo("wrong-store");
        assertThat(e.getProperties()).containsEntry("expectedStoreName", "Paris 18e");
    }

    @Test
    void storekeeper_of_other_store_same_company_is_wrong_store() {
        TrackingActorPolicy p = policy(true);
        UserEntity keeper = keeperOf(otherStoreSameCompany);
        for (TrackingSide side : TrackingSide.values()) {
            assertThat(canScan(p, tripWithStores(), keeper, side)).isFalse();
            YadonyBusinessException e = denied(() -> p.assertCanScan(tripWithStores(), keeper, side, "forbidden",
                    "problem.not-bid-traveler"));
            assertThat(e.getErrorCode()).isEqualTo("wrong-store");
            assertThat(e.getProperties()).containsKey("expectedStoreName");
            // jamais l'identifiant interne du magasin attendu
            assertThat(e.getProperties().values()).doesNotContain(departureStore.getId(), arrivalStore.getId(),
                    departureStore.getId().toString(), arrivalStore.getId().toString());
        }
        assertThat(p.readAccess(tripWithStores(), keeper)).isEqualTo(ReadAccess.NONE);
    }

    @Test
    void storekeeper_of_other_company_is_wrong_store() {
        TrackingActorPolicy p = policy(true);
        UserEntity keeper = keeperOf(otherCompanyStore);
        YadonyBusinessException e = denied(() -> p.assertCanScan(tripWithStores(), keeper, TrackingSide.DEPARTURE,
                "forbidden", "problem.not-bid-traveler"));
        assertThat(e.getErrorCode()).isEqualTo("wrong-store");
        assertThat(e.getProperties()).containsEntry("expectedStoreName", "Paris 18e");
        assertThat(p.readAccess(tripWithStores(), keeper)).isEqualTo(ReadAccess.NONE);
    }

    @Test
    void removed_storekeeper_loses_rights_immediately() {
        TrackingActorPolicy p = policy(true);
        AnnouncementEntity a = tripWithStores();
        UserEntity keeper = keeperOf(departureStore);
        assertThat(canScan(p, a, keeper, TrackingSide.DEPARTURE)).isTrue();

        links.get(0).moveTo(CompanyMemberStatus.REMOVED, OffsetDateTime.now());

        assertThat(canScan(p, a, keeper, TrackingSide.DEPARTURE)).isFalse();
        assertThat(p.readAccess(a, keeper)).isEqualTo(ReadAccess.NONE);
        YadonyBusinessException e = denied(() -> p.assertCanScan(a, keeper, TrackingSide.DEPARTURE, "forbidden",
                "problem.not-bid-traveler"));
        assertThat(e.getErrorCode()).isEqualTo("forbidden");

        // magasin archivé : plus aucun droit non plus
        UserEntity other = keeperOf(arrivalStore);
        ReflectionTestUtils.setField(arrivalStore, "status", StoreStatus.ARCHIVED);
        assertThat(canScan(p, a, other, TrackingSide.ARRIVAL)).isFalse();
    }

    @Test
    void pending_member_has_no_scan_rights() {
        // Lien accepté par un lien d'invitation, pas encore confirmé par la société (spec §3) : aucun droit.
        TrackingActorPolicy p = policy(true);
        AnnouncementEntity a = tripWithStores();
        UserEntity keeper = keeperOf(departureStore);
        links.get(links.size() - 1).moveTo(CompanyMemberStatus.PENDING_CONFIRMATION, OffsetDateTime.now());

        for (TrackingSide side : TrackingSide.values()) {
            assertThat(canScan(p, a, keeper, side)).isFalse();
            assertThat(denied(() -> p.assertCanScan(a, keeper, side, "forbidden", "problem.not-bid-traveler"))
                    .getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
        }
        assertThat(p.readAccess(a, keeper)).isEqualTo(ReadAccess.NONE);
    }

    @Test
    void storekeeper_without_verified_kyc_is_403() {
        TrackingActorPolicy p = policy(true);
        AnnouncementEntity a = tripWithStores();
        for (KycStatus kyc : new KycStatus[]{KycStatus.NOT_STARTED, KycStatus.PENDING, KycStatus.REJECTED, null}) {
            UserEntity keeper = keeperOf(departureStore, kyc);
            YadonyBusinessException e = denied(() -> p.assertCanScan(a, keeper, TrackingSide.DEPARTURE, "forbidden",
                    "problem.not-bid-traveler"));
            assertThat(e.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(e.getErrorCode()).isEqualTo("storekeeper-kyc-required");
        }
    }

    @Test
    void flag_off_storekeeper_has_no_rights() {
        TrackingActorPolicy p = policy(false);
        AnnouncementEntity a = tripWithStores();
        UserEntity keeper = keeperOf(departureStore);
        assertThat(canScan(p, a, keeper, TrackingSide.DEPARTURE)).isFalse();
        assertThat(p.readAccess(a, keeper)).isEqualTo(ReadAccess.NONE);
        YadonyBusinessException e = denied(() -> p.assertCanScan(a, keeper, TrackingSide.DEPARTURE, "forbidden",
                "problem.not-bid-traveler"));
        // ni wrong-store ni storekeeper-kyc-required : le magasinier n'existe pas drapeau éteint
        assertThat(e.getErrorCode()).isEqualTo("forbidden");
        UserEntity wrong = keeperOf(otherStoreSameCompany);
        assertThat(denied(() -> p.assertCanScan(a, wrong, TrackingSide.ARRIVAL, "forbidden", "problem.not-bid-traveler"))
                .getErrorCode()).isEqualTo("forbidden");
    }

    @Test
    void trip_without_stores_behaves_as_before() {
        TrackingActorPolicy p = policy(true);
        AnnouncementEntity a = announcement(carrierId);
        UserEntity keeper = keeperOf(departureStore);
        for (TrackingSide side : TrackingSide.values()) {
            assertThat(canScan(p, a, user(creatorId), side)).isTrue();
            assertThat(canScan(p, a, user(carrierId), side)).isTrue();
            assertThat(canScan(p, a, keeper, side)).isFalse();
            // aucun magasin attendu : refus ordinaire, pas wrong-store
            assertThat(denied(() -> p.assertCanScan(a, keeper, side, "forbidden", "problem.not-bid-traveler"))
                    .getErrorCode()).isEqualTo("forbidden");
            assertThat(p.assertCanScan(a, user(carrierId), side, "f", "k").storeIdOrNull()).isNull();
        }
        assertThat(p.readAccess(a, keeper)).isEqualTo(ReadAccess.NONE);
        // sans dépôt de magasins (construction manuelle) : mêmes droits qu'avant
        TrackingActorPolicy bare = TrackingActorPolicy.withoutStores();
        assertThat(canScan(bare, a, user(creatorId), TrackingSide.ARRIVAL)).isTrue();
        assertThat(canScan(bare, a, user(carrierId), TrackingSide.DEPARTURE)).isTrue();
        assertThat(canScan(bare, a, keeper, TrackingSide.DEPARTURE)).isFalse();
        assertThat(bare.readAccess(a, user(carrierId))).isEqualTo(ReadAccess.MASKED_CARRIER);
    }

    @Test
    void departure_store_rules_apply_only_with_flag_on_and_a_departure_store() {
        AnnouncementEntity withStore = tripWithStores();
        AnnouncementEntity plain = announcement(null);

        assertThat(policy(true).usesDepartureStore(withStore)).isTrue();
        assertThat(policy(true).departureStoreName(withStore)).isEqualTo("Paris 18e");
        assertThat(policy(true).usesDepartureStore(plain)).isFalse();
        assertThat(policy(true).departureStoreName(plain)).isNull();
        // drapeau éteint : règles d'avant, même si le trajet garde un magasin de départ
        assertThat(policy(false).usesDepartureStore(withStore)).isFalse();
        assertThat(policy(false).departureStoreName(withStore)).isNull();
        assertThat(TrackingActorPolicy.withoutStores().usesDepartureStore(withStore)).isFalse();
    }

    @Test
    void arrival_store_rules_apply_only_with_flag_on_and_an_arrival_store() {
        AnnouncementEntity withStore = tripWithStores();
        AnnouncementEntity departureOnly = announcement(null);
        departureOnly.setDepartureStoreId(departureStore.getId());

        assertThat(policy(true).usesArrivalStore(withStore)).isTrue();
        assertThat(policy(true).arrivalStoreName(withStore)).isEqualTo("Abidjan Cocody");
        assertThat(policy(true).usesArrivalStore(departureOnly)).isFalse();
        assertThat(policy(true).arrivalStoreName(departureOnly)).isNull();
        // drapeau éteint : « Je suis arrivé » retombe sur mark-arrived, libellés d'avant
        assertThat(policy(false).usesArrivalStore(withStore)).isFalse();
        assertThat(policy(false).arrivalStoreName(withStore)).isNull();
        assertThat(TrackingActorPolicy.withoutStores().usesArrivalStore(withStore)).isFalse();
        // passage 3 du côté de l'arrivée
        assertThat(TrackingSide.of(TrackingEventType.STORE_ARRIVAL)).isEqualTo(TrackingSide.ARRIVAL);
    }

    @Test
    void read_access_full_for_creator_masked_for_carrier_and_storekeeper_none_for_stranger() {
        TrackingActorPolicy p = policy(true);
        AnnouncementEntity a = tripWithStores();
        ReflectionTestUtils.setField(a, "carrierId", carrierId);
        assertThat(p.readAccess(a, user(creatorId))).isEqualTo(ReadAccess.FULL);
        assertThat(p.readAccess(a, user(carrierId))).isEqualTo(ReadAccess.MASKED_CARRIER);
        assertThat(p.readAccess(a, keeperOf(departureStore))).isEqualTo(ReadAccess.MASKED_DEPARTURE_STORE);
        assertThat(p.readAccess(a, keeperOf(arrivalStore))).isEqualTo(ReadAccess.MASKED_ARRIVAL_STORE);
        // ce que montre chaque lecture (décision de relecture, tour 1)
        assertThat(ReadAccess.FULL.masked()).isFalse();
        assertThat(ReadAccess.MASKED_CARRIER.masked()).isTrue();
        assertThat(ReadAccess.MASKED_CARRIER.showsSenderInitials()).isFalse();
        assertThat(ReadAccess.MASKED_CARRIER.showsRecipientInitials()).isFalse();
        assertThat(ReadAccess.MASKED_DEPARTURE_STORE.showsSenderInitials()).isTrue();
        assertThat(ReadAccess.MASKED_DEPARTURE_STORE.showsRecipientInitials()).isFalse();
        assertThat(ReadAccess.MASKED_ARRIVAL_STORE.showsSenderInitials()).isTrue();
        assertThat(ReadAccess.MASKED_ARRIVAL_STORE.showsRecipientInitials()).isTrue();
        // magasinier des deux magasins du trajet : la lecture la plus large, celle de l'arrivée
        UserEntity both = keeperOf(departureStore);
        CompanyMemberEntity second = new CompanyMemberEntity(creatorId, both.getId(), OffsetDateTime.now(),
                CompanyMemberRole.STOREKEEPER, arrivalStore.getId());
        second.moveTo(CompanyMemberStatus.ACCEPTED, OffsetDateTime.now());
        links.add(second);
        assertThat(p.readAccess(a, both)).isEqualTo(ReadAccess.MASKED_ARRIVAL_STORE);
        assertThat(p.readAccess(a, user(UUID.randomUUID()))).isEqualTo(ReadAccess.NONE);
        // porteur = créateur : lecture complète
        assertThat(p.readAccess(announcement(creatorId), user(creatorId))).isEqualTo(ReadAccess.FULL);
    }

    @Test
    void storekeeper_without_verified_kyc_has_no_read_access() {
        // Revue finale, point 6 : comme StoreParcelQuery, la lecture exige le KYC VERIFIED du magasinier.
        TrackingActorPolicy p = policy(true);
        AnnouncementEntity a = tripWithStores();
        for (KycStatus kyc : new KycStatus[]{KycStatus.PENDING, KycStatus.REJECTED, null}) {
            assertThat(p.readAccess(a, keeperOf(departureStore, kyc))).as("%s", kyc).isEqualTo(ReadAccess.NONE);
            assertThat(p.readAccess(a, keeperOf(arrivalStore, kyc))).as("%s", kyc).isEqualTo(ReadAccess.NONE);
            assertThat(p.storeReadScope(a, keeperOf(arrivalStore, kyc))).as("%s", kyc).isEmpty();
        }
        // porteur sans KYC : lecture inchangée (seul le geste exige le KYC)
        ReflectionTestUtils.setField(a, "carrierId", carrierId);
        assertThat(p.readAccess(a, user(carrierId, KycStatus.PENDING))).isEqualTo(ReadAccess.MASKED_CARRIER);
    }

    @Test
    void store_read_scope_is_own_store_for_storekeeper_and_null_for_others() {
        TrackingActorPolicy p = policy(true);
        AnnouncementEntity a = tripWithStores();
        ReflectionTestUtils.setField(a, "carrierId", carrierId);
        assertThat(p.storeReadScope(a, keeperOf(departureStore))).containsExactly(departureStore.getId());
        assertThat(p.storeReadScope(a, keeperOf(arrivalStore))).containsExactly(arrivalStore.getId());
        // créateur et porteur : aucune restriction
        assertThat(p.storeReadScope(a, user(creatorId))).isNull();
        assertThat(p.storeReadScope(a, user(carrierId))).isNull();
    }

    @Test
    void incoherent_link_company_and_store_is_refused() {
        // lien d'équipe avec la société A, mais store_id d'un magasin de la société B (le créateur du trajet)
        TrackingActorPolicy p = policy(true);
        AnnouncementEntity a = tripWithStores();
        UserEntity keeper = user(UUID.randomUUID());
        CompanyMemberEntity link = new CompanyMemberEntity(otherCompanyId, keeper.getId(), OffsetDateTime.now(),
                CompanyMemberRole.STOREKEEPER, departureStore.getId());
        link.moveTo(CompanyMemberStatus.ACCEPTED, OffsetDateTime.now());
        links.add(link);

        assertThat(canScan(p, a, keeper, TrackingSide.DEPARTURE)).isFalse();
        assertThat(p.readAccess(a, keeper)).isEqualTo(ReadAccess.NONE);
        YadonyBusinessException e = denied(() -> p.assertCanScan(a, keeper, TrackingSide.DEPARTURE, "forbidden",
                "problem.not-bid-traveler"));
        assertThat(e.getErrorCode()).isEqualTo("forbidden");

        // lien avec la société du trajet mais magasin d'une autre société : refusé aussi
        AnnouncementEntity foreignStoreTrip = announcement(null);
        foreignStoreTrip.setDepartureStoreId(otherCompanyStore.getId());
        UserEntity other = user(UUID.randomUUID());
        CompanyMemberEntity crossed = new CompanyMemberEntity(creatorId, other.getId(), OffsetDateTime.now(),
                CompanyMemberRole.STOREKEEPER, otherCompanyStore.getId());
        crossed.moveTo(CompanyMemberStatus.ACCEPTED, OffsetDateTime.now());
        links.add(crossed);
        assertThat(canScan(p, foreignStoreTrip, other, TrackingSide.DEPARTURE)).isFalse();
        assertThat(p.readAccess(foreignStoreTrip, other)).isEqualTo(ReadAccess.NONE);
        assertThat(denied(() -> p.assertCanScan(foreignStoreTrip, other, TrackingSide.DEPARTURE, "forbidden",
                "problem.not-bid-traveler")).getErrorCode()).isEqualTo("forbidden");
    }

    @Test
    void side_of_event_type() {
        assertThat(TrackingSide.of(TrackingEventType.DEPART)).isEqualTo(TrackingSide.DEPARTURE);
        assertThat(TrackingSide.of(TrackingEventType.TRANSIT)).isEqualTo(TrackingSide.DEPARTURE);
        assertThat(TrackingSide.of(TrackingEventType.ARRIVEE)).isEqualTo(TrackingSide.ARRIVAL);
        assertThat(TrackingSide.parse("ARRIVEE")).isEqualTo(TrackingSide.ARRIVAL);
        assertThat(TrackingSide.parse("TRANSIT")).isEqualTo(TrackingSide.DEPARTURE);
        assertThat(TrackingSide.parse(null)).isEqualTo(TrackingSide.DEPARTURE);
        assertThat(TrackingSide.parse("n'importe quoi")).isEqualTo(TrackingSide.DEPARTURE);
    }
}
