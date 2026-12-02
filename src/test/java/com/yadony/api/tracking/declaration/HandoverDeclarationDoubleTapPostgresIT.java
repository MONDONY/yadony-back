package com.yadony.api.tracking.declaration;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * Double tap sur « J'ai remis mon colis » : deux {@code POST /tracking/{bidId}/declarations} {@code HANDED_OVER}
 * partent ensemble du même expéditeur, sur une vraie base (PostgreSQL embarqué, toutes migrations, chaque appel
 * commite). Le verrou du colis les sérialise : une seule déclaration ouverte, les deux appels répondent la même,
 * jamais une erreur 500 ni une violation de l'index unique.
 */
@SpringBootTest
@ActiveProfiles("e2e")
@AutoConfigureMockMvc
@DisplayName("Double tap sur la déclaration de remise : une seule déclaration ouverte (PostgreSQL)")
class HandoverDeclarationDoubleTapPostgresIT {

    private static final int ROUNDS = 6;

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
    static void configurePostgres(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> postgres.getJdbcUrl("postgres", "postgres"));
        registry.add("spring.datasource.username", () -> "postgres");
        registry.add("spring.datasource.password", () -> "postgres");
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
        registry.add("spring.flyway.enabled", () -> true);
        registry.add("yadony.handover-declarations.enabled", () -> true);
    }

    @Autowired MockMvc mockMvc;
    @Autowired JdbcTemplate jdbc;

    @Test
    @DisplayName("deux HANDED_OVER simultanés du même expéditeur : une déclaration ouverte, deux réponses 200 identiques")
    void twoConcurrentHandedOver_sameSender_exactlyOneOpenDeclaration() throws Exception {
        for (int round = 0; round < ROUNDS; round++) {
            Fixture f = seed();

            List<String> responses = race(f);

            assertThat(responses).as("manche %d : mêmes réponses", round).hasSize(2).doesNotContainNull();
            assertThat(responses.get(0)).as("manche %d : la même déclaration", round).isEqualTo(responses.get(1));
            assertThat(jdbc.queryForObject("SELECT count(*) FROM handover_declarations WHERE bid_id = ? "
                    + "AND stage = 'HANDOVER' AND status IN ('ASKED', 'PENDING', 'DENIED')", Integer.class, f.bid))
                    .as("manche %d : une seule déclaration ouverte", round).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM handover_declarations WHERE bid_id = ?",
                    Integer.class, f.bid)).as("manche %d : aucune autre ligne", round).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT status FROM handover_declarations WHERE bid_id = ?",
                    String.class, f.bid)).isEqualTo("PENDING");
        }
    }

    private record Fixture(UUID bid, String senderUid) {
    }

    /** Les deux appels partent ensemble ; renvoie l'identifiant de déclaration de chaque réponse (200 exigé). */
    private List<String> race(Fixture f) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CyclicBarrier start = new CyclicBarrier(2);
        try {
            Future<String> a = pool.submit(() -> tap(start, f));
            Future<String> b = pool.submit(() -> tap(start, f));
            return List.of(a.get(60, TimeUnit.SECONDS), b.get(60, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
    }

    private String tap(CyclicBarrier start, Fixture f) throws Exception {
        start.await(30, TimeUnit.SECONDS);
        var result = mockMvc.perform(post("/tracking/{bidId}/declarations", f.bid)
                        .with(authentication(new UsernamePasswordAuthenticationToken(f.senderUid, null,
                                List.of(new SimpleGrantedAuthority("ROLE_SENDER")))))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"action\":\"HANDED_OVER\"}"))
                .andReturn().getResponse();
        assertThat(result.getStatus()).as(result.getContentAsString()).isEqualTo(200);
        return com.fasterxml.jackson.databind.json.JsonMapper.builder().build()
                .readTree(result.getContentAsString()).get("id").asText();
    }

    private Fixture seed() {
        UUID traveler = user("t");
        UUID sender = user("s");
        UUID announcement = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO announcements (id, traveler_id, departure_city, arrival_city, departure_date,
                  available_kg, price_per_kg, transport_mode, total_kg,
                  pickup_address_label, pickup_lat, pickup_lng,
                  delivery_address_label, delivery_lat, delivery_lng, status, created_at, updated_at)
                VALUES (?, ?, 'Paris', 'Dakar', CURRENT_DATE + 10, 20.00, 8.00, 'PLANE', 20.00,
                  '12 rue de Paris', 48.8566, 2.3522, 'Plateau, Dakar', 14.69, -17.44, 'ACTIVE', now(), now())
                """, announcement, traveler);
        UUID bid = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO bids (id, announcement_id, sender_id, weight_kg, description,
                  recipient_name, recipient_phone, status, created_at, updated_at)
                VALUES (?, ?, ?, 5.00, 'Vetements', 'Aminata', '+221701234567', 'ACCEPTED', now(), now())
                """, bid, announcement, sender);
        return new Fixture(bid, uidOf(sender));
    }

    private UUID user(String prefix) {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO users (id, firebase_uid, username, status, kyc_status)
                VALUES (?, ?, ?, 'ACTIVE', 'VERIFIED')
                """, id, uidOf(id), (prefix + id.toString().replace("-", "")).substring(0, 20));
        return id;
    }

    private static String uidOf(UUID id) {
        return "uid-tap-" + id;
    }
}
