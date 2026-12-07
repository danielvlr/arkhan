package io.outageexplorer.api.catalog;

/** What level of detail a dataset exposes. Access is granted per level, not per dataset. */
public enum Sensitivity {
    /** Fleet-wide figures only: no facility or generator can be identified from it. */
    NATIONAL,
    /** Contains facility- or generator-level rows, identifiers or names. */
    DETAIL
}
