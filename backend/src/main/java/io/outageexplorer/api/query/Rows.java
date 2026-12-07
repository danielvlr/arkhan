package io.outageexplorer.api.query;

import io.outageexplorer.api.query.QueryEngine.Column;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

/** Reads JDBC results into plain JSON-friendly values. */
final class Rows {

    private Rows() {}

    static List<Column> columns(ResultSet rs) throws SQLException {
        ResultSetMetaData meta = rs.getMetaData();
        List<Column> columns = new ArrayList<>();
        for (int i = 1; i <= meta.getColumnCount(); i++) {
            columns.add(new Column(meta.getColumnLabel(i), meta.getColumnTypeName(i)));
        }
        return columns;
    }

    static List<Object> row(ResultSet rs, int columnCount) throws SQLException {
        List<Object> row = new ArrayList<>(columnCount);
        for (int i = 1; i <= columnCount; i++) {
            row.add(jsonValue(rs.getObject(i)));
        }
        return row;
    }

    /** Numbers, booleans and null pass through; dates, timestamps and anything exotic become strings. */
    private static Object jsonValue(Object value) {
        if (value == null || value instanceof Boolean || value instanceof String) {
            return value;
        }
        if (value instanceof Double d) {
            return d.isNaN() || d.isInfinite() ? d.toString() : d;
        }
        if (value instanceof Number) {
            return value;
        }
        return value.toString();
    }
}
