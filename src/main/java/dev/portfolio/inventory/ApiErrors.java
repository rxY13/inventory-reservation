package dev.portfolio.inventory;

import java.util.Map;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.ErrorResponse;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
class ApiErrors {
    @ExceptionHandler({TransientDataAccessException.class, CannotGetJdbcConnectionException.class,
            CannotCreateTransactionException.class})
    ResponseEntity<Map<String, String>> busy() {
        return ResponseEntity.status(503).body(Map.of("code", "DATABASE_BUSY"));
    }

    // Some JDBC translators leave PostgreSQL lock and statement timeouts uncategorized.
    @ExceptionHandler(Exception.class)
    ResponseEntity<Map<String, String>> error(Exception ex) {
        for (Throwable cause = ex; cause != null; cause = cause.getCause()) {
            if (cause instanceof java.sql.SQLException sql &&
                    ("55P03".equals(sql.getSQLState()) || "57014".equals(sql.getSQLState()))) return busy();
        }
        if (ex instanceof ErrorResponse error) {
            String code = switch (error.getStatusCode().value()) {
                case 404 -> "NOT_FOUND";
                case 405 -> "METHOD_NOT_ALLOWED";
                case 415 -> "UNSUPPORTED_MEDIA_TYPE";
                default -> "INVALID_REQUEST";
            };
            return ResponseEntity.status(error.getStatusCode()).headers(error.getHeaders()).body(Map.of("code", code));
        }
        org.slf4j.LoggerFactory.getLogger(getClass()).error("Unhandled API failure", ex);
        return ResponseEntity.internalServerError().body(Map.of("code", "INTERNAL_ERROR"));
    }
}
