package io.ariovistas.tradeengine.service;

/** An HTTP error with a stable code. Messages are safe to show; they never carry secrets. */
public class ApiException extends RuntimeException {
    final int status;
    final String code;
    final boolean retryable;
    final String receiptLookup;

    public ApiException(int status, String code, String message, boolean retryable, String receiptLookup) {
        super(message, null, false, false);
        this.status = status;
        this.code = code;
        this.retryable = retryable;
        this.receiptLookup = receiptLookup;
    }

    static ApiException badRequest(String code, String message) { return new ApiException(400, code, message, false, null); }
    static ApiException unauthorized() { return new ApiException(401, "UNAUTHENTICATED", "a valid bearer token is required", false, null); }
    static ApiException forbidden(String message) { return new ApiException(403, "FORBIDDEN", message, false, null); }
    static ApiException notFound(String message) { return new ApiException(404, "NOT_FOUND", message, false, null); }
    static ApiException conflict(String code, String message) { return new ApiException(409, code, message, false, null); }
    static ApiException busy() { return new ApiException(429, "ADMISSION_LIMIT", "too many commands waiting for this run; retry with the same key", true, null); }
    static ApiException unavailable(String code, String message, String lookup) { return new ApiException(503, code, message, true, lookup); }
}
