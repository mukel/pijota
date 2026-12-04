package org.pijota.tui;

interface SelectorItem {
    String searchText();

    String titleText();

    String detailText();

    default boolean selected() {
        return false;
    }

    /**
     * What the row cuts short, shown in full under the list while the row is selected: {@code text} in the normal
     * weight, {@code meta} (where it comes from) dim. Moving through the list reads each one, no view screen to open.
     */
    default Details details() {
        return Details.NONE;
    }

    record Details(String text, String meta) {
        static final Details NONE = new Details("", "");
    }
}
