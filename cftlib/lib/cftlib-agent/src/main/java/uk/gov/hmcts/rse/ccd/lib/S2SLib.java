package uk.gov.hmcts.rse.ccd.lib;

import java.util.Date;
import java.util.List;
import java.util.Map;

import com.auth0.jwt.JWT;
import com.auth0.jwt.algorithms.Algorithm;
import com.auth0.jwt.exceptions.JWTDecodeException;
import com.auth0.jwt.exceptions.JWTVerificationException;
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
        var subject = trustedSubject(authHeader, "localAuth".equals(System.getenv("RSE_LIB_AUTH-MODE")));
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
     * subject. Under AAT auth it is only that of a token cftlib signed and that has not expired, such as Camunda's from
     * the runtime's lease; AAT's own tokens, which AAT's provider must check for expiry and signature, give null.
     */
    static String trustedSubject(String authHeader, boolean localAuth) {
        if (authHeader == null) {
            return null;
        }
        var token = authHeader.replace("Bearer ", "");
        try {
            if (localAuth) {
                return JWT.decode(token).getSubject();
            }
            for (var key : CFTLIB_KEYS) {
                try {
                    return JWT.require(Algorithm.HMAC256(key)).build().verify(token).getSubject();
                } catch (JWTVerificationException notThisKey) {
                    // Try the next key.
                }
            }
        } catch (JWTDecodeException invalid) {
            // Let invalid JWTs proceed to be handled as normal, ie. unauthorised.
        }
        return null;
    }

    // The keys cftlib signs service tokens with: the runtime's lease, and generateDummyS2SToken and stubbed outbound.
    private static final List<String> CFTLIB_KEYS = List.of("a secret", "secret");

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
