package com.yadony.api.matching;

import com.yadony.api.common.PersonNameSearch;
import com.yadony.api.requests.repository.PackageRequestAuthorSearchReadModel;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import javax.sql.DataSource;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Requêtes de la recherche par nom (voyageurs et auteurs de demandes d'envoi) sur un vrai PostgreSQL migré par
 * Flyway : correspondance des noms, comptes retenus, exclusions et classement.
 */
@DisplayName("Recherche par nom - requêtes SQL (PostgreSQL)")
class PersonNameSearchPostgresIT {

    private static EmbeddedPostgres postgres;
    private static JdbcTemplate jdbc;
    private static TravelerSearchReadModel travelers;
    private static PackageRequestAuthorSearchReadModel authors;

    private static final LocalDate TODAY = LocalDate.of(2026, 12, 10);
    private static final LocalDateTime NOW = TODAY.atTime(12, 0);

    @BeforeAll
    static void migrate() throws Exception {
        postgres = EmbeddedPostgres.builder().start();
        DataSource dataSource = postgres.getPostgresDatabase();
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("CREATE SCHEMA IF NOT EXISTS kyc_schema");
        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration")
                .schemas("public", "kyc_schema").load().migrate();
        NamedParameterJdbcTemplate named = new NamedParameterJdbcTemplate(dataSource);
        travelers = new TravelerSearchReadModel(named);
        authors = new PackageRequestAuthorSearchReadModel(named);
    }

    @AfterAll
    static void stop() throws Exception {
        if (postgres != null) postgres.close();
    }

    @BeforeEach
    void clean() {
        jdbc.update("DELETE FROM announcements");
        jdbc.update("DELETE FROM package_requests");
        jdbc.update("DELETE FROM users WHERE firebase_uid LIKE 'ts-%'");
    }

    // ─── Correspondance des noms (commune aux deux recherches) ───────────────────

    @Test
    @DisplayName("prénom, nom, prénom et nom, identifiant : préfixe insensible à la casse et aux accents")
    void matchesFirstLastAndUsername_caseAndAccentInsensitive() {
        UUID aissatou = traveler("Aïssatou", "Ndiaye", "aissa_n");
        UUID other = traveler("Moussa", "Sow", "msow");

        assertThat(findTravelers("aissatou")).containsExactly(aissatou);
        assertThat(findTravelers("AÏSSA")).containsExactly(aissatou);
        assertThat(findTravelers("ndia")).containsExactly(aissatou);
        assertThat(findTravelers("msow")).containsExactly(other);
        assertThat(findTravelers("aissatou ndi")).containsExactly(aissatou);
    }

    @Test
    @DisplayName("préfixe de mot : après un espace, un tiret ou une apostrophe ; jamais au milieu d'un mot")
    void matchesWordPrefixes() {
        UUID marie = traveler("Marie-Claire", "Mendy", "mcm");
        UUID diaye = traveler("Awa", "N'Diaye", "awa_nd");
        UUID bamba = traveler("Cheikh Ahmadou", "Bamba", "cab");

        assertThat(findTravelers("claire")).containsExactly(marie);
        assertThat(findTravelers("diaye")).containsExactly(diaye);
        assertThat(findTravelers("ahmad")).containsExactly(bamba);
        assertThat(findTravelers("laire")).isEmpty();
    }

    @Test
    @DisplayName("l'identifiant se compare par préfixe seulement ; _ et % de la saisie ne sont pas des jokers")
    void usernamePrefixOnly_andLikeWildcardsEscaped() {
        UUID koro = traveler(null, null, "koro_dk");
        traveler(null, null, "koroxdk");

        assertThat(findTravelers("@koro_")).containsExactly(koro);
        assertThat(findTravelers("ro_d")).isEmpty();
        assertThat(findTravelers("%%")).isEmpty();
    }

    @Test
    @DisplayName("raison sociale d'un professionnel et société d'un compte PRO ; jamais une société non publique")
    void businessNames_onlyWhenPublic() {
        UUID pro = traveler("Ibou", "Fall", "ibouf");
        jdbc.update("UPDATE users SET traveler_status = 'PROFESSIONAL', business_name = 'Téranga Express',"
                + " business_country = 'SN' WHERE id = ?", pro);
        UUID proAccount = traveler("Fatou", "Ba", "fba");
        jdbc.update("UPDATE users SET is_pro_account = TRUE, pro_company_name = 'Sahel Fret' WHERE id = ?", proAccount);
        UUID individual = traveler("Ali", "Kane", "alik");
        jdbc.update("UPDATE users SET traveler_status = 'INDIVIDUAL', pro_company_name = 'Sahel Cachée' WHERE id = ?",
                individual);

        assertThat(findTravelers("teranga")).containsExactly(pro);
        assertThat(findTravelers("express")).containsExactly(pro);
        assertThat(findTravelers("sahel")).containsExactly(proAccount);
        assertThat(findTravelers("fret")).containsExactly(proAccount);
        assertThat(findTravelers("cachee")).isEmpty();
    }

    @Test
    @DisplayName("jamais un compte supprimé, suspendu, banni ou en cours de suppression")
    void inactiveAccountsExcluded() {
        UUID deleted = traveler("Lamine", "Un", "lamine1");
        jdbc.update("UPDATE users SET deleted_at = now() WHERE id = ?", deleted);
        for (String status : List.of("SUSPENDED", "BANNED", "PENDING_DELETION")) {
            UUID id = traveler("Lamine", status, "lamine_" + status.toLowerCase().substring(0, 4));
            jdbc.update("UPDATE users SET status = ? WHERE id = ?", status, id);
        }
        UUID active = traveler("Lamine", "Actif", "lamine_ok");

        assertThat(findTravelers("lamine")).containsExactly(active);
    }

    @Test
    @DisplayName("jamais l'appelant ni les comptes exclus (blocages)")
    void viewerAndExcludedIdsNeverListed() {
        UUID viewer = traveler("Binta", "Moi", "binta_moi");
        UUID blocked = traveler("Binta", "Bloquée", "binta_bl");
        UUID visible = traveler("Binta", "Visible", "binta_vi");

        assertThat(travelers.findTravelers("binta", viewer, Set.of(blocked), TODAY, NOW, 8))
                .extracting(TravelerSearchReadModel.Candidate::travelerId).containsExactly(visible);
    }

    @Test
    @DisplayName("préfixe d'un nom avant un mot au milieu, puis le plus de trajets ouverts, 8 au plus")
    void ranking_prefixFirst_thenOpenTrips_thenLimit() {
        UUID inside = traveler("Jean Seck", "Faye", "jsf");
        UUID oneTrip = traveler("Seckou", "Diatta", "sd1");
        UUID threeTrips = user("Seckou", "Mané", "sm3", false);
        trip(threeTrips, TODAY.plusDays(1), "ACTIVE");
        trip(threeTrips, TODAY.plusDays(5), "ACTIVE");
        trip(threeTrips, TODAY.plusDays(9), "ACTIVE");

        assertThat(findTravelers("seck")).containsExactly(threeTrips, oneTrip, inside);
        assertThat(travelers.findTravelers("seck", null, Set.of(), TODAY, NOW, 8))
                .extracting(TravelerSearchReadModel.Candidate::openTripCount).containsExactly(3, 1, 1);

        for (int i = 0; i < 9; i++) {
            traveler("Zeyna" + i, "Test", "zeyna" + i);
        }
        assertThat(travelers.findTravelers("zeyna", null, Set.of(), TODAY, NOW, 8)).hasSize(8);
    }

    // ─── Voyageurs : seulement ceux qui ont un trajet ouvert ─────────────────────

    @Nested
    @DisplayName("voyageurs retenus")
    class TravelersWithOpenTrip {

        @Test
        @DisplayName("un utilisateur sans trajet n'apparaît pas")
        void userWithoutTrip() {
            user("Samba", "Diop", "samba_sans", false);
            assertThat(findTravelers("samba")).isEmpty();
        }

        @Test
        @DisplayName("un GP Pro sans trajet n'apparaît pas")
        void gpProWithoutTrip() {
            user("Samba", "Pro", "samba_pro", true);
            assertThat(findTravelers("samba")).isEmpty();
        }

        @Test
        @DisplayName("un trajet brouillon, complet, annulé, terminé, en cours ou retiré ne compte pas")
        void nonActiveStatuses() {
            UUID id = user("Oumar", "Sy", "oumar", false);
            for (String status : List.of("DRAFT", "FULL", "CANCELLED", "COMPLETED", "IN_PROGRESS", "REMOVED_BY_ADMIN")) {
                trip(id, TODAY.plusDays(2), status);
            }
            assertThat(findTravelers("oumar")).isEmpty();
        }

        @Test
        @DisplayName("un trajet caché ne compte pas")
        void hiddenTrip() {
            UUID id = user("Oumar", "Sy", "oumar", false);
            UUID trip = trip(id, TODAY.plusDays(2), "ACTIVE");
            jdbc.update("UPDATE announcements SET hidden = TRUE WHERE id = ?", trip);
            assertThat(findTravelers("oumar")).isEmpty();
        }

        @Test
        @DisplayName("un trajet passé ne compte pas, celui du jour compte")
        void pastTrip() {
            UUID id = user("Oumar", "Sy", "oumar", false);
            trip(id, TODAY.minusDays(1), "ACTIVE");
            assertThat(findTravelers("oumar")).isEmpty();
            trip(id, TODAY, "ACTIVE");
            assertThat(findTravelers("oumar")).containsExactly(id);
        }

        @Test
        @DisplayName("un trajet supprimé ou dont la remise des colis est close ne compte pas")
        void deletedOrHandoverClosed() {
            UUID id = user("Oumar", "Sy", "oumar", false);
            UUID deleted = trip(id, TODAY.plusDays(2), "ACTIVE");
            jdbc.update("UPDATE announcements SET deleted_at = now() WHERE id = ?", deleted);
            UUID closed = trip(id, TODAY.plusDays(2), "ACTIVE");
            jdbc.update("UPDATE announcements SET handover_deadline = ? WHERE id = ?", NOW.minusMinutes(1), closed);
            assertThat(findTravelers("oumar")).isEmpty();

            jdbc.update("UPDATE announcements SET handover_deadline = ? WHERE id = ?", NOW.plusHours(1), closed);
            assertThat(findTravelers("oumar")).containsExactly(id);
        }

        @Test
        @DisplayName("un trajet né d'une demande ne compte que s'il publie un surplus disponible")
        void linkedTripCountsOnlyWithOpenSurplus() {
            UUID id = user("Oumar", "Sy", "oumar", false);
            UUID linked = trip(id, TODAY.plusDays(2), "ACTIVE");
            UUID sourceRequest = request(user("Awa", "Source", "awa_source", false), "ACCEPTED");
            jdbc.update("UPDATE announcements SET linked_package_request_id = ? WHERE id = ?", sourceRequest, linked);
            assertThat(findTravelers("oumar")).isEmpty();

            jdbc.update("UPDATE announcements SET surplus_published = TRUE WHERE id = ?", linked);
            assertThat(findTravelers("oumar")).containsExactly(id);
        }
    }

    // ─── Auteurs : seulement ceux qui ont une demande en ligne ───────────────────

    @Nested
    @DisplayName("auteurs de demandes d'envoi retenus")
    class AuthorsWithOpenRequest {

        @Test
        @DisplayName("demandes OPEN et NEGOTIATING comptent, classées par nombre de demandes ouvertes")
        void openAndNegotiatingCount() {
            UUID one = user("Ndeye", "Fall", "ndeye1", false);
            request(one, "OPEN");
            UUID two = user("Ndeye", "Sarr", "ndeye2", false);
            request(two, "OPEN");
            request(two, "NEGOTIATING");

            assertThat(authors.findAuthors("ndeye", null, Set.of(), 8))
                    .extracting(PackageRequestAuthorSearchReadModel.Candidate::userId,
                            PackageRequestAuthorSearchReadModel.Candidate::openRequestCount)
                    .containsExactly(org.assertj.core.groups.Tuple.tuple(two, 2),
                            org.assertj.core.groups.Tuple.tuple(one, 1));
        }

        @Test
        @DisplayName("un utilisateur sans demande, ou un voyageur avec seulement des trajets, n'apparaît pas")
        void userWithoutRequest() {
            user("Ndeye", "Sans", "ndeye_sans", true);
            traveler("Ndeye", "Voyageuse", "ndeye_v");
            assertThat(findAuthors("ndeye")).isEmpty();
        }

        @Test
        @DisplayName("une demande brouillon, fermée (acceptée, expirée, annulée, terminée, retirée) ou supprimée ne compte pas")
        void closedRequestsDoNotCount() {
            UUID id = user("Ndeye", "Fall", "ndeye1", false);
            for (String status : List.of("DRAFT", "ACCEPTED", "EXPIRED", "CANCELLED", "COMPLETED", "REMOVED_BY_ADMIN")) {
                request(id, status);
            }
            UUID deleted = request(id, "OPEN");
            jdbc.update("UPDATE package_requests SET deleted_at = now() WHERE id = ?", deleted);
            assertThat(findAuthors("ndeye")).isEmpty();
        }

        @Test
        @DisplayName("jamais l'appelant, un compte exclu ou inactif ; noms repliés comme pour les voyageurs")
        void exclusionsAndFolding() {
            UUID viewer = user("Ndèye", "Moi", "ndeye_moi", false);
            request(viewer, "OPEN");
            UUID blocked = user("Ndeye", "Bloquee", "ndeye_bl", false);
            request(blocked, "OPEN");
            UUID banned = user("Ndeye", "Bannie", "ndeye_ba", false);
            request(banned, "OPEN");
            jdbc.update("UPDATE users SET status = 'BANNED' WHERE id = ?", banned);
            UUID visible = user("Ndeye", "Visible", "ndeye_vi", false);
            request(visible, "OPEN");

            assertThat(authors.findAuthors("ndeye", viewer, Set.of(blocked), 8))
                    .extracting(PackageRequestAuthorSearchReadModel.Candidate::userId).containsExactly(visible);
        }
    }

    // ─── Outils ──────────────────────────────────────────────────────────────────

    private static List<UUID> findTravelers(String rawQuery) {
        return travelers.findTravelers(PersonNameSearch.normalize(rawQuery), null, Set.of(), TODAY, NOW, 8).stream()
                .map(TravelerSearchReadModel.Candidate::travelerId).toList();
    }

    private static List<UUID> findAuthors(String rawQuery) {
        return authors.findAuthors(PersonNameSearch.normalize(rawQuery), null, Set.of(), 8).stream()
                .map(PackageRequestAuthorSearchReadModel.Candidate::userId).toList();
    }

    /** Voyageur actif avec un trajet ouvert. */
    private static UUID traveler(String firstName, String lastName, String username) {
        UUID id = user(firstName, lastName, username, false);
        trip(id, TODAY.plusDays(7), "ACTIVE");
        return id;
    }

    private static UUID user(String firstName, String lastName, String username, boolean gpPro) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO users (id, firebase_uid, username, first_name, last_name, gp_pro) VALUES (?, ?, ?, ?, ?, ?)",
                id, "ts-" + id, username, firstName, lastName, gpPro);
        return id;
    }

    private static UUID trip(UUID travelerId, LocalDate departure, String status) {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO announcements (id, traveler_id, departure_city, arrival_city, departure_date,
                  available_kg, price_per_kg, transport_mode, total_kg,
                  pickup_address_label, pickup_lat, pickup_lng,
                  delivery_address_label, delivery_lat, delivery_lng, status, created_at, updated_at)
                VALUES (?, ?, 'Paris', 'Dakar', ?, 5.00, 10.00, 'PLANE', 5.00,
                  '12 rue de Paris', 48.8566, 2.3522, 'Plateau, Dakar', 14.69, -17.44, ?, now(), now())
                """, id, travelerId, departure, status);
        return id;
    }

    private static UUID request(UUID senderId, String status) {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO package_requests (id, sender_id, departure_city, arrival_city, desired_date,
                    weight_kg, parcel_size, content_category, transport_mode, status)
                VALUES (?, ?, 'Paris', 'Dakar', ?, 5, 'SMALL', 'CLOTHES', 'PLANE', ?)
                """, id, senderId, TODAY.plusDays(10), status);
        return id;
    }
}
