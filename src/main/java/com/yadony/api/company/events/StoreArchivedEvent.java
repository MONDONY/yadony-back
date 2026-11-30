package com.yadony.api.company.events;

import java.util.UUID;

/** Un magasin vient d'être archivé par sa société (les magasiniers rattachés en seront détachés). */
public record StoreArchivedEvent(UUID companyId, UUID storeId) {}
