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
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Équipe « Mes voyageurs » : une société invite un voyageur par son identifiant, le voyageur accepte ou refuse,
 * l'un ou l'autre peut ensuite mettre fin au lien. Le KYC du voyageur n'est pas vérifié ici mais à l'affectation.
 */
@Service
public class CompanyMemberService {

    static final Set<CompanyMemberStatus> LIVE = Set.of(CompanyMemberStatus.INVITED, CompanyMemberStatus.ACCEPTED);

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

    public CompanyMemberService(CompanyMemberRepository repository, UserRepository users, CompanyPolicy policy,
                                UsernameLookupService lookup, NotificationDispatcher notifications, AuditService audit,
                                ApplicationEventPublisher events, Clock clock,
                                CompanyProperties properties, BlockVisibility blocks) {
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
    }

    @Transactional
    public CompanyMemberResponse invite(UUID companyId, String username) {
        UserEntity company = users.findById(companyId).orElseThrow(CompanyMemberService::notFound);
        if (!policy.isCompany(company)) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "company-required",
                    "problem.company-required");
        }
        // Même protection que les autres recherches par identifiant : plafond horaire, format, blocages
        // (inconnu, bloqué et mal formé donnent la même réponse 404).
        lookup.beginLookup(companyId, username);
        UserEntity member = lookup.resolveVisible(company, username).orElseThrow(UsernameLookupService::notFound);
        if (member.getId().equals(companyId)) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "company-member-self",
                    "problem.company-member-self");
        }
        if (repository.existsByCompanyIdAndMemberIdAndStatusIn(companyId, member.getId(), LIVE)) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "company-member-exists",
                    "problem.company-member-exists");
        }
        requireNoCooldown(companyId, member.getId());
        if (repository.countByCompanyIdAndStatus(companyId, CompanyMemberStatus.INVITED)
                >= properties.maxPendingInvitations()) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "company-invitation-limit",
                    "problem.company-invitation-limit", properties.maxPendingInvitations());
        }
        CompanyMemberEntity link;
        try {
            link = repository.saveAndFlush(
                    new CompanyMemberEntity(companyId, member.getId(), OffsetDateTime.now(clock)));
        } catch (DataIntegrityViolationException race) {
            // Deux invitations simultanées : l'index unique partiel a tranché.
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "company-member-exists",
                    "problem.company-member-exists");
        }
        audit.log("COMPANY_MEMBER", link.getId(), "COMPANY_MEMBER_INVITED", companyId,
                Map.of("memberId", member.getId().toString()));
        Messages m = notifications.messagesFor(member.getId());
        notifications.notifyUser(member.getId(), m.get("notification.company-invitation.title"),
                m.get("notification.company-invitation.body", companyName(company)),
                Map.of("type", "COMPANY_INVITATION", "linkId", link.getId().toString()));
        return toMemberResponse(link, member);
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
                Map.of("companyId", link.getCompanyId().toString()));
        String who = users.findById(memberId).map(u -> NotificationCaps.truncateAtWord(u.getUsername(), 20)).orElse("?");
        Messages m = notifications.messagesFor(link.getCompanyId());
        String key = accept ? "notification.company-invitation-accepted" : "notification.company-invitation-refused";
        notifications.notifyUser(link.getCompanyId(), m.get(key + ".title"), m.get(key + ".body", who),
                Map.of("type", accept ? "COMPANY_INVITATION_ACCEPTED" : "COMPANY_INVITATION_REFUSED",
                        "linkId", linkId.toString()));
    }

    /** Retrait d'un voyageur (ou annulation d'une invitation) par la société. */
    @Transactional
    public void remove(UUID companyId, UUID linkId) {
        CompanyMemberEntity link = repository.findById(linkId)
                .filter(l -> l.getCompanyId().equals(companyId)).orElseThrow(CompanyMemberService::notFound);
        end(link, CompanyMemberStatus.REMOVED, "COMPANY_MEMBER_REMOVED", companyId);
    }

    /** Départ du voyageur de l'équipe d'une société. */
    @Transactional
    public void leave(UUID memberId, UUID linkId) {
        CompanyMemberEntity link = ownedByMember(memberId, linkId);
        end(link, CompanyMemberStatus.LEFT, "COMPANY_MEMBER_LEFT", memberId);
    }

    @Transactional(readOnly = true)
    public boolean isAcceptedMember(UUID companyId, UUID memberId) {
        return repository.existsByCompanyIdAndMemberIdAndStatus(companyId, memberId, CompanyMemberStatus.ACCEPTED);
    }

    @Transactional(readOnly = true)
    public List<CompanyMemberResponse> listForCompany(UUID companyId) {
        return repository.findByCompanyIdAndStatusInOrderByInvitedAtDesc(companyId, LIVE).stream()
                .filter(l -> !blockedEitherWay(companyId, l.getMemberId()))
                .map(l -> toMemberResponse(l, users.findById(l.getMemberId()).orElse(null)))
                .toList();
    }

    @Transactional(readOnly = true)
    public List<InvitationResponse> invitationsFor(UUID memberId) {
        return repository.findByMemberIdAndStatusOrderByInvitedAtDesc(memberId, CompanyMemberStatus.INVITED).stream()
                .filter(l -> !blockedEitherWay(memberId, l.getCompanyId()))
                .map(l -> new InvitationResponse(l.getId(), l.getCompanyId(),
                        users.findById(l.getCompanyId()).map(CompanyMemberService::companyName).orElse(null),
                        l.getStatus().name(), l.getInvitedAt()))
                .toList();
    }

    private void end(CompanyMemberEntity link, CompanyMemberStatus target, String action, UUID actorId) {
        if (!LIVE.contains(link.getStatus())) {
            throw notFound();
        }
        link.moveTo(target, OffsetDateTime.now(clock));
        repository.save(link);
        audit.log("COMPANY_MEMBER", link.getId(), action, actorId,
                Map.of("companyId", link.getCompanyId().toString(), "memberId", link.getMemberId().toString()));
        events.publishEvent(new CompanyMemberRemovedEvent(link.getCompanyId(), link.getMemberId()));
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
    private void requireNoCooldown(UUID companyId, UUID memberId) {
        repository.findFirstByCompanyIdAndMemberIdAndStatusInOrderByRespondedAtDesc(companyId, memberId, ENDED)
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

    private CompanyMemberResponse toMemberResponse(CompanyMemberEntity l, UserEntity member) {
        return new CompanyMemberResponse(l.getId(), l.getMemberId(),
                member == null ? null : member.getUsername(), member == null || l.getStatus() != CompanyMemberStatus.ACCEPTED ? null : member.getFirstName(),
                l.getStatus().name(), l.getInvitedAt(), l.getRespondedAt());
    }

    private static String companyName(UserEntity company) {
        String name = company.getBusinessName();
        String shown = name == null || name.isBlank() ? company.getUsername() : name;
        return NotificationCaps.truncateAtWord(shown, 20);
    }

    private static YadonyBusinessException notFound() {
        return YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "company-member-not-found",
                "problem.company-member-not-found");
    }
}
