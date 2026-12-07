package io.outageexplorer.api.security;

/**
 * The three personas of the brief. What each may do is decided in one place,
 * {@link AccessPolicy}; nothing else in the code branches on a role.
 */
public enum Role {
    /** Follows national trends only. */
    VIEWER,
    /** Browses and queries every analytical dataset. */
    ANALYST,
    /** Everything an Analyst can do, plus refreshing the data. */
    ADMIN
}
