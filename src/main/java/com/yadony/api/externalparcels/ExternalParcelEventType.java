package com.yadony.api.externalparcels;

/** Type d'une ligne d'historique ; la liste est fermée par {@code chk_external_parcel_events_type} (V421). */
public enum ExternalParcelEventType {
    CREATED,
    HANDED_TO_TRAVELER,
    ARRIVED,
    DELIVERED,
    RETURNED,
    CANCELLED
}
