package uk.gov.hmcts.rse.ccd.lib.api;

import java.util.List;

/**
 * A case flag, or a category of them, as rd-commondata-api keeps a service's, for
 * {@link CFTLibBoot#setCaseFlags(String, CaseFlag...)}. A flag's path and whether it is a parent follow from where it
 * is in the tree.
 *
 * @param flagCode            the flag's code, such as RA0019, or CATGRY for a category
 * @param name                the English name ExUI shows
 * @param nameCy              the Welsh name, or null
 * @param hearingRelevant     whether HMC sends the flag with a hearing request
 * @param flagComment         whether whoever raises the flag must comment on it
 * @param externallyAvailable whether people outside HMCTS, such as a citizen, may raise it
 * @param defaultStatus       the status a new flag takes: Active, or Requested where someone must approve it
 * @param childFlags          a category's flags and sub-categories
 */
public record CaseFlag(String flagCode, String name, String nameCy, boolean hearingRelevant, boolean flagComment,
                       boolean externallyAvailable, String defaultStatus, List<CaseFlag> childFlags) {

    public static final String CATEGORY = "CATGRY";

    public CaseFlag {
        childFlags = childFlags == null ? List.of() : List.copyOf(childFlags);
    }

    /**
     * A category of flags, such as Case, Party or, within Party, Reasonable adjustment.
     */
    public static CaseFlag category(String name, CaseFlag... flags) {
        return new CaseFlag(CATEGORY, name, null, false, false, false, "Active", List.of(flags));
    }

    /**
     * A flag that isn't relevant to hearings, needs no comment, is for HMCTS staff only and is active once raised.
     */
    public static CaseFlag flag(String flagCode, String name) {
        return new CaseFlag(flagCode, name, null, false, false, false, "Active", List.of());
    }

    public CaseFlag welsh(String welshName) {
        return new CaseFlag(flagCode, name, welshName, hearingRelevant, flagComment, externallyAvailable, defaultStatus,
            childFlags);
    }

    public CaseFlag relevantToHearings() {
        return new CaseFlag(flagCode, name, nameCy, true, flagComment, externallyAvailable, defaultStatus, childFlags);
    }

    public CaseFlag commentRequired() {
        return new CaseFlag(flagCode, name, nameCy, hearingRelevant, true, externallyAvailable, defaultStatus,
            childFlags);
    }

    public CaseFlag availableExternally() {
        return new CaseFlag(flagCode, name, nameCy, hearingRelevant, flagComment, true, defaultStatus, childFlags);
    }

    public CaseFlag requested() {
        return new CaseFlag(flagCode, name, nameCy, hearingRelevant, flagComment, externallyAvailable, "Requested",
            childFlags);
    }
}
