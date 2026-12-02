package com.yadony.api.tracking;

/** Issue d'un colis dans un lot du suivi (« Remettre les colis », « Je suis arrivé ») : voir {@link TripParcelBatch}. */
enum BatchOutcome { DONE, ALREADY_DONE, SKIPPED }
