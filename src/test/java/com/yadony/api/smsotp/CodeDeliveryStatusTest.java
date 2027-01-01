package com.yadony.api.smsotp;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class CodeDeliveryStatusTest {

    @Test
    void unAvisNeFaitJamaisReculer() {
        assertThat(CodeDeliveryStatus.DELIVERED.replaceable()).contains(CodeDeliveryStatus.SENT);
        assertThat(CodeDeliveryStatus.READ.replaceable()).contains(CodeDeliveryStatus.SENT, CodeDeliveryStatus.DELIVERED);
        assertThat(CodeDeliveryStatus.FAILED.replaceable()).contains(CodeDeliveryStatus.SENT);
        assertThat(CodeDeliveryStatus.SENT.replaceable()).containsExactly(CodeDeliveryStatus.SENT);
        assertThat(CodeDeliveryStatus.DELIVERED.replaceable()).doesNotContain(CodeDeliveryStatus.READ);
        assertThat(CodeDeliveryStatus.FAILED.replaceable()).doesNotContain(CodeDeliveryStatus.DELIVERED);
    }

    @Test
    void statutsDeMeta() {
        assertThat(CodeDeliveryStatus.fromMeta("delivered")).contains(CodeDeliveryStatus.DELIVERED);
        assertThat(CodeDeliveryStatus.fromMeta("failed")).contains(CodeDeliveryStatus.FAILED);
        assertThat(CodeDeliveryStatus.fromMeta("played")).isEmpty();
        assertThat(CodeDeliveryStatus.fromMeta("")).isEmpty();
        assertThat(CodeDeliveryStatus.fromMeta(null)).isEmpty();
    }
}
