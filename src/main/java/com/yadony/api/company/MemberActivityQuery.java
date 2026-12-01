package com.yadony.api.company;

import com.yadony.api.common.PageResponse;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.common.i18n.Messages;
import com.yadony.api.common.i18n.MessagesResolver;
import com.yadony.api.company.dto.MemberActivityResponse;
import com.yadony.api.matching.TransportMode;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

/**
 * Activités d'un membre (écran 11, {@code GET /company/members/{linkId}/activity}) : les étapes du suivi qu'il a faites
 * sur les trajets de la société propriétaire du lien, les plus récentes d'abord, par pages de 100 au plus. Lien
 * inconnu ou d'une autre société : 404 ; lien de magasinier drapeau {@code yadony.company.stores.enabled} éteint :
 * 404, comme le reste des magasins. Un lien terminé (membre retiré ou parti) garde son historique.
 */
@Service
public class MemberActivityQuery {

    static final int MAX_PAGE_SIZE = 100;

    private final CompanyMemberRepository members;
    private final CompanyProperties properties;
    private final MessagesResolver messages;

    public MemberActivityQuery(CompanyMemberRepository members, CompanyProperties properties,
                               MessagesResolver messages) {
        this.members = members;
        this.properties = properties;
        this.messages = messages;
    }

    @Transactional(readOnly = true)
    public PageResponse<MemberActivityResponse> activity(UUID companyId, UUID linkId, int page, int size) {
        CompanyMemberEntity link = members.findById(linkId).filter(l -> l.getCompanyId().equals(companyId))
                .orElseThrow(MemberActivityQuery::notFound);
        if (link.getRole() == CompanyMemberRole.STOREKEEPER && !properties.storesEnabled()) {
            throw notFound();
        }
        PageRequest pageable = PageRequest.of(Math.max(page, 0), Math.min(Math.max(size, 1), MAX_PAGE_SIZE));
        Page<CompanyMemberRepository.MemberActivityRow> rows =
                members.findMemberActivity(companyId, link.getMemberId(), pageable);
        Messages m = messages.forRequest();
        boolean stores = properties.storesEnabled();
        return PageResponse.from(rows.map(r -> toResponse(r, m, stores)));
    }

    private static MemberActivityResponse toResponse(CompanyMemberRepository.MemberActivityRow r, Messages m,
                                                     boolean stores) {
        String storeName = stores ? r.getStoreName() : null;
        return new MemberActivityResponse(r.getBidId(), r.getTrackingNumber(), r.getStep().name(),
                label(r, m, storeName, stores), r.getScannedAt(), storeName);
    }

    /** Mêmes libellés que le suivi du colis (clés {@code tracking.event.*}). */
    private static String label(CompanyMemberRepository.MemberActivityRow r, Messages m, String storeName,
                                boolean stores) {
        boolean departureStore = stores && r.getDepartureStoreId() != null;
        return switch (r.getStep()) {
            case DEPART -> departureStore && storeName != null
                    ? m.get("tracking.event.depart-store", storeName)
                    : m.get(r.getTransportMode() == TransportMode.BOAT ? "tracking.event.depart-boat"
                            : "tracking.event.depart");
            case TRANSIT -> m.get(departureStore ? "tracking.event.transit-store" : "tracking.event.transit");
            case ARRIVEE -> m.get("tracking.event.arrivee");
            case STORE_ARRIVAL -> storeName != null ? m.get("tracking.event.store-arrival", storeName)
                    : m.get("tracking.event.store-arrival-neutral");
        };
    }

    private static YadonyBusinessException notFound() {
        return YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "company-member-not-found",
                "problem.company-member-not-found");
    }
}
