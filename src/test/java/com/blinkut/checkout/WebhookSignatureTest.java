package com.blinkut.checkout;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class WebhookSignatureTest {
    @Test
    void verifiesRawBodyAndRejectsTampering() {
        WebhookSignature signatures = new WebhookSignature("test-secret");
        byte[] body = "{\"status\":\"SUCCEEDED\"}".getBytes(StandardCharsets.UTF_8);
        String signature = signatures.sign(body);
        assertThat(signatures.valid(signature, body)).isTrue();
        assertThat(signatures.valid(signature, "{}".getBytes(StandardCharsets.UTF_8))).isFalse();
        assertThat(signatures.valid(null, body)).isFalse();
        assertThat(signatures.valid("t=1,v1=" + "0".repeat(64), body)).isFalse();
    }
}
