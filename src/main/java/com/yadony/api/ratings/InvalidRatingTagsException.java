package com.yadony.api.ratings;

import com.yadony.api.common.YadonyBusinessException;
import org.springframework.http.HttpStatus;

/** Cases d'un avis incohérentes avec le rôle ou les étoiles : 422 {@code rating-tags-invalid}. */
public class InvalidRatingTagsException extends YadonyBusinessException {

    public InvalidRatingTagsException(String messageKey) {
        super(YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "rating-tags-invalid", messageKey));
    }
}
