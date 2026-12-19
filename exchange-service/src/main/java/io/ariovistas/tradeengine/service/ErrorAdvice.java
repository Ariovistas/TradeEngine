package io.ariovistas.tradeengine.service;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.resource.NoResourceFoundException;

/** Every error has the same shape: code, message, requestId, retryable and, where useful, receiptLookup. */
@RestControllerAdvice
class ErrorAdvice {
    private static final Logger log = LoggerFactory.getLogger(ErrorAdvice.class);

    @ExceptionHandler(ApiException.class)
    ResponseEntity<Map<String, Object>> api(ApiException e) {
        return body(e.status, e.code, e.getMessage(), e.retryable, e.receiptLookup);
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<Map<String, Object>> unreadable(HttpMessageNotReadableException e) {
        return body(400, "MALFORMED", "request body is not valid JSON", false, null);
    }

    @ExceptionHandler(MissingRequestHeaderException.class)
    ResponseEntity<Map<String, Object>> header(MissingRequestHeaderException e) {
        return body(400, "MISSING_HEADER", e.getHeaderName() + " header is required", false, null);
    }

    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    ResponseEntity<Map<String, Object>> mediaType(HttpMediaTypeNotSupportedException e) {
        return body(415, "UNSUPPORTED_MEDIA_TYPE", "send application/json", false, null);
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    ResponseEntity<Map<String, Object>> method(HttpRequestMethodNotSupportedException e) {
        return body(405, "METHOD_NOT_ALLOWED", "method not allowed", false, null);
    }

    @ExceptionHandler(NoResourceFoundException.class)
    ResponseEntity<Map<String, Object>> noResource(NoResourceFoundException e) {
        return body(404, "NOT_FOUND", "no such resource", false, null);
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<Map<String, Object>> other(Exception e) {
        String id = UUID.randomUUID().toString();
        log.error("unhandled error {}", id, e);
        return body(500, "INTERNAL", "unexpected error (requestId " + id + ")", false, null, id);
    }

    private static ResponseEntity<Map<String, Object>> body(int status, String code, String message, boolean retryable,
                                                            String lookup) {
        return body(status, code, message, retryable, lookup, UUID.randomUUID().toString());
    }

    private static ResponseEntity<Map<String, Object>> body(int status, String code, String message, boolean retryable,
                                                            String lookup, String requestId) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("code", code);
        m.put("message", message);
        m.put("requestId", requestId);
        m.put("retryable", retryable);
        if (lookup != null) m.put("receiptLookup", lookup);
        return ResponseEntity.status(status).body(m);
    }
}
