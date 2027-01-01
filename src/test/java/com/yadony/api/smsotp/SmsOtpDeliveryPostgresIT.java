package com.yadony.api.smsotp;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * V453 sur PostgreSQL embarqué, toutes migrations Flyway et {@code ddl-auto=validate} : les colonnes
 * collent à l'entité, et l'avis de Meta n'écrase ni n'est écrasé par la validation du code.
 */
@SpringBootTest
@ActiveProfiles("e2e")
@DisplayName("Livraison des codes WhatsApp (V453, Postgres, validate)")
class SmsOtpDeliveryPostgresIT {

    private static EmbeddedPostgres postgres;

    @Autowired SmsOtpRepository repository;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactionManager;

    @BeforeAll
    static void startPostgres() throws Exception {
        postgres = EmbeddedPostgres.builder().start();
    }

    @AfterAll
    static void stopPostgres() throws Exception {
        if (postgres != null) postgres.close();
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
    }

    private SmsOtpEntity sentCode(String messageId) {
        SmsOtpEntity code = new SmsOtpEntity();
        code.setPhoneNumber("+2250700000001");
        code.setCodeHash("$2a$10$hash");
        code.setExpiresAt(LocalDateTime.now(ZoneOffset.UTC).plusMinutes(10));
        code.setChannel(CodeChannel.WHATSAPP);
        code.setProviderMessageId(messageId);
        return repository.saveAndFlush(code);
    }

    private int record(String messageId, CodeDeliveryStatus status, Integer errorCode) {
        return repository.recordDelivery(messageId, status, errorCode, status.replaceable());
    }

    private CodeDeliveryStatus statusOf(SmsOtpEntity code) {
        return repository.findById(code.getId()).orElseThrow().getDeliveryStatus();
    }

    @Test
    @DisplayName("avis dans l'ordre, en double puis en retard : l'état avance et ne recule pas")
    void statusOnlyMovesForward() {
        SmsOtpEntity code = sentCode("wamid.ordre");

        assertThat(repository.existsByProviderMessageId("wamid.ordre")).isTrue();
        assertThat(record("wamid.ordre", CodeDeliveryStatus.SENT, null)).isEqualTo(1);
        assertThat(record("wamid.ordre", CodeDeliveryStatus.READ, null)).isEqualTo(1);
        assertThat(record("wamid.ordre", CodeDeliveryStatus.DELIVERED, null)).isZero();
        assertThat(record("wamid.ordre", CodeDeliveryStatus.FAILED, 131026)).isZero();
        assertThat(statusOf(code)).isEqualTo(CodeDeliveryStatus.READ);
    }

    @Test
    @DisplayName("échec après envoi : état et code d'erreur gardés")
    void failureKeepsErrorCode() {
        SmsOtpEntity code = sentCode("wamid.echec");
        record("wamid.echec", CodeDeliveryStatus.SENT, null);
        record("wamid.echec", CodeDeliveryStatus.FAILED, 131026);

        assertThat(statusOf(code)).isEqualTo(CodeDeliveryStatus.FAILED);
        assertThat(repository.findById(code.getId()).orElseThrow().getDeliveryErrorCode()).isEqualTo(131026);
    }

    @Test
    @DisplayName("code validé après lecture d'un état périmé : l'avis arrivé entre-temps survit")
    void consumingTheCodeKeepsTheNotice() {
        SmsOtpEntity code = sentCode("wamid.course");

        new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
            SmsOtpEntity read = repository.findById(code.getId()).orElseThrow();
            CompletableFuture.runAsync(() -> record("wamid.course", CodeDeliveryStatus.DELIVERED, null)).join();
            read.setUsedAt(LocalDateTime.now(ZoneOffset.UTC));
        });

        assertThat(repository.findById(code.getId()).orElseThrow().getUsedAt()).isNotNull();
        assertThat(statusOf(code)).isEqualTo(CodeDeliveryStatus.DELIVERED);
    }

    @Test
    @DisplayName("ligne d'avant la migration : canal SMS")
    void existingRowsAreSms() {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO sms_otp_tokens (id, phone_number, code_hash, expires_at) VALUES (?, ?, ?, NOW())",
                id, "+33612345678", "$2a$10$hash");

        assertThat(repository.findById(id).orElseThrow().getChannel()).isEqualTo(CodeChannel.SMS);
    }
}
