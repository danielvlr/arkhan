package io.outageexplorer.api.error;

/** The one error shape every endpoint returns: {@code {"error": {"code": "...", "message": "..."}}}. */
public record ApiError(Detail error) {

    public record Detail(String code, String message) {}

    public static ApiError of(String code, String message) {
        return new ApiError(new Detail(code, message));
    }
}
