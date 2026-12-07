package io.outageexplorer.connector;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class RowValidatorTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static ObjectNode generatorRow() {
        ObjectNode row = JSON.createObjectNode();
        row.put("period", "2024-01-02");
        row.put("facility", "46");
        row.put("facilityName", "Browns Ferry");
        row.put("generator", "1");
        row.put("capacity", "1200.5");
        row.put("outage", "300");
        row.put("percentOutage", "24.99");
        row.put("capacity-units", "megawatts");
        row.put("outage-units", "megawatts");
        return row;
    }

    @Test
    void parsesStringTypedValuesIntoATypedRow() {
        RowValidator.Result result = RowValidator.validate(Route.GENERATOR, generatorRow());

        assertThat(result.valid()).isTrue();
        assertThat(result.row()).isEqualTo(new OutageRow(LocalDate.parse("2024-01-02"), "46", "Browns Ferry", "1",
                1200.5, 300.0, 24.99));
    }

    @Test
    void acceptsNumericJsonValuesToo() {
        ObjectNode row = generatorRow();
        row.put("capacity", 1200.5);
        row.put("outage", 0);

        assertThat(RowValidator.validate(Route.GENERATOR, row).row().capacityMw()).isEqualTo(1200.5);
    }

    @Test
    void nationalGrainIgnoresFacilityFields() {
        ObjectNode row = generatorRow();
        row.remove("facility");
        row.remove("generator");

        RowValidator.Result result = RowValidator.validate(Route.NATIONAL, row);

        assertThat(result.valid()).isTrue();
        assertThat(result.row().facilityId()).isNull();
        assertThat(result.row().generatorId()).isNull();
    }

    @ParameterizedTest
    @CsvSource({
        "period, , invalid_period",
        "period, 2024-13-45, invalid_period",
        "period, 202401, invalid_period",
        "facility, , missing_facility",
        "facility, '  ', missing_facility",
        "generator, , missing_generator",
        "capacity, , invalid_capacity",
        "capacity, n/a, invalid_capacity",
        "capacity, -1, invalid_capacity",
        "outage, , invalid_outage",
        "outage, NaN, invalid_outage",
        "outage, -0.5, invalid_outage",
        "capacity-units, kilowatts, unexpected_unit_capacity",
        "outage-units, percent, unexpected_unit_outage",
    })
    void rejectsRowsThatCannotBeKeyedOrMeasured(String field, String value, String expectedReason) {
        ObjectNode row = generatorRow();
        if (value == null) {
            row.putNull(field);
        } else {
            row.put(field, value);
        }

        RowValidator.Result result = RowValidator.validate(Route.GENERATOR, row);

        assertThat(result.valid()).isFalse();
        assertThat(result.rejectReason()).isEqualTo(expectedReason);
    }

    @Test
    void missingFieldIsTreatedLikeNull() {
        ObjectNode row = generatorRow();
        row.remove("outage");

        assertThat(RowValidator.validate(Route.GENERATOR, row).rejectReason()).isEqualTo("invalid_outage");
    }

    @Test
    void missingPercentOutageDoesNotRejectTheRow() {
        ObjectNode row = generatorRow();
        row.putNull("percentOutage");

        RowValidator.Result result = RowValidator.validate(Route.GENERATOR, row);

        assertThat(result.valid()).isTrue();
        assertThat(result.row().percentOutage()).isNull();
    }

    @Test
    void outageAboveCapacityIsKeptForTheModelLayerToFlag() {
        ObjectNode row = generatorRow();
        row.put("outage", "1500");

        assertThat(RowValidator.validate(Route.GENERATOR, row).valid()).isTrue();
    }

    @Test
    void nonObjectRowIsRejected() throws Exception {
        JsonNode notAnObject = JSON.readTree("[1,2]");

        assertThat(RowValidator.validate(Route.NATIONAL, notAnObject).rejectReason()).isEqualTo("not_an_object");
    }
}
