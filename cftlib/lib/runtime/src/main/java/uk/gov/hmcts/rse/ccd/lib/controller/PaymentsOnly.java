package uk.gov.hmcts.rse.ccd.lib.controller;

import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.type.AnnotatedTypeMetadata;
import uk.gov.hmcts.rse.ccd.lib.CftlibConfig;
import uk.gov.hmcts.rse.ccd.lib.Features;

/**
 * The payment stand-in runs with the payments feature, which needs local auth: its callbacks carry a service token
 * from the S2S simulator.
 */
public class PaymentsOnly implements Condition {

    @Override
    public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
        return CftlibConfig.localAuth() && Features.enabled("payments");
    }
}
