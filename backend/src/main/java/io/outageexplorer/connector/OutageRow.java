package io.outageexplorer.connector;

import java.time.LocalDate;

/**
 * One validated, typed outage observation. Facility and generator fields are null on the
 * grains that do not have them. {@code percentOutage} is nullable: it is derivable from the
 * other two, so a missing value is not a reason to lose the row.
 */
public record OutageRow(
        LocalDate period,
        String facilityId,
        String facilityName,
        String generatorId,
        double capacityMw,
        double outageMw,
        Double percentOutage) {}
