package com.yadony.api.auth;

import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface UserRepository extends JpaRepository<UserEntity, UUID> {

    /**
     * Appelée sur chaque requête authentifiée : rôles et langues sont joints dans le même
     * SELECT plutôt que relus par deux requêtes séparées.
     */
    @EntityGraph(attributePaths = {"roles", "languages"})
    Optional<UserEntity> findByFirebaseUid(String firebaseUid);

    /**
     * Pose la dernière consultation de la liste « à confirmer » (V404). Mise à jour ciblée : ne relit ni ne réécrit
     * le reste du compte, et ne vide pas le contexte de persistance de l'appelant.
     */
    @Modifying(flushAutomatically = true)
    @Query("UPDATE UserEntity u SET u.pendingConfirmationsSeenAt = :at WHERE u.id = :id")
    int markPendingConfirmationsSeen(@Param("id") UUID id, @Param("at") java.time.LocalDateTime at);

    /** Id seul (sans charger l'entité ni ses rôles/langues). Même filtre « non supprimé » que l'entité. */
    @Query("select u.id from UserEntity u where u.firebaseUid = :firebaseUid")
    Optional<UUID> findIdByFirebaseUid(@org.springframework.data.repository.query.Param("firebaseUid") String firebaseUid);

    /**
     * Langue préférée brute (colonne {@code preferred_language}, V264), vide si
     * l'utilisateur n'existe pas. Lu par {@code UserLanguageService} pour le port
     * {@code UserLanguageLookup} du socle i18n, sans charger toute l'entité.
     */
    @Query("select u.preferredLanguage from UserEntity u where u.id = :id")
    Optional<String> findPreferredLanguageById(@Param("id") UUID id);

    /**
     * Comptes portant l'empreinte d'un numéro déclaré, tous niveaux confondus, plafonnés à 10 et sans ordre
     * (voir {@code PhoneLookupService.MAX_CANDIDATES}). Recherche admin seulement : le plafond peut y laisser
     * de côté un compte validé par Yadony, d'où la lecture dédiée ci-dessous, toujours faite en premier.
     */
    List<UserEntity> findTop10ByDeclaredPhoneHash(String declaredPhoneHash);

    /**
     * Comptes (non supprimés) portant l'empreinte au niveau donné, plafonnés à 3 (voir
     * {@code PhoneLookupService.MAX_YADONY_ROWS}) : deux comptes validés suffisent à rendre le numéro ambigu.
     * Lecture séparée de {@link #findTop10ByDeclaredPhoneHash} : des déclarants en nombre ne doivent jamais
     * masquer le compte validé par Yadony. L'index unique partiel de V398 n'en laisse qu'un en PostgreSQL.
     */
    List<UserEntity> findTop3ByDeclaredPhoneHashAndDeclaredPhoneLevel(String declaredPhoneHash,
                                                                       DeclaredPhoneLevel declaredPhoneLevel);

    /**
     * Un AUTRE compte (non supprimé) porte-t-il cette empreinte au niveau donné ? Sans plafond, contrairement à
     * {@link #findTop10ByDeclaredPhoneHash} : dix déclarants ne doivent pas masquer un compte validé par Yadony.
     * Contrôle de confort (message clair) ; deux validations simultanées passent toutes les deux ce test, c'est
     * l'index unique partiel de V398 qui tranche.
     */
    boolean existsByDeclaredPhoneHashAndDeclaredPhoneLevelAndIdNot(String declaredPhoneHash,
                                                                    DeclaredPhoneLevel declaredPhoneLevel, UUID id);

    /** Comptes dont la colonne héritée {@code fcm_token} porte encore ce jeton (au plus un attendu). */
    List<UserEntity> findAllByFcmToken(String fcmToken);

    /** Titulaires du badge GP Pro (revue quotidienne). */
    List<UserEntity> findByGpProTrue();
    Optional<UserEntity> findByStripeAccountId(String stripeAccountId);
    Optional<UserEntity> findByStripeCustomerId(String stripeCustomerId);
    Optional<UserEntity> findByCommissionPaymentMethodId(String commissionPaymentMethodId);

    boolean existsByFirebaseUid(String firebaseUid);

    /**
     * Comptes actifs (non supprimés) de ces UID Firebase, en une requête. Sert à nommer
     * l'expéditeur des messages Firestore, dont le {@code senderId} est l'UID Firebase.
     */
    List<UserEntity> findAllByFirebaseUidIn(java.util.Collection<String> firebaseUids);

    /**
     * Le username est-il déjà pris, y compris par un compte supprimé ?
     *
     * <p>Requête native délibérée : une méthode dérivée subirait le {@code @Where(deleted_at IS
     * NULL)} de {@link UserEntity} et déclarerait libre un username encore porté par une ligne
     * soft-deleted, que l'index unique {@code ux_users_username} refuserait ensuite.
     */
    @Query(value = "SELECT EXISTS(SELECT 1 FROM users WHERE username = :username)", nativeQuery = true)
    boolean existsByUsername(@Param("username") String username);

    /**
     * Compte actif portant cet identifiant, sans tenir compte de la casse.
     *
     * <p>Requête native sur {@code lower(username)} pour s'appuyer sur {@code ux_users_username_lower}.
     * Le {@code deleted_at IS NULL} est écrit à la main : une requête native ne subit pas le
     * {@code @Where} de {@link UserEntity}. {@code lowered} doit déjà être en minuscules.
     */
    @Query(value = "SELECT * FROM users WHERE lower(username) = :lowered AND deleted_at IS NULL LIMIT 1",
            nativeQuery = true)
    Optional<UserEntity> findByUsernameIgnoreCase(@Param("lowered") String lowered);

    /**
     * L'identifiant est-il déjà pris, casse ignorée, y compris par un compte supprimé ?
     * Natif pour la même raison que {@link #existsByUsername} ; {@code lowered} en minuscules.
     */
    @Query(value = "SELECT EXISTS(SELECT 1 FROM users WHERE lower(username) = :lowered)", nativeQuery = true)
    boolean existsByUsernameIgnoreCase(@Param("lowered") String lowered);

    /**
     * Finds a user by Firebase UID regardless of soft-delete status.
     * Used to detect and reactivate accounts that were previously deleted.
     */
    @Query(value = "SELECT * FROM users WHERE firebase_uid = :firebaseUid LIMIT 1", nativeQuery = true)
    Optional<UserEntity> findByFirebaseUidIncludingDeleted(@Param("firebaseUid") String firebaseUid);

    /**
     * Trouve un utilisateur par id, y compris soft-deleted.
     *
     * <p>Requête native délibérée, même motif que {@link #findByFirebaseUidIncludingDeleted} :
     * {@code com.yadony.api.messaging.UserFinalizedMessagingListener} tourne en
     * {@code AFTER_COMMIT}, c'est-à-dire après que {@code AccountFinalizationService#finalize} a
     * déjà persisté {@code deleted_at}. Une
     * méthode dérivée subirait le {@code @Where(deleted_at IS NULL)} de {@link UserEntity} et ne
     * trouverait jamais la ligne, alors que {@code firebase_uid} lui-même n'est jamais effacé par
     * la finalisation.
     */
    @Query(value = "SELECT * FROM users WHERE id = :id LIMIT 1", nativeQuery = true)
    Optional<UserEntity> findByIdIncludingDeleted(@Param("id") UUID id);

    /** Variante groupée de {@link #findByIdIncludingDeleted} (listes admin, sans N+1). */
    @Query(value = "SELECT * FROM users WHERE id IN (:ids)", nativeQuery = true)
    java.util.List<UserEntity> findAllByIdIncludingDeleted(@Param("ids") java.util.Collection<UUID> ids);

    /**
     * Reactivates a soft-deleted account via native UPDATE, bypassing the @Where filter.
     * Required because em.merge() on a soft-deleted entity would trigger an internal
     * SELECT filtered by @Where(deleted_at IS NULL), find nothing, and attempt an INSERT
     * that violates the unique constraint on firebase_uid.
     */
    // clearAutomatically=true: evicts the stale L1 cache entry after the native UPDATE so that
    // the subsequent findByFirebaseUid loads a fresh entity — without this, Hibernate flushes
    // the cached (deleted) state at commit and overwrites our reactivation.
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(value = "UPDATE users SET deleted_at = NULL, status = :status, updated_at = NOW() WHERE firebase_uid = :firebaseUid", nativeQuery = true)
    void reactivateByFirebaseUid(@Param("firebaseUid") String firebaseUid, @Param("status") String status);

    /**
     * Enregistre le refus des relances de vérification d'identité, une seule fois : la première
     * date est gardée si le lien est utilisé de nouveau.
     *
     * @return 1 si le refus vient d'être enregistré, 0 s'il l'était déjà ou si le compte n'existe pas
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("UPDATE UserEntity u SET u.kycRemindersOptedOutAt = :at "
            + "WHERE u.id = :id AND u.kycRemindersOptedOutAt IS NULL")
    int markKycRemindersOptedOut(@Param("id") UUID id, @Param("at") java.time.Instant at);

    /**
     * Verrou de ligne du compte, tenu jusqu'à la fin de la transaction, par un UPDATE neutre
     * (exécutable sous H2, contrairement à {@code SELECT … FOR NO KEY UPDATE}) qui ne touche pas
     * à la version optimiste. Sérialise deux opérations concurrentes sur le même compte.
     *
     * @return 1 si le compte existe, 0 sinon
     */
    @Modifying
    @Query("UPDATE UserEntity u SET u.status = u.status WHERE u.id = :id")
    int lockForUpdate(@Param("id") UUID id);

    /** Statut lu en base (jamais l'entité déjà chargée) : à relire sous {@link #lockForUpdate}. */
    @Query("SELECT u.status FROM UserEntity u WHERE u.id = :id")
    Optional<UserStatus> findStatusById(@Param("id") UUID id);

    /**
     * Loads a UserEntity with a pessimistic write lock to prevent concurrent
     * Stripe Connect account creation (race condition guard in createConnectAccount).
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT u FROM UserEntity u WHERE u.id = :id")
    Optional<UserEntity> findByIdForUpdate(@Param("id") UUID id);

    /**
     * RGPD : détache le compte Stripe Connect fermé d'un compte finalisé. Native, pour atteindre
     * une ligne soft-deletée ({@code @Where}) ; conditionnée au même identifiant de compte pour ne
     * jamais effacer un compte qui aurait changé entre-temps.
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(value = "UPDATE users SET stripe_account_id = NULL, stripe_account_status = 'NOT_CREATED', "
            + "stripe_account_created_at = NULL, stripe_onboarding_completed_at = NULL, "
            + "version = version + 1, updated_at = CURRENT_TIMESTAMP "
            + "WHERE id = :id AND stripe_account_id = :accountId",
            nativeQuery = true)
    int clearStripeAccount(@Param("id") UUID id, @Param("accountId") String accountId);

    /** RGPD : efface le motif de retrait du badge GP Pro (texte libre saisi par l'admin). */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(value = "UPDATE users SET gp_pro_revoked_reason = NULL, updated_at = CURRENT_TIMESTAMP WHERE id = :id",
            nativeQuery = true)
    int clearGpProRevokedReason(@Param("id") UUID id);

    /** Valeur à jour du badge GP Pro (lecture scalaire : jamais l'entité déjà chargée, éventuellement périmée). */
    @Query("SELECT u.gpPro FROM UserEntity u WHERE u.id = :id")
    Optional<Boolean> findGpProById(@Param("id") UUID id);

    /**
     * Loads a UserEntity by Firebase UID with a pessimistic write lock.
     * Used in traveler role activation to guard against concurrent upgrades.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT u FROM UserEntity u WHERE u.firebaseUid = :uid")
    Optional<UserEntity> findByFirebaseUidForUpdate(@Param("uid") String uid);

    /**
     * Finds users with a given status whose deletion grace period has expired.
     * Used to identify accounts ready for final permanent deletion.
     */
    List<UserEntity> findByStatusAndDeletionRequestedAtBefore(UserStatus status, Instant cutoff);

    /**
     * Lot C — file des demandes de suppression RGPD, les plus anciennes d'abord.
     *
     * <p>Requête dérivée délibérée : elle hérite du {@code @Where(deleted_at IS NULL)} de
     * {@link UserEntity}, ce qui exclut d'office les comptes déjà finalisés — la file ne
     * montre donc que les demandes encore à traiter, sans filtre supplémentaire.
     */
    Page<UserEntity> findByDeletionRequestedAtIsNotNullOrderByDeletionRequestedAtAsc(Pageable pageable);

    /**
     * Ce qui distingue une ligne invitée abandonnée de tout le reste de la table.
     *
     * <p>Constante partagée et non SQL recopié : ce prédicat décide de la <b>suppression
     * physique</b> de lignes {@code users}. Deux copies pourraient diverger, et une seule
     * divergence détruirait des comptes réels.
     *
     * <p>Chaque condition, et pourquoi elle est là :
     * <ul>
     *   <li><b>aucun rôle</b> — la condition centrale. {@link GuestUserProvisioner} est le seul
     *       code qui crée une ligne sans rôle ; toute inscription réelle reçoit SENDER+TRAVELER
     *       ({@code AuthService#createUser}), et rien ne retire jamais un rôle (la
     *       désactivation volontaire du rôle voyageur a été supprimée, cf. migration V193 qui
     *       répare les comptes qu'elle avait dépouillés). Une ligne à rôles est donc un compte
     *       réel, sans exception connue ;</li>
     *   <li><b>aucun favori</b> — un favori est la seule donnée qu'un invité puisse produire
     *       (son périmètre se limite à chercher, consulter et mettre en favori). Une ligne qui
     *       en porte encore un a du contenu à conserver. Le {@code deleted_at} des favoris est
     *       délibérément ignoré : en PostgreSQL {@code favorites.user_id} référence
     *       {@code users(id)} sans cascade (V152), et un favori soft-deleté suffirait à faire
     *       échouer la suppression, donc tout le lot avec elle ;</li>
     *   <li><b>plus ancienne que le seuil</b> — laisse au visiteur le temps de revenir ;</li>
     *   <li><b>ni suspendue, ni bannie, ni en attente de suppression, ni KYC entamé, ni prénom,
     *       ni nom, ni compte Stripe, ni client Stripe, ni compte PRO</b> — défense en
     *       profondeur. Une ligne invitée ne porte rien de tout cela : le provisionneur
     *       n'écrit que {@code firebase_uid}, {@code username}, {@code status=ACTIVE} et
     *       {@code kyc_status=NOT_STARTED}. Ces conditions n'épargnent donc aucune ligne
     *       réellement invitée, et couvrent le cas où « aucun rôle » cesserait un jour d'être
     *       le discriminant qu'il est aujourd'hui. Un compte supprimé par
     *       {@code AccountFinalizationService} est ainsi protégé quatre fois plutôt qu'une
     *       (rôles intacts, statut BANNED, prénom et nom de pseudonymisation) ;</li>
     *   <li><b>aucune trace d'activité dans les tables liées</b> — quinze tables, dix-neuf
     *       colonnes. Un vrai compte peut n'avoir aucun favori tout en ayant publié, enchéri, discuté ou
     *       encaissé. Sans ces conditions, si l'invariant des rôles venait à céder, deux modes
     *       de défaillance s'ouvraient : sur une clé étrangère <b>sans</b> cascade
     *       ({@code announcements}, {@code bids}, {@code package_requests},
     *       {@code conversations}, {@code disputes}, {@code wallet_accounts},
     *       {@code notifications}, {@code corridor_alerts}) le {@code DELETE} du lot échouait
     *       <b>en entier</b>, et la purge mourait sans plus jamais rien supprimer ; sur une clé
     *       étrangère <b>avec</b> cascade les enfants disparaissaient <b>en silence</b>.
     *       {@code announcement_views} et {@code package_request_views} (V280) sont d'une autre
     *       nature : un vrai invité y laisse une ligne en ouvrant un trajet ou une demande. Il
     *       est conservé, avec son décompte de vues.</li>
     * </ul>
     *
     * <p><b>La famille « avec cascade » est traitée exhaustivement</b>, parce qu'elle est la
     * seule à détruire sans bruit. Énumération obtenue en balayant toutes les migrations, tous
     * schémas confondus, à la recherche des clés étrangères vers {@code users} portant
     * {@code ON DELETE CASCADE} — sept clés, six tables :
     * {@code user_roles} (V1, couverte par la condition « aucun rôle »),
     * {@code kyc_schema.kyc_verifications} (V2), {@code user_notification_preferences} (V95),
     * {@code user_devices} (V96), {@code user_blocks} (V98, deux colonnes) et
     * {@code user_business_preferences} (V101). Toutes sont couvertes ici. La méthode est
     * consignée dans le rapport de tâche pour être rejouée après toute nouvelle migration.
     *
     * <p><b>La famille « sans cascade » ne l'est pas</b>, et ce n'est pas un oubli : une
     * quinzaine d'autres tables référencent {@code users} sans cascade
     * ({@code traveler_subscriptions}, {@code delivery_addresses}, {@code trip_templates},
     * {@code wallet_transactions}, {@code negotiation_threads}…). La ligne concernée est
     * conservée de façon <b>visible</b> — log ERROR et remontée Sentry via
     * {@link GuestUserCleanupScheduler}, qui purge quand même les autres — jamais détruite. Les énumérer
     * toutes allongerait le prédicat sans rien protéger de plus, et cette longueur serait
     * elle-même une source d'erreur.
     *
     * <p><b>Deux absences volontaires.</b> {@code disputes.reporter_id} n'est pas couvert : la
     * colonne existe en PostgreSQL (V6) mais V78 l'a rendue nullable et plus aucun code ne
     * l'alimente ; surtout, elle n'est pas mappée dans {@code DisputeEntity}, donc elle
     * n'existe pas dans le schéma H2 des tests et la requête y échouerait. Toutes les colonnes
     * citées ici ont été vérifiées présentes des <b>deux</b> côtés. Quant aux alertes corridor,
     * l'amendement A14 a retiré le critère fonctionnel « l'invité n'a pas d'alerte » (il ne
     * peut pas en créer) ; ce qui est ajouté ici n'est pas ce critère mais une protection
     * <b>structurelle</b> contre une clé étrangère sans cascade qui ferait échouer tout le lot.
     * Aucun import, aucun repository, aucune dépendance vers le package {@code alerts/}.
     *
     * <p><b>Aucune condition sur {@code deleted_at}</b>, et c'est voulu :
     * {@code GuestClaimService} soft-delete la ligne invitée à chaque réclamation réussie, si
     * bien que les lignes déjà supprimées sont la population principale à purger. Un critère
     * qui ne les verrait pas raterait sa cible. C'est aussi pourquoi ces requêtes sont natives :
     * toute requête JPQL subirait le {@code @Where(deleted_at IS NULL)} de {@link UserEntity}.
     */
    String ABANDONED_GUEST_ROW_PREDICATE = """
            NOT EXISTS (SELECT 1 FROM user_roles r WHERE r.user_id = users.id)
            AND NOT EXISTS (SELECT 1 FROM favorites f WHERE f.user_id = users.id)
            AND users.created_at < :cutoff
            AND users.status = 'ACTIVE'
            AND users.kyc_status = 'NOT_STARTED'
            AND users.deletion_requested_at IS NULL
            AND users.first_name IS NULL
            AND users.last_name IS NULL
            AND users.stripe_account_id IS NULL
            AND users.stripe_customer_id IS NULL
            AND users.is_pro_account = FALSE
            AND NOT EXISTS (SELECT 1 FROM announcements a
                            WHERE a.traveler_id = users.id OR a.reserved_sender_id = users.id)
            AND NOT EXISTS (SELECT 1 FROM bids b WHERE b.sender_id = users.id)
            AND NOT EXISTS (SELECT 1 FROM package_requests pr WHERE pr.sender_id = users.id)
            AND NOT EXISTS (SELECT 1 FROM conversations c
                            WHERE c.sender_id = users.id OR c.traveler_id = users.id)
            AND NOT EXISTS (SELECT 1 FROM disputes d
                            WHERE d.sender_id = users.id OR d.traveler_id = users.id)
            AND NOT EXISTS (SELECT 1 FROM wallet_accounts wa WHERE wa.user_id = users.id)
            AND NOT EXISTS (SELECT 1 FROM notifications n WHERE n.user_id = users.id)
            AND NOT EXISTS (SELECT 1 FROM corridor_alerts ca WHERE ca.owner_id = users.id)
            AND NOT EXISTS (SELECT 1 FROM kyc_schema.kyc_verifications kv WHERE kv.user_id = users.id)
            AND NOT EXISTS (SELECT 1 FROM user_devices ud WHERE ud.user_id = users.id)
            AND NOT EXISTS (SELECT 1 FROM user_notification_preferences np WHERE np.user_id = users.id)
            AND NOT EXISTS (SELECT 1 FROM user_business_preferences bp WHERE bp.user_id = users.id)
            AND NOT EXISTS (SELECT 1 FROM user_blocks ub
                            WHERE ub.blocker_id = users.id OR ub.blocked_id = users.id)
            AND NOT EXISTS (SELECT 1 FROM announcement_views av WHERE av.viewer_id = users.id)
            AND NOT EXISTS (SELECT 1 FROM package_request_views pv WHERE pv.viewer_id = users.id)
            """;

    /**
     * Combien de lignes au plus une purge nocturne peut détruire.
     *
     * <p>Borne la transaction et le volume de l'entrée d'audit. Un arriéré plus important
     * s'écoule sur plusieurs nuits, ce qui est le bon rythme pour une opération irréversible.
     */
    int GUEST_PURGE_BATCH_SIZE = 1000;

    /**
     * Les lignes invitées abandonnées, dans la limite d'un lot. Voir
     * {@link #ABANDONED_GUEST_ROW_PREDICATE} pour le critère et sa justification.
     *
     * <p>Sélectionner avant de supprimer n'est pas un détour : la suppression étant physique et
     * donc irréversible, c'est la seule façon de savoir <b>quoi</b> a disparu. Ces identifiants
     * partent dans l'entrée d'{@code audit_log} du passage.
     *
     * <p>Renvoie des chaînes et non des {@code UUID} : sur une requête native, le pilote H2 ne
     * rend pas la colonne {@code uuid} sous une forme que Spring sait convertir en
     * {@code List<UUID>}, et l'appel échouait. Le {@code CAST ... AS VARCHAR} est compris des
     * deux bases et rend la requête indépendante du pilote ; l'appelant reconstruit les UUID.
     */
    @Query(value = "SELECT CAST(users.id AS VARCHAR) FROM users WHERE " + ABANDONED_GUEST_ROW_PREDICATE
            + " ORDER BY users.created_at LIMIT " + GUEST_PURGE_BATCH_SIZE, nativeQuery = true)
    List<String> findAbandonedGuestRowIds(@Param("cutoff") java.time.LocalDateTime cutoff);

    /**
     * Supprime physiquement les lignes désignées, <b>et seulement si elles satisfont encore le
     * critère</b>.
     *
     * <p>La condition est réévaluée alors même que les identifiants viennent d'en sortir : c'est
     * une seconde barrière volontairement redondante. Une liste d'identifiants erronée, d'où
     * qu'elle vienne, ne peut pas détruire une ligne protégée.
     *
     * <p><b>Suppression physique et non soft delete</b>, par exception assumée à la règle du
     * projet — la même exception que celle déjà retenue pour les favoris (V172). Un soft delete
     * ne supprimerait rien : une large part de la population visée est <i>déjà</i> soft-deletée
     * par les réclamations, et repasser {@code deleted_at} sur une ligne qui le porte déjà
     * laisserait la table grossir indéfiniment, ce qui est précisément le problème que cette
     * purge existe pour résoudre. La règle du soft delete protège des données métier et un
     * historique ; une ligne invitée abandonnée n'a ni l'un ni l'autre : ni rôle, ni favori, ni
     * profil, et ni téléphone ni email (ils vivent dans Firebase).
     *
     * <p>Idempotent par construction : les lignes supprimées ne ressortent plus au passage
     * suivant.
     *
     * @return le nombre de lignes supprimées
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(value = "DELETE FROM users WHERE users.id IN (:ids) AND " + ABANDONED_GUEST_ROW_PREDICATE,
           nativeQuery = true)
    int deleteAbandonedGuestRows(@Param("ids") java.util.Collection<UUID> ids,
                                 @Param("cutoff") java.time.LocalDateTime cutoff);

    /**
     * Parmi ces identifiants, lesquels existent encore en base ? Soft-deletés compris.
     *
     * <p>Sert à établir ce que la purge a <b>réellement</b> détruit, plutôt que ce qu'elle
     * avait l'intention de détruire : entre la sélection et la suppression, une ligne peut
     * cesser d'être éligible (un visiteur qui revient poser un favori). L'entrée d'audit étant
     * immuable, elle doit dire vrai du premier coup.
     *
     * <p>Même {@code CAST ... AS VARCHAR} que ci-dessus, et pour la même raison.
     */
    @Query(value = "SELECT CAST(id AS VARCHAR) FROM users WHERE id IN (:ids)", nativeQuery = true)
    List<String> findExistingUserIds(@Param("ids") java.util.Collection<UUID> ids);

    @Query("SELECT u FROM UserEntity u WHERE u.commissionPaymentMethodId IS NOT NULL AND " +
           "(u.commissionCardExpYear < :year OR " +
           "(u.commissionCardExpYear = :year AND u.commissionCardExpMonth <= :month))")
    List<UserEntity> findUsersWithCardExpiringBefore(@Param("year") int year, @Param("month") int month);

    /**
     * Recherche admin. Le terme libre {@code queryLike} ne balaie plus que les noms :
     * téléphone et email ont quitté la base pour Firebase. Une recherche sur l'un des
     * deux est résolue en amont en UID Firebase (plusieurs si le numéro désigne plusieurs comptes),
     * passés ici via {@code queryFirebaseUids} et appariés exactement par {@code IN} : portable entre H2 et
     * PostgreSQL, et indexable, contrairement à l'ancien {@code POSITION} dans une chaîne jointe, calculé
     * ligne à ligne. Limite : tant que les noms sont cherchés par {@code ILIKE '%…%'} dans le même {@code OR},
     * PostgreSQL parcourt la table de toute façon dès qu'un terme est saisi. Une liste vide ou nulle
     * n'apparie rien : appeler la méthode par défaut {@code findAdminFiltered}, jamais celle-ci directement.
     *
     * <p>Le terme brut {@code queryRaw} est aussi comparé exactement à l'UID Firebase
     * (sensible à la casse, comme les UID), et {@code queryId}, non nul seulement quand le
     * terme a la forme canonique d'un UUID, à la clé primaire. Aucune correspondance
     * partielle sur les identifiants : les deux colonnes sont indexées (unique et PK).
     *
     * <p>{@code recetteTester}, non nul, restreint aux comptes testeurs du mode recette (ou
     * à ceux qui ne le sont pas).
     */
    @Query(value = """
            SELECT u.* FROM users u
            WHERE u.deleted_at IS NULL
            AND (CAST(:status AS VARCHAR) IS NULL OR u.status = :status)
            AND (CAST(:kycStatus AS VARCHAR) IS NULL OR u.kyc_status = :kycStatus)
            AND (:pro IS NULL OR u.is_pro_account = :pro)
            AND (CAST(:city AS VARCHAR) IS NULL OR u.city ILIKE :city)
            AND (CAST(:queryLike AS VARCHAR) IS NULL
                 OR u.first_name ILIKE :queryLike
                 OR u.last_name  ILIKE :queryLike
                 OR (CAST(:hasFirebaseUids AS BOOLEAN)
                     AND u.firebase_uid IN (:queryFirebaseUids))
                 OR (CAST(:queryRaw AS VARCHAR) IS NOT NULL
                     AND u.firebase_uid = :queryRaw)
                 OR (CAST(:queryId AS UUID) IS NOT NULL
                     AND u.id = :queryId))
            AND (CAST(:role AS VARCHAR) IS NULL OR EXISTS (
                 SELECT 1 FROM user_roles r WHERE r.user_id = u.id AND r.role = :role))
            AND (:recetteTester IS NULL OR u.recette_tester = :recetteTester)
            ORDER BY u.created_at DESC
            """,
           countQuery = """
            SELECT COUNT(*) FROM users u
            WHERE u.deleted_at IS NULL
            AND (CAST(:status AS VARCHAR) IS NULL OR u.status = :status)
            AND (CAST(:kycStatus AS VARCHAR) IS NULL OR u.kyc_status = :kycStatus)
            AND (:pro IS NULL OR u.is_pro_account = :pro)
            AND (CAST(:city AS VARCHAR) IS NULL OR u.city ILIKE :city)
            AND (CAST(:queryLike AS VARCHAR) IS NULL
                 OR u.first_name ILIKE :queryLike
                 OR u.last_name  ILIKE :queryLike
                 OR (CAST(:hasFirebaseUids AS BOOLEAN)
                     AND u.firebase_uid IN (:queryFirebaseUids))
                 OR (CAST(:queryRaw AS VARCHAR) IS NOT NULL
                     AND u.firebase_uid = :queryRaw)
                 OR (CAST(:queryId AS UUID) IS NOT NULL
                     AND u.id = :queryId))
            AND (CAST(:role AS VARCHAR) IS NULL OR EXISTS (
                 SELECT 1 FROM user_roles r WHERE r.user_id = u.id AND r.role = :role))
            AND (:recetteTester IS NULL OR u.recette_tester = :recetteTester)
            """,
           nativeQuery = true)
    Page<UserEntity> findAdminFilteredNative(
            @Param("status") String status,
            @Param("kycStatus") String kycStatus,
            @Param("pro") Boolean pro,
            @Param("city") String city,
            @Param("queryLike") String queryLike,
            @Param("hasFirebaseUids") boolean hasFirebaseUids,
            @Param("queryFirebaseUids") java.util.Collection<String> queryFirebaseUids,
            @Param("queryRaw") String queryRaw,
            @Param("queryId") UUID queryId,
            @Param("role") String role,
            @Param("recetteTester") Boolean recetteTester,
            Pageable pageable);

    /**
     * Recherche admin (voir {@link #findAdminFilteredNative}). {@code queryFirebaseUids} vide ou nul : la
     * branche UID est coupée par {@code hasFirebaseUids} et la liste remplacée par un UID impossible (Firebase
     * n'émet jamais d'UID vide), pour que le SQL ne contienne jamais {@code IN ()}, invalide en PostgreSQL.
     */
    default Page<UserEntity> findAdminFiltered(String status, String kycStatus, Boolean pro, String city,
                                               String queryLike, java.util.Collection<String> queryFirebaseUids,
                                               String queryRaw, UUID queryId, String role, Boolean recetteTester,
                                               Pageable pageable) {
        boolean hasFirebaseUids = queryFirebaseUids != null && !queryFirebaseUids.isEmpty();
        return findAdminFilteredNative(status, kycStatus, pro, city, queryLike, hasFirebaseUids,
                hasFirebaseUids ? queryFirebaseUids : List.of(""), queryRaw, queryId, role, recetteTester,
                pageable);
    }

    java.util.List<UserEntity> findAllByCreatedAtBetweenOrderByCreatedAtAsc(
            java.time.LocalDateTime from, java.time.LocalDateTime to);

    /**
     * Onboardings Connect commencés puis abandonnés, éligibles à une relance.
     *
     * Deux relances au plus par compte Connect : la première passé
     * {@code firstDueBefore} (compte créé il y a assez longtemps, jamais
     * relancé), la seconde passé {@code secondDueBefore}, au moins ce même délai
     * après la première.
     *
     * Ce qui borne à deux est la dernière condition : la relance précédente doit
     * dater d'avant l'échéance de la seconde (création + {@code secondDelaySeconds}).
     * La seconde partant toujours après cette échéance, la ligne ne ressort plus
     * jamais ensuite. Comparer la relance précédente au seul {@code secondDueBefore}
     * ne suffit pas : ce seuil avance avec l'horloge, et la ligne redevenait
     * éligible tous les sept jours, sans fin.
     *
     * Conséquence assumée : un compte dont la première relance part après
     * l'échéance de la seconde (compte complet repassé en attente, par exemple)
     * n'en reçoit qu'une.
     */
    @Query("SELECT u FROM UserEntity u "
            + "WHERE u.stripeAccountStatus = com.yadony.api.auth.StripeAccountStatus.PENDING_ONBOARDING "
            + "AND u.stripeAccountId IS NOT NULL "
            + "AND u.stripeAccountCreatedAt IS NOT NULL "
            + "AND ( (u.stripeOnboardingLastReminderAt IS NULL "
            + "         AND u.stripeAccountCreatedAt <= :firstDueBefore) "
            + "   OR (u.stripeOnboardingLastReminderAt IS NOT NULL "
            + "         AND u.stripeAccountCreatedAt <= :secondDueBefore "
            + "         AND u.stripeOnboardingLastReminderAt <= :secondDueBefore "
            + "         AND u.stripeOnboardingLastReminderAt "
            + "             < timestampadd(second, :secondDelaySeconds, u.stripeAccountCreatedAt)) )")
    List<UserEntity> findStaleConnectOnboardings(
            @Param("firstDueBefore") Instant firstDueBefore,
            @Param("secondDueBefore") Instant secondDueBefore,
            @Param("secondDelaySeconds") long secondDelaySeconds);

    /**
     * Dernière ouverture de l'app, sans passer par l'entité (verrou optimiste {@code version}).
     * Transaction propre : l'appelant peut être dans une transaction en lecture seule,
     * où Postgres refuserait l'UPDATE.
     */
    default int touchLastSeen(UUID id, java.time.LocalDateTime now) {
        return touchLastSeen(id, now, now.minusHours(ABSENCE_GAP_HOURS));
    }

    /** Pause (en heures) au-delà de laquelle une visite est comptée comme un retour (modals). */
    int ABSENCE_GAP_HOURS = 6;

    /**
     * Écrit la dernière visite et, si la précédente date d'avant {@code gapBefore}, garde cette
     * précédente visite ({@code absence_started_at}) et l'heure du retour ({@code returned_at}) :
     * {@code last_seen_at} étant réécrite dès l'ouverture de l'app, elle ne dit plus rien de
     * l'absence quand les modals sont demandés.
     */
    @org.springframework.transaction.annotation.Transactional(
            propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
    @Modifying
    @Query(value = "UPDATE users SET "
            + "absence_started_at = CASE WHEN last_seen_at IS NOT NULL AND last_seen_at < :gapBefore "
            + "THEN last_seen_at ELSE absence_started_at END, "
            + "returned_at = CASE WHEN last_seen_at IS NOT NULL AND last_seen_at < :gapBefore "
            + "THEN :now ELSE returned_at END, "
            + "last_seen_at = :now WHERE id = :id", nativeQuery = true)
    int touchLastSeen(@Param("id") UUID id, @Param("now") java.time.LocalDateTime now,
                      @Param("gapBefore") java.time.LocalDateTime gapBefore);

    /**
     * Dernière connexion de ceux qui acceptent de la montrer ; les autres sont absents du résultat.
     * Projection : la messagerie relit la présence chaque minute, sans charger les utilisateurs.
     */
    @Query("SELECT u.id AS id, u.lastSeenAt AS lastSeenAt FROM UserEntity u "
            + "WHERE u.id IN :ids AND u.showLastSeen = true AND u.lastSeenAt IS NOT NULL")
    java.util.List<UserPresenceView> findPresenceByIds(@Param("ids") java.util.Collection<UUID> ids);

    /**
     * Envois menés à bien par un utilisateur (FLUTTER-NV) : colis livrés ({@code COMPLETED})
     * dont il était l'expéditeur ou le voyageur. Une seule requête agrégée ; un colis compte
     * une fois, l'expéditeur ne pouvant pas transporter son propre colis.
     */
    @Query(value = """
            SELECT COUNT(*)
            FROM bids b
            JOIN announcements a ON a.id = b.announcement_id
            WHERE b.status = 'COMPLETED'
              AND b.deleted_at IS NULL
              AND (b.sender_id = :userId OR a.traveler_id = :userId)
            """, nativeQuery = true)
    long countCompletedShipments(@Param("userId") UUID userId);

    /** Requête de {@link #travelerDecisionDelay}, exposée pour son test sur PostgreSQL réel. */
    String TRAVELER_DECISION_DELAY_SQL = """
            SELECT percentile_cont(0.5) WITHIN GROUP (ORDER BY
                       EXTRACT(EPOCH FROM (al.created_at
                           - COALESCE(b.pending_since, b.created_at))) / 60.0)
                       AS "medianMinutes",
                   COUNT(*) AS "decisions"
            FROM audit_log al
            JOIN bids b ON b.id = al.entity_id
            JOIN announcements a ON a.id = b.announcement_id
            WHERE al.entity_type = 'BID'
              AND al.action IN ('BID_ACCEPTED', 'BID_REJECTED')
              AND al.actor_id = :travelerId
              AND a.traveler_id = :travelerId
              AND al.created_at >= :since
            """;

    /** Délai médian (minutes) entre l'arrivée d'une demande et la décision du voyageur. */
    interface DecisionDelayStats {
        Double getMedianMinutes();
        Long getDecisions();
    }

    /**
     * Temps de réponse mesuré d'un voyageur (FLUTTER-4H) : décisions explicites
     * (acceptation, refus) qu'il a prises sur les demandes de ses trajets depuis
     * {@code since}, horodatées par audit_log. Départ du chrono : l'entrée dans sa
     * file ({@code pending_since}, sinon la création de la demande).
     */
    @Query(value = TRAVELER_DECISION_DELAY_SQL, nativeQuery = true)
    DecisionDelayStats travelerDecisionDelay(@Param("travelerId") UUID travelerId,
                                              @Param("since") java.time.OffsetDateTime since);

    /**
     * Rapprochement R2 : avatars, comptes supprimés logiquement compris (délai de grâce avant
     * finalisation). Requête native pour ignorer {@code @Where(deleted_at IS NULL)}.
     */
    @Query(value = "SELECT avatar_url FROM users WHERE avatar_url LIKE CONCAT(:prefix, '%') "
            + "OR avatar_url LIKE CONCAT('%/', :prefix, '%')", nativeQuery = true)
    List<String> findAvatarValuesMatchingIncludingDeleted(@Param("prefix") String prefix);

    /**
     * Incrémente {@code total_deliveries} en base, sans lecture préalable : deux livraisons
     * confirmées en même temps pour le même voyageur comptent toutes les deux (plus de
     * conflit {@code @Version} sur un lire-puis-écrire). {@code versioned} incrémente aussi
     * la colonne {@code version}, pour qu'une écriture concurrente d'une copie périmée du
     * voyageur échoue au lieu d'écraser le compteur. Contexte vidé après coup : le voyageur
     * relu ensuite porte la valeur à jour.
     *
     * @return 1 si le voyageur existe (non supprimé), 0 sinon
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update versioned UserEntity u set u.totalDeliveries = u.totalDeliveries + 1 where u.id = :id")
    int incrementTotalDeliveries(@Param("id") UUID id);

    /** Comptes dont « prénom nom » contient le motif (déjà en minuscules, avec ses %) : recherche de la modération. */
    @Query("SELECT u.id FROM UserEntity u "
            + "WHERE LOWER(CONCAT(COALESCE(u.firstName, ''), ' ', COALESCE(u.lastName, ''))) LIKE :pattern")
    java.util.List<UUID> findIdsByNameLike(@Param("pattern") String pattern,
                                           org.springframework.data.domain.Pageable pageable);
}
