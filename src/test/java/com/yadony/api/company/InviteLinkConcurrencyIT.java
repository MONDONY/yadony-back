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
 * Usage unique sous concurrence, sur une vraie base (Postgres embarqué, verrou {@code FOR UPDATE} réel, chaque
 * thread commite) : deux personnes acceptent le même lien au même instant, une seule gagne, l'autre reçoit 410.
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
        when(notifications.messagesFor(any())).thenReturn(
                new Messages(MessageSourceFactory.create(), AppLanguage.FR));
        UserEntity company = persistUser("co", true);
        UserEntity first = persistUser("awa", false);
        UserEntity second = persistUser("moussa", false);
        InviteLinkResponse link = service.create(company.getId(), CompanyMemberRole.TRAVELER, null);
        String token = link.url().substring(link.url().lastIndexOf('/') + 1);

        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        List<Future<Object>> results = new ArrayList<>();
        for (UserEntity who : List.of(first, second)) {
            Callable<Object> call = () -> {
                start.await();
                try {
                    service.accept(who.getId(), token);
                    return "OK";
                } catch (YadonyBusinessException e) {
                    return e;
                }
            };
            results.add(pool.submit(call));
        }
        start.countDown();
        List<Object> outcomes = new ArrayList<>();
        for (Future<Object> f : results) {
            outcomes.add(f.get(30, TimeUnit.SECONDS));
        }
        pool.shutdown();

        assertThat(outcomes).filteredOn("OK"::equals).hasSize(1);
        assertThat(outcomes).filteredOn(o -> o instanceof YadonyBusinessException).singleElement()
                .satisfies(o -> {
                    YadonyBusinessException e = (YadonyBusinessException) o;
                    assertThat(e.getStatus()).isEqualTo(HttpStatus.GONE);
                    assertThat(e.getErrorCode()).isEqualTo("invite-link-invalid");
                });
        assertThat(memberRepository.findAll()).filteredOn(l -> l.getCompanyId().equals(company.getId()))
                .singleElement().satisfies(l -> {
                    assertThat(l.getStatus()).isEqualTo(CompanyMemberStatus.PENDING_CONFIRMATION);
                    assertThat(l.getMemberId()).isEqualTo(linkRepository.findById(link.linkId()).orElseThrow()
                            .getUsedBy());
                });
    }
}
