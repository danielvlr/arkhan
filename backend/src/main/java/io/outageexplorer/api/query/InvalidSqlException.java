package io.outageexplorer.api.query;

import io.outageexplorer.api.error.ApiException;
import org.springframework.http.HttpStatus;

/** The SQL was refused before execution: not a single SELECT, or it uses something outside the sandbox. */
public class InvalidSqlException extends ApiException {

    public InvalidSqlException(String message) {
        super(HttpStatus.BAD_REQUEST, "INVALID_SQL", message);
    }
}
