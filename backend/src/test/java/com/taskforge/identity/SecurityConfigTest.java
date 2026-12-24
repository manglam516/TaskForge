package com.taskforge.identity;

import java.security.SecureRandom;
import java.util.Base64;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SecurityConfigTest {
    @Test
    void rejectsMissingMalformedAndShortSigningKeys() {
        var config = new SecurityConfig();
        var env = new MockEnvironment();
        assertThatThrownBy(() -> config.signingKey(env)).isInstanceOf(IllegalStateException.class);
        env.setProperty("TASKFORGE_JWT_SECRET", "not base64!");
        assertThatThrownBy(() -> config.signingKey(env)).isInstanceOf(IllegalArgumentException.class);
        env.setProperty("TASKFORGE_JWT_SECRET", Base64.getEncoder().encodeToString(new SecureRandom().generateSeed(31)));
        assertThatThrownBy(() -> config.signingKey(env)).isInstanceOf(IllegalStateException.class);
    }
}
