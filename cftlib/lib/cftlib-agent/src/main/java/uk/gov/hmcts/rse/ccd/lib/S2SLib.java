package uk.gov.hmcts.rse.ccd.lib;

import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import com.auth0.jwt.JWT;
import com.auth0.jwt.JWTVerifier;
import com.auth0.jwt.algorithms.Algorithm;
import com.auth0.jwt.exceptions.JWTDecodeException;
import com.auth0.jwt.exceptions.JWTVerificationException;
import com.auth0.jwt.interfaces.DecodedJWT;
import lombok.SneakyThrows;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.stereotype.Component;
import uk.gov.hmcts.reform.authorisation.ServiceAuthorisationApi;

@Component
@ConditionalOnClass(ServiceAuthorisationApi.class)
@Aspect
class S2SLib {

    private final String service;
    private final boolean stubOutbound;

    @Autowired
    public S2SLib(
                  @Value("${idam.s2s-auth.microservice:${idam.s2s-auth.name:unknown}}") String service,
                  @Value("${rse.lib.stub.auth.outbound:false}") boolean stubOutbound
    ) {
        this.service = service;
        this.stubOutbound = stubOutbound;
    }

    @SneakyThrows
    @Around("execution(* uk.gov.hmcts.reform.authorisation.ServiceAuthorisationApi.getServiceName(..))"
        + " && args(authHeader)")
    public Object getServiceName(ProceedingJoinPoint p, String authHeader) {
        var subject = trustedSubject(authHeader, LOCAL_AUTH);
        if (subject == null) {
            // Invalid tokens, and under AAT auth every token cftlib did not sign, go to the service auth provider.
            subject = (String) p.proceed();
        }
        // Allow XUI to talk direct to CCD by making xui appear to be the ccd gateway to ccd data store.
        if (this.service.equals("ccd_data") && "xui_webapp".equals(subject)) {
            return "ccd_gw";
        }
        return subject;
    }

    /**
     * The service a token names, without asking the service auth provider. Under local auth that is any token's
     * subject. Under AAT auth it is only that of a token signed with one of cftlib's keys and not past any expiry it
     * carries, such as Camunda's from the runtime's lease. AAT's own tokens, for AAT's provider to check, give null.
     */
    static String trustedSubject(String authHeader, boolean localAuth) {
        if (authHeader == null) {
            return null;
        }
        DecodedJWT token;
        try {
            token = JWT.decode(authHeader.replace("Bearer ", ""));
        } catch (JWTDecodeException invalid) {
            // Let invalid JWTs proceed to be handled as normal, ie. unauthorised.
            return null;
        }
        if (localAuth) {
            return token.getSubject();
        }
        for (var verifier : CFTLIB_VERIFIERS) {
            try {
                return verifier.verify(token).getSubject();
            } catch (JWTVerificationException signedElsewhereOrExpired) {
                // Not cftlib's token under this key, or expired.
            }
        }
        return null;
    }

    private static final boolean LOCAL_AUTH = "localAuth".equals(System.getenv("RSE_LIB_AUTH-MODE"));

    // The keys cftlib signs service tokens with: the runtime's lease, and generateDummyS2SToken and stubbed outbound.
    private static final List<JWTVerifier> CFTLIB_VERIFIERS = Stream.of("a secret", "secret")
        .map(key -> JWT.require(Algorithm.HMAC256(key)).build())
        .toList();

    @SneakyThrows
    @Around("execution(* uk.gov.hmcts.reform.authorisation.ServiceAuthorisationApi.serviceToken(..)) && args(signIn)")
    public Object serviceToken(ProceedingJoinPoint p, Map<String, String> signIn) {
        if (stubOutbound) {
            // Return a self-signed JWT.
            return JWT.create()
                .withSubject(signIn.get("microservice"))
                .withIssuedAt(new Date())
                .sign(Algorithm.HMAC256("secret"));
        }

        return p.proceed();
    }
}
