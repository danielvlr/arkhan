package io.outageexplorer.connector;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;

/**
 * Turns a raw EIA row (all strings) into a typed {@link OutageRow}, or says why it cannot.
 *
 * <p>Required: everything in the natural key (period, plus facility / generator on those grains)
 * and the two measures the product is about (capacity, outage). A row missing any of them cannot
 * be keyed or cannot answer "how much was offline", so it is rejected and quarantined.
 *
 * <p>Deliberately NOT rejected here: outage greater than capacity, or a percentOutage that does
 * not match outage/capacity. Those are facts about the source that an analyst needs to see
 * (US-07); the model layer flags them instead of the connector hiding them.
 */
public final class RowValidator {

    public record Result(OutageRow row, String rejectReason) {
        public boolean valid() {
            return row != null;
        }
    }

    private static final String EXPECTED_UNIT = "megawatts";

    private RowValidator() {}

    public static Result validate(Route route, JsonNode raw) {
        if (raw == null || !raw.isObject()) {
            return reject("not_an_object");
        }
        LocalDate period;
        try {
            period = LocalDate.parse(text(raw, "period"));
        } catch (DateTimeParseException | NullPointerException e) {
            return reject("invalid_period");
        }

        String facilityId = null;
        String facilityName = null;
        String generatorId = null;
        if (route.hasFacility()) {
            facilityId = text(raw, "facility");
            if (facilityId == null) {
                return reject("missing_facility");
            }
            facilityName = text(raw, "facilityName");
        }
        if (route.hasGenerator()) {
            generatorId = text(raw, "generator");
            if (generatorId == null) {
                return reject("missing_generator");
            }
        }

        // If EIA ever switched units, every number would silently change meaning.
        for (String measure : new String[] {"capacity", "outage"}) {
            String unit = text(raw, measure + "-units");
            if (unit != null && !EXPECTED_UNIT.equalsIgnoreCase(unit)) {
                return reject("unexpected_unit_" + measure);
            }
        }

        Double capacity = number(raw, "capacity");
        if (capacity == null || capacity < 0) {
            return reject("invalid_capacity");
        }
        Double outage = number(raw, "outage");
        if (outage == null || outage < 0) {
            return reject("invalid_outage");
        }
        Double percent = number(raw, "percentOutage");

        return new Result(new OutageRow(period, facilityId, facilityName, generatorId, capacity, outage, percent),
                null);
    }

    private static Result reject(String reason) {
        return new Result(null, reason);
    }

    /** Trimmed text of a field, or null when absent, JSON null or blank. */
    private static String text(JsonNode raw, String field) {
        JsonNode node = raw.get(field);
        if (node == null || node.isNull() || node.isContainerNode()) {
            return null;
        }
        String value = node.asText().trim();
        return value.isEmpty() ? null : value;
    }

    /** EIA sends numbers as strings; accept both, reject anything that is not a finite number. */
    private static Double number(JsonNode raw, String field) {
        String value = text(raw, field);
        if (value == null) {
            return null;
        }
        try {
            double parsed = new BigDecimal(value).doubleValue();
            return Double.isFinite(parsed) ? parsed : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
