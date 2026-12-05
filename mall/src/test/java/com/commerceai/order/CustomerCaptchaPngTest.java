package com.commerceai.order;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

class CustomerCaptchaPngTest {
    @Test
    void createsPngWithoutAnswerTextOrAncillaryMetadata() {
        byte[] image = CustomerCaptchaService.png("A7KQ");
        assertThat(image).startsWith((byte) 137, (byte) 80, (byte) 78, (byte) 71, (byte) 13, (byte) 10, (byte) 26, (byte) 10);
        String bytes = new String(image, StandardCharsets.ISO_8859_1);
        assertThat(bytes).contains("IHDR", "IDAT", "IEND").doesNotContain("tEXt", "iTXt", "A7KQ");
    }

    @Test
    void rejectsCharactersOutsideTheImageAlphabet() {
        org.junit.jupiter.api.Assertions.assertThrows(NullPointerException.class, () -> CustomerCaptchaService.png("0O1I"));
    }
}
