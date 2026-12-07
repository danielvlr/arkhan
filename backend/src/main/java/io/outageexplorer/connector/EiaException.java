package io.outageexplorer.connector;

/**
 * Failures talking to EIA, split by what the caller should do about them.
 */
public class EiaException extends RuntimeException {

    public EiaException(String message) {
        super(message);
    }

    public EiaException(String message, Throwable cause) {
        super(message, cause);
    }

    /** 401/403: the key is missing, wrong or suspended. Retrying cannot help; abort the whole run. */
    public static class Auth extends EiaException {
        public Auth(String message) {
            super(message);
        }
    }

    /** Other 4xx: we built a bad request. Retrying cannot help; fail this route. */
    public static class BadRequest extends EiaException {
        public BadRequest(String message) {
            super(message);
        }
    }

    /** Network errors, 429, 5xx or unreadable bodies that survived every retry. */
    public static class Unavailable extends EiaException {
        public Unavailable(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** The API answered 200 but the payload contradicts itself (e.g. fewer rows than "total"). */
    public static class Inconsistent extends EiaException {
        public Inconsistent(String message) {
            super(message);
        }
    }
}
