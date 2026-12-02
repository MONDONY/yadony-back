package com.yadony.api.company;

import java.util.Collections;
import java.util.EnumSet;
import java.util.Set;

public enum CompanyMemberStatus {
    INVITED, PENDING_CONFIRMATION, ACCEPTED, REFUSED, REMOVED, LEFT;

    /** Liens vivants (équipe visible) : invités, à confirmer, acceptés. Refus, retraits et départs sont de l'histoire. */
    public static final Set<CompanyMemberStatus> LIVE =
            Collections.unmodifiableSet(EnumSet.of(INVITED, PENDING_CONFIRMATION, ACCEPTED));
}
