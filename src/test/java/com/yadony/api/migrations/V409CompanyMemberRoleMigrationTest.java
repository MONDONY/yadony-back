package com.yadony.api.migrations;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.Statement;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** V409 : rôle et magasin sur company_members, statut PENDING_CONFIRMATION, index vivant par rôle. */
@DisplayName("V409 : rôle et magasin de l'équipe (company_members)")
class V409CompanyMemberRoleMigrationTest {

    private static EmbeddedPostgres postgres;
    private static DataSource dataSource;
    private static JdbcTemplate jdbc;
    private static final UUID COMPANY = UUID.randomUUID();
    private static final UUID MEMBER = UUID.randomUUID();
    private static final UUID LEGACY_LINK = UUID.randomUUID();
    private static final UUID STORE = UUID.randomUUID();

    @BeforeAll
    static void migrate() throws Exception {
        postgres = EmbeddedPostgres.builder().start();
        dataSource = postgres.getPostgresDatabase();
        try (Connection c = dataSource.getConnection(); Statement s = c.createStatement()) {
            s.execute("CREATE SCHEMA IF NOT EXISTS kyc_schema");
        }
        jdbc = new JdbcTemplate(dataSource);
        flywayUpTo("408").migrate();
        // Un lien écrit avant la migration, sans rôle ni magasin.
        user(COMPANY, "v409company");
        user(MEMBER, "v409member");
        jdbc.update("""
                INSERT INTO company_members (id, company_id, member_id, status, invited_at, created_at, updated_at)
                VALUES (?, ?, ?, 'ACCEPTED', now(), now(), now())
                """, LEGACY_LINK, COMPANY, MEMBER);
        flywayUpTo("409").migrate();
        jdbc.update("""
                INSERT INTO company_stores (id, company_id, name, address_label, city, country, lat, lng, timezone,
                    opening_hours, status, created_at, updated_at)
                VALUES (?, ?, 'n', 'a', 'c', 'FR', 1, 1, 'UTC', '{}'::jsonb, 'ACTIVE', now(), now())
                """, STORE, COMPANY);
    }

    @AfterAll
    static void stop() throws Exception {
        if (postgres != null) postgres.close();
    }

    private static Flyway flywayUpTo(String version) {
        return Flyway.configure().dataSource(dataSource).locations("classpath:db/migration")
                .schemas("public", "kyc_schema").target(version).load();
    }

    private static void user(UUID id, String username) {
        jdbc.update("INSERT INTO users (id, firebase_uid, username) VALUES (?, ?, ?)", id, "uid-" + id, username);
    }

    private static void link(UUID id, UUID company, UUID member, String status, String role, UUID storeId) {
        jdbc.update("""
                INSERT INTO company_members (id, company_id, member_id, status, role, store_id, invited_at,
                    created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, now(), now(), now())
                """, id, company, member, status, role, storeId);
    }

    @Test
    @DisplayName("existing_links_default_to_traveler : un lien d'avant la migration est voyageur, sans magasin")
    void existing_links_default_to_traveler() {
        assertThat(jdbc.queryForObject("SELECT role FROM company_members WHERE id = ?", String.class, LEGACY_LINK))
                .isEqualTo("TRAVELER");
        assertThat(jdbc.queryForObject("SELECT store_id FROM company_members WHERE id = ?", UUID.class, LEGACY_LINK))
                .isNull();
    }

    @Test
    @DisplayName("un magasinier porte un magasin, un voyageur n'en porte pas (CHECK dans les deux sens)")
    void role_and_store_go_together() {
        UUID member = UUID.randomUUID();
        user(member, "v409r" + member.toString().substring(0, 8));
        assertThatThrownBy(() -> link(UUID.randomUUID(), COMPANY, member, "INVITED", "STOREKEEPER", null))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> link(UUID.randomUUID(), COMPANY, member, "INVITED", "TRAVELER", STORE))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> link(UUID.randomUUID(), COMPANY, member, "INVITED", "ADMIN", null))
                .isInstanceOf(DataIntegrityViolationException.class);
        link(UUID.randomUUID(), COMPANY, member, "INVITED", "STOREKEEPER", STORE);
    }

    @Test
    @DisplayName("le statut PENDING_CONFIRMATION est autorisé, un statut inconnu non")
    void pending_confirmation_is_allowed() {
        UUID member = UUID.randomUUID();
        user(member, "v409p" + member.toString().substring(0, 8));
        link(UUID.randomUUID(), COMPANY, member, "PENDING_CONFIRMATION", "TRAVELER", null);
        assertThatThrownBy(() -> link(UUID.randomUUID(), COMPANY, UUID.randomUUID(), "UNKNOWN", "TRAVELER", null))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    @DisplayName("même personne : un lien voyageur ET un lien magasinier vivants, mais jamais deux du même rôle")
    void unique_live_link_per_role() {
        UUID member = UUID.randomUUID();
        user(member, "v409u" + member.toString().substring(0, 8));
        link(UUID.randomUUID(), COMPANY, member, "ACCEPTED", "TRAVELER", null);
        link(UUID.randomUUID(), COMPANY, member, "INVITED", "STOREKEEPER", STORE);
        assertThatThrownBy(() -> link(UUID.randomUUID(), COMPANY, member, "PENDING_CONFIRMATION", "TRAVELER", null))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> link(UUID.randomUUID(), COMPANY, member, "ACCEPTED", "STOREKEEPER", STORE))
                .isInstanceOf(DataIntegrityViolationException.class);
        // Un lien terminé ne bloque pas une nouvelle invitation du même rôle.
        link(UUID.randomUUID(), COMPANY, member, "REMOVED", "TRAVELER", null);
    }
}
