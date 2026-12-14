package com.yadony.api.common;

import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;

/**
 * Nettoyage d'après-test des lignes société / porteur / justificatif sur la base H2 partagée entre classes de test :
 * dans l'ordre des clés étrangères, chaque suppression isolée (une table absente ou une contrainte qui refuse ne
 * doit pas masquer l'échec du test lui-même). Sans cela, des lignes de ces tests survivent et faussent les classes
 * suivantes (recherche d'annonces, par exemple).
 */
public final class CompanyTestData {

    private static final List<String> STATEMENTS = List.of(
            // colis hors Yadony : leurs étapes d'abord (clés étrangères vers colis, magasins et trajets)
            "DELETE FROM external_parcel_events",
            "DELETE FROM external_parcels",
            // colis d'achat en ligne : clés étrangères vers les offres
            "DELETE FROM shopping_orders",
            "DELETE FROM shopping_parcel_items",
            "DELETE FROM shopping_parcels",
            "DELETE FROM company_proof_reminders",
            "UPDATE gp_pro_documents SET company_proof_id = NULL",
            "DELETE FROM company_proofs",
            "DELETE FROM company_members",
            "DELETE FROM company_invite_links",
            // étapes du suivi détachées de leur magasin (clé étrangère de V416)
            "UPDATE tracking_events SET store_id = NULL",
            // trajets d'abord détachés de leurs magasins (clés étrangères de V415)
            "UPDATE announcements SET departure_store_id = NULL, arrival_store_id = NULL",
            "DELETE FROM company_stores",
            "UPDATE announcements SET carrier_id = NULL",
            "DELETE FROM notifications",
            "DELETE FROM payout_holds",
            "DELETE FROM payments",
            "DELETE FROM tracking_events",
            "DELETE FROM bids",
            "DELETE FROM announcements",
            "DELETE FROM gp_pro_documents",
            "DELETE FROM gp_pro_applications",
            "DELETE FROM user_roles",
            "DELETE FROM users");

    private CompanyTestData() {
    }

    public static void wipe(JdbcTemplate jdbc) {
        for (String sql : STATEMENTS) {
            try {
                jdbc.update(sql);
            } catch (RuntimeException ignored) {
                // table absente ou contrainte d'une autre fonction : on continue, le test suivant refait son propre nettoyage
            }
        }
    }
}
