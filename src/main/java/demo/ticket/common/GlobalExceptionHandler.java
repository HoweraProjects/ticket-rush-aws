package demo.ticket.common;

import demo.ticket.config.DemoProperties;
import jakarta.servlet.http.HttpServletRequest;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.TransactionException;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.resource.NoResourceFoundException;

@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    private final ApiErrors errors;
    private final DemoProperties properties;

    public GlobalExceptionHandler(ApiErrors errors, DemoProperties properties) {
        this.errors = errors;
        this.properties = properties;
    }

    @ExceptionHandler(ApiException.class)
    ResponseEntity<ApiError> handleApi(ApiException ex, HttpServletRequest request) {
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(ex.status());
        if (ex.retryAfterSeconds() != null) {
            builder.header(HttpHeaders.RETRY_AFTER, Integer.toString(ex.retryAfterSeconds()));
        }
        return builder.body(errors.of(ex.code(), ex.getMessage(), ex.reason(), request));
    }

    /** 故障注入是刻意製造的失敗，不印整段 stack trace。 */
    @ExceptionHandler(InjectedFaultException.class)
    ResponseEntity<ApiError> handleInjectedFault(InjectedFaultException ex, HttpServletRequest request) {
        log.warn("Injected fault at {} on {} {}", ex.point(), request.getMethod(), request.getRequestURI());
        return respond(ErrorCode.INTERNAL_ERROR, ErrorCode.INTERNAL_ERROR.defaultMessage(), request);
    }

    @ExceptionHandler({
            MethodArgumentNotValidException.class,
            HttpMessageNotReadableException.class,
            HttpMediaTypeNotSupportedException.class})
    ResponseEntity<ApiError> handleValidation(Exception ex, HttpServletRequest request) {
        return respond(ErrorCode.VALIDATION_ERROR, ErrorCode.VALIDATION_ERROR.defaultMessage(), request);
    }

    /** 鎖逾時、敘述逾時、死鎖、取不到連線、提交結果不明：回 503，客戶端（或模擬金流）稍後重試。 */
    @ExceptionHandler({TransientDataAccessException.class, DataAccessResourceFailureException.class,
            TransactionException.class})
    ResponseEntity<ApiError> handleDatabaseBusy(Exception ex, HttpServletRequest request) {
        log.warn("Database busy on {} {}: {}", request.getMethod(), request.getRequestURI(), ex.toString());
        return handleApi(ApiException.busy("DB_TIMEOUT", HttpStatus.SERVICE_UNAVAILABLE,
                properties.admission().retryAfterSeconds()), request);
    }

    @ExceptionHandler({NoResourceFoundException.class, HttpRequestMethodNotSupportedException.class})
    ResponseEntity<ApiError> handleNotFound(Exception ex, HttpServletRequest request) {
        return respond(ErrorCode.NOT_FOUND, ErrorCode.NOT_FOUND.defaultMessage(), request);
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<ApiError> handleUnexpected(Exception ex, HttpServletRequest request) {
        log.error("Unexpected error on {} {}", request.getMethod(), request.getRequestURI(), ex);
        return respond(ErrorCode.INTERNAL_ERROR, ErrorCode.INTERNAL_ERROR.defaultMessage(), request);
    }

    private ResponseEntity<ApiError> respond(ErrorCode code, String message, HttpServletRequest request) {
        return ResponseEntity.status(code.status()).body(errors.of(code, message, request));
    }
}
