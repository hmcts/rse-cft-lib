package uk.gov.hmcts.rse.ccd.lib;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.Date;

import com.auth0.jwt.JWT;
import com.auth0.jwt.algorithms.Algorithm;
import org.junit.jupiter.api.Test;

class S2SLibTest {

    private static String token(String key, Instant expiresAt) {
        var builder = JWT.create().withSubject("camunda_bpm").withIssuedAt(new Date());
        if (expiresAt != null) {
            builder.withExpiresAt(Date.from(expiresAt));
        }
        return builder.sign(Algorithm.HMAC256(key));
    }

    @Test
    void trustsAnyTokensSubjectUnderLocalAuth() {
        var aats = token("aat's own key", Instant.now().minusSeconds(3600));

        assertThat(S2SLib.trustedSubject("Bearer " + aats, true)).isEqualTo("camunda_bpm");
    }

    @Test
    void trustsOnlyTokensCftlibSignedUnderAatAuth() {
        assertThat(S2SLib.trustedSubject("Bearer " + token("a secret", Instant.now().plusSeconds(3600)), false))
            .isEqualTo("camunda_bpm");
        assertThat(S2SLib.trustedSubject(token("secret", null), false)).isEqualTo("camunda_bpm");

        assertThat(S2SLib.trustedSubject("Bearer " + token("aat's own key", Instant.now().plusSeconds(3600)), false))
            .isNull();
    }

    @Test
    void leavesExpiredAndInvalidTokensToTheServiceAuthProviderUnderAatAuth() {
        assertThat(S2SLib.trustedSubject(token("a secret", Instant.now().minusSeconds(3600)), false)).isNull();
        assertThat(S2SLib.trustedSubject("Bearer not-a-jwt", false)).isNull();
        assertThat(S2SLib.trustedSubject("Bearer not-a-jwt", true)).isNull();
        assertThat(S2SLib.trustedSubject(null, false)).isNull();
    }
}
