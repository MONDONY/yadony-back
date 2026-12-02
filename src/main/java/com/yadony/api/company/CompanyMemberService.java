package com.yadony.api.company;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.addressbook.invitation.UsernameLookupService;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.BlockVisibility;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.common.i18n.Messages;
import com.yadony.api.company.dto.CompanyMemberResponse;
import com.yadony.api.company.dto.InvitationResponse;
import com.yadony.api.company.dto.MembershipResponse;
import com.yadony.api.company.events.CompanyMemberRemovedEvent;
import com.yadony.api.notifications.NotificationCaps;
import com.yadony.api.notifications.NotificationDispatcher;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Équipe d'une société : elle invite un voyageur ou un magasinier (rattaché à l'un de ses magasins) par son
 * identifiant, la personne accepte ou refuse, l'un ou l'autre peut ensuite mettre fin au lien. Une personne peut être
 * voyageur ET magasinier de la même société (deux liens), jamais deux fois le même rôle. Le KYC n'est vérifié ni ici
 * (accepter une invitation par identifiant ne l'exige pas) ni à la confirmation, mais à l'affectation du porteur et
 * à chaque geste du magasinier. Un lien {@code PENDING_CONFIRMATION} (accepté par un lien d'invitation) attend la
 * confirmation de la société et ne donne aucun droit.
 */
@Service
public class CompanyMemberService {


    /**
     * Statuts où la société voit le prénom du membre : il a lui-même choisi de la rejoindre (accepté, ou lien
     * d'invitation accepté en attente de confirmation, écran 4). Une simple invitation ne le montre pas.
     */
    private static final Set<CompanyMemberStatus> NAMED =
            Set.of(CompanyMemberStatus.PENDING_CONFIRMATION, CompanyMemberStatus.ACCEPTED);

    static final Set<CompanyMemberStatus> ENDED =
            Set.of(CompanyMemberStatus.REFUSED, CompanyMemberStatus.LEFT, CompanyMemberStatus.REMOVED);

    private final CompanyMemberRepository repository;
    private final UserRepository users;
    private final CompanyPolicy policy;
    private final UsernameLookupService lookup;
    private final NotificationDispatcher notifications;
    private final AuditService audit;
    private final ApplicationEventPublisher events;
    private final Clock clock;
    private final CompanyProperties properties;
    private final BlockVisibility blocks;
    private final StoreService storeService;
    private final StoreRepository storeRepository;

    public CompanyMemberService(CompanyMemberRepository repository, UserRepository users, CompanyPolicy policy,
                                UsernameLookupService lookup, NotificationDispatcher notifications, AuditService audit,
                                ApplicationEventPublisher events, Clock clock,
                                CompanyProperties properties, BlockVisibility blocks,
                                StoreService storeService, StoreRepository storeRepository) {
        this.repository = repository;
        this.users = users;
        this.policy = policy;
        this.lookup = lookup;
        this.notifications = notifications;
        this.audit = audit;
        this.events = events;
        this.clock = clock;
        this.properties = properties;
        this.blocks = blocks;
        this.storeService = storeService;
        this.storeRepository = storeRepository;
    }

    /**
     * Invite par identifiant, avec le rôle ({@code null} : voyageur). Un magasinier porte le magasin ACTIVE de la
     * société (404 {@code store-not-found} sinon) ; un voyageur n'en porte pas.
     */
    @Transactional
    public CompanyMemberResponse invite(UUID companyId, String username, CompanyMemberRole roleOrNull,
                                        UUID storeIdOrNull) {
        CompanyMemberRole role = roleOrNull == null ? CompanyMemberRole.TRAVELER : roleOrNull;
        UserEntity company = users.findById(companyId).orElseThrow(CompanyMemberService::notFound);
        if (!policy.isCompany(company)) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "company-required",
                    "problem.company-required");
        }
        StoreEntity store = requireStoreMatchingRole(companyId, role, storeIdOrNull);
        // Même protection que les autres recherches par identifiant : plafond horaire, format, blocages
        // (inconnu, bloqué et mal formé donnent la même réponse 404).
        lookup.beginLookup(companyId, username);
        UserEntity member = lookup.resolveVisible(company, username).orElseThrow(UsernameLookupService::notFound);
        if (member.getId().equals(companyId)) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "company-member-self",
                    "problem.company-member-self");
        }
        if (repository.existsByCompanyIdAndMemberIdAndRoleAndStatusIn(companyId, member.getId(), role,
                CompanyMemberStatus.LIVE)) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "company-member-exists",
                    "problem.company-member-exists");
        }
        requireNoCooldown(companyId, member.getId(), role);
        if (repository.countByCompanyIdAndStatus(companyId, CompanyMemberStatus.INVITED)
                >= properties.maxPendingInvitations()) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "company-invitation-limit",
                    "problem.company-invitation-limit", properties.maxPendingInvitations());
        }
        CompanyMemberEntity link;
        try {
            link = repository.saveAndFlush(new CompanyMemberEntity(companyId, member.getId(),
                    OffsetDateTime.now(clock), role, store == null ? null : store.getId()));
        } catch (DataIntegrityViolationException race) {
            // Deux invitations simultanées : l'index unique partiel a tranché.
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "company-member-exists",
                    "problem.company-member-exists");
        }
        Map<String, Object> payload = new HashMap<>();
        payload.put("memberId", member.getId().toString());
        payload.put("role", role.name());
        if (store != null) {
            payload.put("storeId", store.getId().toString());
        }
        audit.log("COMPANY_MEMBER", link.getId(), "COMPANY_MEMBER_INVITED", companyId, payload);
        Messages m = notifications.messagesFor(member.getId());
        notifications.notifyUser(member.getId(), m.get("notification.company-invitation.title"),
                store == null ? m.get("notification.company-invitation.body", companyName(company))
                        : m.get("notification.company-invitation-storekeeper.body", companyName(company),
                                NotificationCaps.truncateAtWord(store.getName(), 20)),
                Map.of("type", "COMPANY_INVITATION", "linkId", link.getId().toString()));
        return toMemberResponse(link, member, store == null ? null : store.getName());
    }

    /**
     * Le magasin doit accompagner le rôle : obligatoire (422) pour un magasinier, interdit (422) pour un voyageur ;
     * celui d'un magasinier est un magasin ACTIVE de la même société (404 sinon, comme un magasin inconnu).
     */
    private StoreEntity requireStoreMatchingRole(UUID companyId, CompanyMemberRole role, UUID storeId) {
        return storeMatchingRole(storeService, companyId, role, storeId);
    }

    /** Règle unique du magasin selon le rôle, partagée avec les liens d'invitation ({@code InviteLinkService}). */
    static StoreEntity storeMatchingRole(StoreService storeService, UUID companyId, CompanyMemberRole role,
                                         UUID storeId) {
        if (role == CompanyMemberRole.TRAVELER) {
            if (storeId != null) {
                throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY,
                        "store-not-allowed-for-traveler", "problem.store-not-allowed-for-traveler");
            }
            return null;
        }
        if (storeId == null) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY,
                    "store-required-for-storekeeper", "problem.store-required-for-storekeeper");
        }
        return storeService.findActiveOwned(companyId, storeId);
    }

    /**
     * Une personne a accepté un lien d'invitation de la société : crée son lien d'équipe en
     * {@code PENDING_CONFIRMATION} (aucun droit tant que la société n'a pas confirmé), audite et prévient la société
     * avec le prénom et l'initiale (écran 4). Un lien vivant du même rôle existe déjà : 409
     * {@code company-member-exists} (aussi quand l'index unique tranche une course). Les contrôles du lien
     * (validité, KYC, soi-même, blocage) sont faits par {@code InviteLinkService} avant l'appel.
     */
    @Transactional
    public CompanyMemberEntity createPendingFromInviteLink(UUID companyId, UUID memberId, CompanyMemberRole role,
                                                           UUID storeIdOrNull, UUID inviteLinkId) {
        if (repository.existsByCompanyIdAndMemberIdAndRoleAndStatusIn(companyId, memberId, role,
                CompanyMemberStatus.LIVE)) {
            throw memberExists();
        }
        OffsetDateTime now = OffsetDateTime.now(clock);
        CompanyMemberEntity link = new CompanyMemberEntity(companyId, memberId, now, role, storeIdOrNull);
        link.moveTo(CompanyMemberStatus.PENDING_CONFIRMATION, now);
        try {
            link = repository.saveAndFlush(link);
        } catch (DataIntegrityViolationException race) {
            throw memberExists();
        }
        Map<String, Object> payload = new HashMap<>();
        payload.put("companyId", companyId.toString());
        payload.put("role", role.name());
        payload.put("inviteLinkId", inviteLinkId.toString());
        if (storeIdOrNull != null) {
            payload.put("storeId", storeIdOrNull.toString());
        }
        audit.log("COMPANY_MEMBER", link.getId(), "COMPANY_MEMBER_JOIN_REQUESTED", memberId, payload);
        String who = users.findById(memberId).map(CompanyMemberService::shortPersonName).orElse("?");
        Messages m = notifications.messagesFor(companyId);
        notifications.notifyUser(companyId, m.get("notification.company-invite-link-accepted.title"),
                m.get("notification.company-invite-link-accepted.body", who),
                Map.of("type", "COMPANY_INVITE_LINK_ACCEPTED", "linkId", link.getId().toString()));
        return link;
    }

    /**
     * Prénom et initiale (« Awa S. »), sinon l'identifiant ({@link UserEntity#publicDisplayName()}) ; 20 caractères
     * au plus pour tenir dans le push.
     */
    private static String shortPersonName(UserEntity user) {
        return NotificationCaps.truncateAtWord(user.publicDisplayName(), 20);
    }

    private static YadonyBusinessException memberExists() {
        return YadonyBusinessException.localized(HttpStatus.CONFLICT, "company-member-exists",
                "problem.company-member-exists");
    }

    /** Change le magasin d'un magasinier de la société (audité). Un voyageur n'a pas de magasin : 422. */
    @Transactional
    public CompanyMemberResponse changeStore(UUID companyId, UUID linkId, UUID storeId) {
        CompanyMemberEntity link = ownedByCompany(companyId, linkId);
        if (!CompanyMemberStatus.LIVE.contains(link.getStatus())) {
            throw notFound();
        }
        if (link.getRole() != CompanyMemberRole.STOREKEEPER) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY,
                    "store-not-allowed-for-traveler", "problem.store-not-allowed-for-traveler");
        }
        if (storeId == null) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY,
                    "store-required-for-storekeeper", "problem.store-required-for-storekeeper");
        }
        StoreEntity store = storeService.findActiveOwned(companyId, storeId);
        UUID previous = link.getStoreId();
        if (!store.getId().equals(previous)) {
            link.changeStore(store.getId());
            repository.save(link);
            audit.log("COMPANY_MEMBER", linkId, "COMPANY_MEMBER_STORE_CHANGED", companyId,
                    Map.of("memberId", link.getMemberId().toString(), "fromStoreId", String.valueOf(previous),
                            "toStoreId", store.getId().toString()));
        }
        return toMemberResponse(link, users.findById(link.getMemberId()).orElse(null), store.getName());
    }

    /** La société confirme un lien en attente (accepté via un lien d'invitation) : il devient ACCEPTED. */
    @Transactional
    public void confirm(UUID companyId, UUID linkId) {
        decide(companyId, linkId, CompanyMemberStatus.ACCEPTED, "COMPANY_MEMBER_CONFIRMED",
                "notification.company-member-confirmed", "COMPANY_MEMBER_CONFIRMED");
    }

    /** La société refuse un lien en attente : il devient REFUSED (même délai avant réinvitation qu'un refus). */
    @Transactional
    public void reject(UUID companyId, UUID linkId) {
        decide(companyId, linkId, CompanyMemberStatus.REFUSED, "COMPANY_MEMBER_REJECTED",
                "notification.company-member-rejected", "COMPANY_MEMBER_REJECTED");
    }

    private void decide(UUID companyId, UUID linkId, CompanyMemberStatus target, String auditAction,
                        String messageKey, String notificationType) {
        CompanyMemberEntity link = ownedByCompany(companyId, linkId);
        if (blockedEitherWay(companyId, link.getMemberId())) {
            throw notFound();
        }
        requireStatus(link, CompanyMemberStatus.PENDING_CONFIRMATION);
        if (target == CompanyMemberStatus.ACCEPTED) {
            requireActiveStoreOfStorekeeper(link);
        }
        link.moveTo(target, OffsetDateTime.now(clock));
        repository.save(link);
        audit.log("COMPANY_MEMBER", linkId, auditAction, companyId,
                Map.of("memberId", link.getMemberId().toString(), "role", link.getRole().name()));
        String who = users.findById(companyId).map(CompanyMemberService::companyName).orElse("?");
        Messages m = notifications.messagesFor(link.getMemberId());
        notifications.notifyUser(link.getMemberId(), m.get(messageKey + ".title"), m.get(messageKey + ".body", who),
                Map.of("type", notificationType, "linkId", linkId.toString()));
    }

    /**
     * Confirmer un magasinier exige son magasin ACTIVE (revue finale, point 7) : un lien accepté par lien d'invitation
     * pendant l'archivage du magasin ne doit pas devenir un magasinier d'un magasin archivé. 409
     * {@code store-not-active} ; le lien reste en attente, la société peut changer son magasin puis confirmer, ou le
     * refuser.
     */
    private void requireActiveStoreOfStorekeeper(CompanyMemberEntity link) {
        if (link.getRole() != CompanyMemberRole.STOREKEEPER) {
            return;
        }
        boolean active = link.getStoreId() != null && storeRepository.findById(link.getStoreId())
                .filter(st -> st.getStatus() == StoreStatus.ACTIVE && st.getCompanyId().equals(link.getCompanyId()))
                .isPresent();
        if (!active) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "store-not-active",
                    "problem.store-not-active");
        }
    }

    @Transactional
    public void respond(UUID memberId, UUID linkId, boolean accept) {
        CompanyMemberEntity link = ownedByMember(memberId, linkId);
        if (blockedEitherWay(memberId, link.getCompanyId())) {
            throw notFound();
        }
        requireStatus(link, CompanyMemberStatus.INVITED);
        link.moveTo(accept ? CompanyMemberStatus.ACCEPTED : CompanyMemberStatus.REFUSED, OffsetDateTime.now(clock));
        repository.save(link);
        audit.log("COMPANY_MEMBER", linkId, accept ? "COMPANY_MEMBER_ACCEPTED" : "COMPANY_MEMBER_REFUSED", memberId,
                Map.of("companyId", link.getCompanyId().toString(), "role", link.getRole().name()));
        String who = users.findById(memberId).map(u -> NotificationCaps.truncateAtWord(u.getUsername(), 20)).orElse("?");
        Messages m = notifications.messagesFor(link.getCompanyId());
        String key = (accept ? "notification.company-invitation-accepted" : "notification.company-invitation-refused")
                + (link.getRole() == CompanyMemberRole.STOREKEEPER ? "-storekeeper" : "");
        notifications.notifyUser(link.getCompanyId(), m.get(key + ".title"), m.get(key + ".body", who),
                Map.of("type", accept ? "COMPANY_INVITATION_ACCEPTED" : "COMPANY_INVITATION_REFUSED",
                        "linkId", linkId.toString()));
    }

    /** Retrait d'un voyageur (ou annulation d'une invitation) par la société. */
    @Transactional
    public void remove(UUID companyId, UUID linkId) {
        end(ownedByCompany(companyId, linkId), CompanyMemberStatus.REMOVED, "COMPANY_MEMBER_REMOVED", companyId);
    }

    /** Départ du voyageur de l'équipe d'une société. */
    @Transactional
    public void leave(UUID memberId, UUID linkId) {
        CompanyMemberEntity link = ownedByMember(memberId, linkId);
        end(link, CompanyMemberStatus.LEFT, "COMPANY_MEMBER_LEFT", memberId);
    }

    /**
     * Voyageur accepté de cette société : le seul lien qui permet d'être porteur d'un trajet. Un magasinier seul
     * n'en est pas un.
     */
    @Transactional(readOnly = true)
    public boolean isAcceptedMember(UUID companyId, UUID memberId) {
        return isAcceptedMember(companyId, memberId, CompanyMemberRole.TRAVELER);
    }

    @Transactional(readOnly = true)
    public boolean isAcceptedMember(UUID companyId, UUID memberId, CompanyMemberRole role) {
        return repository.existsByCompanyIdAndMemberIdAndRoleAndStatus(companyId, memberId, role,
                CompanyMemberStatus.ACCEPTED);
    }

    /** Appartenances acceptées de cette personne : société, rôle et, pour un magasinier, son magasin actif. */
    @Transactional(readOnly = true)
    public List<MembershipResponse> membershipsOf(UUID memberId) {
        List<CompanyMemberEntity> links = repository
                .findByMemberIdAndStatusOrderByInvitedAtDesc(memberId, CompanyMemberStatus.ACCEPTED).stream()
                .filter(this::visibleWithFlag).filter(l -> !blockedEitherWay(memberId, l.getCompanyId())).toList();
        Map<UUID, StoreEntity> stores = storesOf(links);
        return links.stream()
                .filter(l -> l.getRole() == CompanyMemberRole.TRAVELER
                        || stores.get(l.getStoreId()) != null && stores.get(l.getStoreId()).getStatus() == StoreStatus.ACTIVE)
                .map(l -> new MembershipResponse(l.getId(), l.getCompanyId(),
                        users.findById(l.getCompanyId()).map(CompanyMemberService::companyName).orElse(null),
                        l.getRole().name(), l.getStoreId(),
                        l.getStoreId() == null ? null : stores.get(l.getStoreId()).getName()))
                .toList();
    }

    /**
     * Le magasin est archivé : ses magasiniers (invités, en attente ou acceptés) sont retirés. Aucun événement
     * « membre retiré » : il détache les porteurs de trajets, et un magasinier n'en est pas un.
     */
    @Transactional
    public void removeStorekeepersOfArchivedStore(UUID companyId, UUID storeId) {
        String storeName = storeRepository.findById(storeId).map(StoreEntity::getName).orElse("?");
        for (CompanyMemberEntity link : repository.findByStoreIdAndRoleAndStatusIn(storeId,
                CompanyMemberRole.STOREKEEPER, CompanyMemberStatus.LIVE)) {
            if (!link.getCompanyId().equals(companyId)) {
                continue;
            }
            boolean wasAccepted = link.getStatus() == CompanyMemberStatus.ACCEPTED;
            link.moveTo(CompanyMemberStatus.REMOVED, OffsetDateTime.now(clock));
            repository.save(link);
            audit.log("COMPANY_MEMBER", link.getId(), "COMPANY_MEMBER_REMOVED", companyId,
                    Map.of("companyId", companyId.toString(), "memberId", link.getMemberId().toString(),
                            "role", link.getRole().name(), "cause", "STORE_ARCHIVED"));
            // Seul un magasinier accepté perd un rôle : une invitation ou une demande en attente disparaît sans message.
            if (!wasAccepted) {
                continue;
            }
            Messages m = notifications.messagesFor(link.getMemberId());
            notifications.notifyUser(link.getMemberId(), m.get("notification.store-archived.title"),
                    m.get("notification.store-archived.body", NotificationCaps.truncateAtWord(storeName, 20)),
                    Map.of("type", "COMPANY_STORE_ARCHIVED", "linkId", link.getId().toString()));
        }
    }

    @Transactional(readOnly = true)
    public List<CompanyMemberResponse> listForCompany(UUID companyId) {
        List<CompanyMemberEntity> links = repository.findByCompanyIdAndStatusInOrderByInvitedAtDesc(companyId,
                        CompanyMemberStatus.LIVE)
                .stream().filter(this::visibleWithFlag).filter(l -> !blockedEitherWay(companyId, l.getMemberId())).toList();
        Map<UUID, StoreEntity> stores = storesOf(links);
        return links.stream()
                .map(l -> toMemberResponse(l, users.findById(l.getMemberId()).orElse(null),
                        storeName(stores, l.getStoreId())))
                .toList();
    }

    @Transactional(readOnly = true)
    public List<InvitationResponse> invitationsFor(UUID memberId) {
        List<CompanyMemberEntity> links = repository.findByMemberIdAndStatusOrderByInvitedAtDesc(memberId,
                        CompanyMemberStatus.INVITED).stream()
                .filter(this::visibleWithFlag)
                .filter(l -> !blockedEitherWay(memberId, l.getCompanyId()))
                .toList();
        Map<UUID, StoreEntity> stores = storesOf(links);
        return links.stream()
                .map(l -> new InvitationResponse(l.getId(), l.getCompanyId(),
                        users.findById(l.getCompanyId()).map(CompanyMemberService::companyName).orElse(null),
                        l.getStatus().name(), l.getInvitedAt(), l.getRole().name(), storeName(stores, l.getStoreId())))
                .toList();
    }

    /** Nom d'un magasin lu par {@link #storesById} ; {@code null} sans magasin ou magasin introuvable. */
    static String storeName(Map<UUID, StoreEntity> stores, UUID storeId) {
        StoreEntity store = storeId == null ? null : stores.get(storeId);
        return store == null ? null : store.getName();
    }

    private void end(CompanyMemberEntity link, CompanyMemberStatus target, String action, UUID actorId) {
        if (!CompanyMemberStatus.LIVE.contains(link.getStatus())) {
            throw notFound();
        }
        link.moveTo(target, OffsetDateTime.now(clock));
        repository.save(link);
        audit.log("COMPANY_MEMBER", link.getId(), action, actorId,
                Map.of("companyId", link.getCompanyId().toString(), "memberId", link.getMemberId().toString()));
        // Seul un voyageur peut porter un trajet : retirer un magasinier ne détache personne.
        if (link.getRole() == CompanyMemberRole.TRAVELER) {
            events.publishEvent(new CompanyMemberRemovedEvent(link.getCompanyId(), link.getMemberId()));
        }
    }

    /**
     * Drapeau des magasins éteint (cas réel : allumé puis éteint) : les liens magasinier disparaissent des lectures,
     * plutôt que de montrer un rôle sans magasin.
     */
    private boolean visibleWithFlag(CompanyMemberEntity link) {
        return link.getRole() == CompanyMemberRole.TRAVELER || properties.storesEnabled();
    }

    private CompanyMemberEntity ownedByCompany(UUID companyId, UUID linkId) {
        return repository.findById(linkId).filter(l -> l.getCompanyId().equals(companyId))
                .orElseThrow(CompanyMemberService::notFound);
    }

    /** Magasins des liens donnés, par identifiant (une seule requête). */
    private Map<UUID, StoreEntity> storesOf(Collection<CompanyMemberEntity> links) {
        return storesById(storeRepository, links.stream().map(CompanyMemberEntity::getStoreId).toList());
    }

    /** Magasins par identifiant, en une seule requête ; identifiants nuls ignorés, aucune requête sans identifiant. */
    static Map<UUID, StoreEntity> storesById(StoreRepository storeRepository, Collection<UUID> storeIds) {
        Set<UUID> ids = new HashSet<>();
        storeIds.forEach(id -> {
            if (id != null) {
                ids.add(id);
            }
        });
        if (ids.isEmpty()) {
            return Map.of();
        }
        return storeRepository.findAllById(ids).stream()
                .collect(Collectors.toMap(StoreEntity::getId, Function.identity(), (a, b) -> a));
    }

    private CompanyMemberEntity ownedByMember(UUID memberId, UUID linkId) {
        CompanyMemberEntity link = repository.findById(linkId).orElseThrow(CompanyMemberService::notFound);
        if (!link.getMemberId().equals(memberId)) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "company-member-forbidden",
                    "problem.company-member-forbidden");
        }
        return link;
    }

    private boolean blockedEitherWay(UUID a, UUID b) {
        return blockedEitherWay(blocks, a, b);
    }

    /**
     * Un blocage, dans un sens ou dans l'autre, rend la paire société / voyageur invisible l'une pour l'autre :
     * règle unique de l'équipe et de l'affectation du porteur.
     */
    static boolean blockedEitherWay(BlockVisibility blocks, UUID a, UUID b) {
        return blocks.isHidden(a, b) || blocks.isHidden(b, a);
    }

    /** Après un refus, un départ ou un retrait, la même société attend avant de réinviter le même voyageur. */
    private void requireNoCooldown(UUID companyId, UUID memberId, CompanyMemberRole role) {
        repository.findFirstByCompanyIdAndMemberIdAndRoleAndStatusInOrderByRespondedAtDesc(companyId, memberId, role,
                        ENDED)
                .map(CompanyMemberEntity::getRespondedAt)
                .filter(at -> at != null
                        && at.plusDays(properties.invitationCooldownDays()).isAfter(OffsetDateTime.now(clock)))
                .ifPresent(at -> {
                    throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "company-invitation-cooldown",
                            "problem.company-invitation-cooldown", properties.invitationCooldownDays());
                });
    }

    private static void requireStatus(CompanyMemberEntity link, CompanyMemberStatus expected) {
        if (link.getStatus() != expected) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "company-member-state",
                    "problem.company-member-state");
        }
    }

    private CompanyMemberResponse toMemberResponse(CompanyMemberEntity l, UserEntity member, String storeName) {
        return new CompanyMemberResponse(l.getId(), l.getMemberId(),
                member == null ? null : member.getUsername(), member == null || !NAMED.contains(l.getStatus()) ? null : member.getFirstName(),
                l.getStatus().name(), l.getInvitedAt(), l.getRespondedAt(), l.getRole().name(), l.getStoreId(),
                storeName);
    }

    private static String companyName(UserEntity company) {
        return NotificationCaps.truncateAtWord(CompanyPolicy.companyName(company, company.getUsername()), 20);
    }

    private static YadonyBusinessException notFound() {
        return YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "company-member-not-found",
                "problem.company-member-not-found");
    }
}
