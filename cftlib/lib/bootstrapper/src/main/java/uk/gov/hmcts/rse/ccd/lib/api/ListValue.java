package uk.gov.hmcts.rse.ccd.lib.api;

import java.util.List;

/**
 * A value in one of rd-commondata-api's lists of values, such as a hearing type, for
 * {@link CFTLibBoot#setListOfValues(String, String, ListValue...)}. Its order in the list is its position there.
 *
 * @param key           the value's key, which services and HMC store
 * @param valueEn       the English text ExUI shows
 * @param valueCy       the Welsh text, or null
 * @param hintTextEn    English hint text, or null
 * @param hintTextCy    Welsh hint text, or null
 * @param childCategory the category the children belong to, such as caseSubType under caseType, or null
 * @param children      the values ExUI offers once this one is chosen, as rd-commondata-api nests them
 */
public record ListValue(String key, String valueEn, String valueCy, String hintTextEn, String hintTextCy,
                        String childCategory, List<ListValue> children) {

    public ListValue {
        children = children == null ? List.of() : List.copyOf(children);
    }

    public static ListValue of(String key, String valueEn) {
        return new ListValue(key, valueEn, null, null, null, null, List.of());
    }

    public static ListValue of(String key, String valueEn, String valueCy) {
        return new ListValue(key, valueEn, valueCy, null, null, null, List.of());
    }

    public ListValue withHintText(String en, String cy) {
        return new ListValue(key, valueEn, valueCy, en, cy, childCategory, children);
    }

    /**
     * This value with children in another category, such as a case type's sub-types.
     */
    public ListValue withChildren(String category, ListValue... values) {
        return new ListValue(key, valueEn, valueCy, hintTextEn, hintTextCy, category, List.of(values));
    }
}
