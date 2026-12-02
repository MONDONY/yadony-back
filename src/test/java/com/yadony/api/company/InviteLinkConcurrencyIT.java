package com.yadony.api.company;

import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.Role;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.auth.UserStatus;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.common.i18n.AppLanguage;
import com.yadony.api.common.i18n.MessageSourceFactory;
import com.yadony.api.common.i18n.Messages;
import com.yadony.api.company.dto.InviteLinkResponse;
import com.yadony.api.notifications.NotificationDispatcher;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * Usage unique sous concurrence, sur une vraie base (Postgres embarqué, verrou de ligne réel, chaque thread
 * commite). Déterministe, sans {@code sleep} de synchronisation : la première acceptation passe, puis garde sa
 * transaction ouverte (verrou tenu) ; on lance la seconde opération et on attend qu'elle soit bloquée sur un verrou
 * (preuve du chevauchement) avant de libérer la première.
 */
@SpringBootTest
@ActiveProfiles("e2e")
class InviteLinkConcurrencyIT {

    private static EmbeddedPostgres postgres;

    @BeforeAll
    static void startPostgres() throws Exception {
        postgres = EmbeddedPostgres.builder().start();
    }

    @AfterAll
    static void stopPostgres() throws Exception {
        if (postgres != null) {
            postgres.close();
        }
    }

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> postgres.getJdbcUrl("postgres", "postgres"));
        registry.add("spring.datasource.username", () -> "postgres");
        registry.add("spring.datasource.password", () -> "postgres");
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
        registry.add("spring.flyway.enabled", () -> true);
        registry.add("yadony.company.stores.enabled", () -> true);
    }

    @Autowired InviteLinkService service;
    @Autowired UserRepository userRepository;
    @Autowired CompanyMemberRepository memberRepository;
    @Autowired InviteLinkRepository linkRepository;
    @Autowired StoreRepository storeRepository;
    @Autowired org.springframework.transaction.PlatformTransactionManager transactionManager;
    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;
    /** Aucune notification réelle : seuls le verrou et l'usage unique sont testés ici. */
    @MockitoBean NotificationDispatcher notifications;

    private UserEntity persistUser(String prefix, boolean company) {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        UserEntity u = new UserEntity();
        u.setFirebaseUid("uid-" + prefix + "-" + suffix);
        u.setUsername(prefix + "_" + suffix);
        u.setFirstName("Awa");
        u.setLastName("Sow");
        u.setStatus(UserStatus.ACTIVE);
        u.setRoles(Set.of(Role.SENDER, Role.TRAVELER));
        u.setKycStatus(KycStatus.VERIFIED);
        if (company) {
            u.setGpPro(true);
            u.setTravelerStatus(com.yadony.api.travelerstatus.TravelerStatus.PROFESSIONAL);
            u.setBusinessName("Societe " + suffix);
            u.setBusinessCountry("SN");
        }
        return userRepository.saveAndFlush(u);
    }

    @Test
    void concurrent_accepts_only_one_wins() throws Exception {
        Fixture f = fixture(CompanyMemberRole.TRAVELER, null);
        UserEntity second = persistUser("moussa", false);

        Object loser = whileAcceptHoldsTheLock(f, () -> {
            try {
                service.accept(second.getId(), f.token());
                return "OK";
            } catch (YadonyBusinessException e) {
                return e;
            }
        });

        assertThat(loser).isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
            assertThat(e.getStatus()).isEqualTo(HttpStatus.GONE);
            assertThat(e.getErrorCode()).isEqualTo("invite-link-invalid");
        });
        assertThat(memberRepository.findAll()).filteredOn(l -> l.getCompanyId().equals(f.company().getId()))
                .singleElement().satisfies(l -> {
                    assertThat(l.getStatus()).isEqualTo(CompanyMemberStatus.PENDING_CONFIRMATION);
                    assertThat(l.getMemberId()).isEqualTo(f.winner().getId());
                });
        assertAcceptedOnly(f);
    }

    @Test
    void revoke_during_accept_keeps_the_acceptance() throws Exception {
        Fixture f = fixture(CompanyMemberRole.TRAVELER, null);

        whileAcceptHoldsTheLock(f, () -> {
            service.revoke(f.company().getId(), f.linkId());
            return "OK";
        });

        assertAcceptedOnly(f);
    }

    @Test
    void store_archived_during_accept_keeps_the_acceptance() throws Exception {
        UserEntity company = persistUser("co", true);
        StoreEntity store = storeRepository.saveAndFlush(new StoreEntity(company.getId(), "Paris 18e",
                "12 rue Marcadet", "Paris", "FR", new java.math.BigDecimal("48.891200"),
                new java.math.BigDecimal("2.345600"), null, "Europe/Paris", "{}"));
        Fixture f = fixture(company, CompanyMemberRole.STOREKEEPER, store.getId());

        whileAcceptHoldsTheLock(f, () -> {
            service.revokeLinksOfArchivedStore(company.getId(), store.getId());
            return "OK";
        });

        assertAcceptedOnly(f);
    }

    // ── Aides ──────────────────────────────────────────────────────────────────

    private record Fixture(UserEntity company, UserEntity winner, UUID linkId, String token) {}

    private Fixture fixture(CompanyMemberRole role, UUID storeId) {
        return fixture(persistUser("co", true), role, storeId);
    }

    private Fixture fixture(UserEntity company, CompanyMemberRole role, UUID storeId) {
        when(notifications.messagesFor(any())).thenReturn(
                new Messages(MessageSourceFactory.create(), AppLanguage.FR));
        UserEntity winner = persistUser("awa", false);
        InviteLinkResponse link = service.create(company.getId(), role, storeId);
        return new Fixture(company, winner, link.linkId(), link.url().substring(link.url().lastIndexOf('/') + 1));
    }

    /**
     * Le gagnant accepte dans une transaction qu'il garde ouverte ; {@code other} part alors dans un second thread.
     * On exige qu'il soit bloqué sur un verrou (pas fini) avant de libérer le gagnant : les deux se chevauchent
     * vraiment. Renvoie le résultat de {@code other}.
     */
    private Object whileAcceptHoldsTheLock(Fixture f, Callable<Object> other) throws Exception {
        CountDownLatch accepted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> first = pool.submit(() -> {
                TransactionTemplate tx = new TransactionTemplate(transactionManager);
                tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                tx.executeWithoutResult(status -> {
                    service.accept(f.winner().getId(), f.token());
                    accepted.countDown();
                    await(release);
                });
            });
            assertThat(accepted.await(60, TimeUnit.SECONDS)).isTrue();
            Future<Object> second = pool.submit(other);
            awaitBlockedOnLock(second);
            assertThat(second.isDone()).as("la seconde opération attend le verrou du lien").isFalse();
            release.countDown();
            first.get(60, TimeUnit.SECONDS);
            return second.get(60, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    /** Lien consommé par le gagnant, jamais révoqué, une seule acceptation et aucune révocation auditées. */
    private void assertAcceptedOnly(Fixture f) {
        InviteLinkEntity link = linkRepository.findById(f.linkId()).orElseThrow();
        assertThat(link.getUsedBy()).isEqualTo(f.winner().getId());
        assertThat(link.getUsedAt()).isNotNull();
        assertThat(link.getRevokedAt()).isNull();
        assertThat(auditCount(f.linkId(), "INVITE_LINK_ACCEPTED")).isEqualTo(1);
        assertThat(auditCount(f.linkId(), "INVITE_LINK_REVOKED")).isZero();
    }

    private int auditCount(UUID linkId, String action) {
        return jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE entity_id = ? AND action = ?",
                Integer.class, linkId, action);
    }

    private void awaitBlockedOnLock(Future<Object> second) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (System.nanoTime() < deadline) {
            if (second.isDone()) {
                return;
            }
            Integer waiting = jdbc.queryForObject(
                    "SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock' "
                            + "AND datname = current_database()", Integer.class);
            if (waiting != null && waiting >= 1) {
                return;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("La seconde opération n'a ni fini ni attendu un verrou");
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(120, TimeUnit.SECONDS)) {
                throw new IllegalStateException("verrou jamais libéré par le test");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
