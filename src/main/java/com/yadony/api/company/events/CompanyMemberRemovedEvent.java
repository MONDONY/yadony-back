package com.yadony.api.company.events;

import java.util.UUID;

/** Un voyageur ne fait plus partie de l'équipe d'une société (retiré par elle ou parti de lui-même). */
public record CompanyMemberRemovedEvent(UUID companyId, UUID memberId) {}
