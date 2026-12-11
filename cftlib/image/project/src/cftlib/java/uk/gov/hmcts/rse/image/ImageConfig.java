package uk.gov.hmcts.rse.image;

import org.springframework.stereotype.Component;
import uk.gov.hmcts.rse.ccd.lib.api.CFTLib;
import uk.gov.hmcts.rse.ccd.lib.api.CFTLibConfigurer;

@Component
public class ImageConfig implements CFTLibConfigurer {
    @Override
    public void configure(CFTLib lib) {
    }
}
