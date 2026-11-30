package com.yadony.api.admin;

import com.yadony.api.admin.dto.AdminCompanyView;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.company.CompanyMemberEntity;
import com.yadony.api.company.CompanyMemberRepository;
import com.yadony.api.company.CompanyMemberRole;
import com.yadony.api.company.CompanyMemberStatus;
import com.yadony.api.company.InviteLinkEntity;
import com.yadony.api.company.InviteLinkRepository;
import com.yadony.api.company.StoreEntity;
import com.yadony.api.company.StoreRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Lecture admin des magasins, de l'équipe et des liens d'invitation d'une société (fiche utilisateur). Montre ce qui
 * existe quel que soit le drapeau {@code yadony.company.stores.enabled} : l'admin doit voir les données même quand
 * les écrans sont éteints. Trois requêtes pour la société plus une pour les noms des membres, jamais une par ligne.
 */
@Service
public class AdminCompanyViewService {

    /** Équipe visible : invités, à confirmer, acceptés. Les refus, retraits et départs sont de l'histoire. */
    private static final Set<CompanyMemberStatus> LIVE_STATUSES = EnumSet.of(
            CompanyMemberStatus.INVITED, CompanyMemberStatus.PENDING_CONFIRMATION, CompanyMemberStatus.ACCEPTED);

    private final StoreRepository storeRepository;
    private final CompanyMemberRepository memberRepository;
    private final InviteLinkRepository inviteLinkRepository;
    private final UserRepository userRepository;
    private final Clock clock;

    public AdminCompanyViewService(StoreRepository storeRepository, CompanyMemberRepository memberRepository,
                                   InviteLinkRepository inviteLinkRepository, UserRepository userRepository,
                                   Clock clock) {
        this.storeRepository = storeRepository;
        this.memberRepository = memberRepository;
        this.inviteLinkRepository = inviteLinkRepository;
        this.userRepository = userRepository;
        this.clock = clock;
    }

    /** La vue de la société, ou {@code null} quand le compte n'a ni magasin, ni équipe, ni lien actif. */
    @Transactional(readOnly = true)
    public AdminCompanyView viewOf(UUID companyId) {
        List<StoreEntity> stores = storeRepository.findByCompanyIdOrderByNameAsc(companyId);
        List<CompanyMemberEntity> members =
                memberRepository.findByCompanyIdAndStatusInOrderByInvitedAtDesc(companyId, LIVE_STATUSES);
        List<InviteLinkEntity> links = inviteLinkRepository
                .findByCompanyIdAndUsedAtIsNullAndRevokedAtIsNullAndExpiresAtAfterOrderByCreatedAtDesc(
                        companyId, OffsetDateTime.now(clock).withOffsetSameInstant(ZoneOffset.UTC));
        if (stores.isEmpty() && members.isEmpty() && links.isEmpty()) {
            return null;
        }

        Map<UUID, String> storeNames = stores.stream()
                .collect(Collectors.toMap(StoreEntity::getId, StoreEntity::getName));
        Map<UUID, Long> keepersByStore = members.stream()
                .filter(m -> m.getRole() == CompanyMemberRole.STOREKEEPER && m.getStoreId() != null
                        && m.getStatus() == CompanyMemberStatus.ACCEPTED)
                .collect(Collectors.groupingBy(CompanyMemberEntity::getStoreId, Collectors.counting()));
        Map<UUID, String> memberNames = new HashMap<>();
        if (!members.isEmpty()) {
            userRepository.findAllById(members.stream().map(CompanyMemberEntity::getMemberId).toList())
                    .forEach(u -> memberNames.put(u.getId(), u.adminDisplayName()));
        }

        return new AdminCompanyView(
                stores.stream().map(s -> new AdminCompanyView.StoreView(s.getId(), s.getName(), s.getAddressLabel(),
                        s.getCity(), s.getCountry(), s.getStatus().name(), s.getPhoneE164(),
                        keepersByStore.getOrDefault(s.getId(), 0L))).toList(),
                members.stream().map(m -> new AdminCompanyView.MemberView(m.getMemberId(),
                        memberNames.get(m.getMemberId()), m.getRole().name(), m.getStatus().name(), m.getStoreId(),
                        m.getStoreId() == null ? null : storeNames.get(m.getStoreId()), m.getInvitedAt(),
                        m.getRespondedAt())).toList(),
                links.stream().map(l -> new AdminCompanyView.InviteLinkView(l.getId(), l.getRole().name(),
                        l.getStoreId(), l.getStoreId() == null ? null : storeNames.get(l.getStoreId()),
                        l.getCreatedAt() == null ? null : l.getCreatedAt().atOffset(ZoneOffset.UTC),
                        l.getExpiresAt())).toList());
    }
}
