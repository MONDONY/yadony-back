package com.yadony.api.addressbook;

import com.yadony.api.auth.events.UserFinalizedEvent;
import com.yadony.api.common.AuditService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * RGPD : compte finalisé, tout son carnet est vidé : adresses de remise et de livraison, destinataires (nom et téléphone
 * d'un proche qui n'a pas de compte), nom donné aux personnes invitées. Les lignes que l'utilisateur avait déjà retirées
 * aussi : leur suppression en douceur gardait tout le contenu.
 *
 * <p>Aucune suppression physique : les lignes restent, retirées et vides. Les colonnes obligatoires deviennent vides ; le
 * pays, seul, ne désigne personne. Une invitation garde son statut, l'empreinte et la forme masquée du contact : elles
 * tiennent le lien déjà accepté par la personne invitée.
 *
 * <p>Avant le commit, dans la transaction de la finalisation : le compte et son carnet disparaissent ensemble, ou pas du
 * tout. Un balayage quotidien reprend les comptes supprimés avant cette règle. Cron
 * {@code yadony.addressbook.erasure-cron} (« - » = jamais, profils de test). L'audit et le journal ne portent que des
 * nombres.
 */
@Component
public class AddressBookErasure {

    private static final Logger log = LoggerFactory.getLogger(AddressBookErasure.class);

    /** Comptes repris par passage : le reste attend le lendemain. */
    static final int BATCH_SIZE = 500;

    private static final String PICKUP_ADDRESSES = """
            UPDATE pickup_addresses
            SET label = '', street = '', postal_code = '', city = '', floor_apartment = NULL, instructions = NULL,
                latitude = NULL, longitude = NULL, is_default = FALSE,
                updated_at = CURRENT_TIMESTAMP, deleted_at = COALESCE(deleted_at, CURRENT_TIMESTAMP)
            WHERE user_id = ? AND (deleted_at IS NULL OR street <> '')
            """;

    private static final String DELIVERY_ADDRESSES = """
            UPDATE delivery_addresses
            SET label = '', street = NULL, city = '', instructions = NULL,
                latitude = NULL, longitude = NULL, is_default = FALSE,
                updated_at = CURRENT_TIMESTAMP, deleted_at = COALESCE(deleted_at, CURRENT_TIMESTAMP)
            WHERE user_id = ? AND (deleted_at IS NULL OR city <> '')
            """;

    private static final String RECIPIENTS = """
            UPDATE recipients
            SET full_name = '', relationship = NULL, phone_e164 = '', whatsapp_e164 = NULL, street = NULL, city = NULL,
                notes = NULL, is_default = FALSE,
                updated_at = CURRENT_TIMESTAMP, deleted_at = COALESCE(deleted_at, CURRENT_TIMESTAMP)
            WHERE user_id = ? AND (deleted_at IS NULL OR full_name <> '')
            """;

    private static final String INVITATION_LABELS = """
            UPDATE recipient_invitations SET label = NULL, updated_at = CURRENT_TIMESTAMP
            WHERE inviter_user_id = ? AND label IS NOT NULL
            """;

    private static final String LEFTOVERS = """
            SELECT u.id FROM users u
            WHERE u.deleted_at IS NOT NULL AND (
                EXISTS (SELECT 1 FROM pickup_addresses p
                        WHERE p.user_id = u.id AND (p.deleted_at IS NULL OR p.street <> ''))
                OR EXISTS (SELECT 1 FROM delivery_addresses d
                           WHERE d.user_id = u.id AND (d.deleted_at IS NULL OR d.city <> ''))
                OR EXISTS (SELECT 1 FROM recipients r
                           WHERE r.user_id = u.id AND (r.deleted_at IS NULL OR r.full_name <> ''))
                OR EXISTS (SELECT 1 FROM recipient_invitations i
                           WHERE i.inviter_user_id = u.id AND i.label IS NOT NULL))
            ORDER BY u.id LIMIT ?
            """;

    private final JdbcTemplate jdbc;
    private final AuditService auditService;

    public AddressBookErasure(JdbcTemplate jdbc, AuditService auditService) {
        this.jdbc = jdbc;
        this.auditService = auditService;
    }

    @TransactionalEventListener(phase = TransactionPhase.BEFORE_COMMIT)
    public void onUserFinalized(UserFinalizedEvent event) {
        erase(event.getUserId(), event.getReason().name());
    }

    /** Carnets restés sur des comptes déjà supprimés. */
    @Scheduled(cron = "${yadony.addressbook.erasure-cron:0 50 3 * * *}", zone = "UTC")
    @Transactional
    public void eraseLeftovers() {
        List<UUID> users = jdbc.queryForList(LEFTOVERS, UUID.class, BATCH_SIZE);
        users.forEach(userId -> erase(userId, "LEFTOVER"));
        if (!users.isEmpty()) {
            log.info("Carnet effacé sur {} compte(s) déjà supprimé(s)", users.size());
        }
    }

    private void erase(UUID userId, String reason) {
        // Jamais « address » dans une clé : l'audit masque alors la valeur, un simple nombre ici.
        Map<String, Object> erased = new LinkedHashMap<>();
        count(erased, "pickups", jdbc.update(PICKUP_ADDRESSES, userId));
        count(erased, "deliveries", jdbc.update(DELIVERY_ADDRESSES, userId));
        count(erased, "recipients", jdbc.update(RECIPIENTS, userId));
        count(erased, "invitationLabels", jdbc.update(INVITATION_LABELS, userId));
        if (erased.isEmpty()) {
            return;
        }
        erased.put("reason", reason);
        auditService.log("ADDRESS_BOOK", userId, "ADDRESS_BOOK_GDPR_ERASED", userId, erased);
    }

    private static void count(Map<String, Object> erased, String table, int rows) {
        if (rows > 0) {
            erased.put(table, rows);
        }
    }
}
