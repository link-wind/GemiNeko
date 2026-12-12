package com.mangashelf.config;

import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import org.springframework.web.context.request.async.AsyncRequestTimeoutException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/** 统一错误结构：code / message / request_id / details，不返回栈与内部信息（DESIGN 16.2）。 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    public record ApiError(String code, String message, String requestId, Map<String, Object> details) {
    }

    @ExceptionHandler(ApiException.class)
    public ResponseEntity<ApiError> handleApiException(ApiException e) {
        return jsonError(e.getStatus(), e.getCode(), e.getMessage(), e.getDetails());
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ApiError> handleValidation(MethodArgumentNotValidException e) {
        Map<String, Object> details = new HashMap<>();
        if (e.getBindingResult().hasErrors()) {
            var fe = e.getBindingResult().getFieldErrors().getFirst();
            details.put("field", fe.getField());
            details.put("reason", fe.getDefaultMessage());
        }
        return jsonError(400, "INVALID_ARGUMENT", "请求参数不合法。", details);
    }

    /** 缺少必填查询参数等请求绑定失败返回 400，不落入通用 500。 */
    @ExceptionHandler(MissingServletRequestParameterException.class)
    public ResponseEntity<ApiError> handleMissingParameter(MissingServletRequestParameterException e) {
        return jsonError(400, "INVALID_ARGUMENT", "请求参数不合法。",
                Map.of("field", e.getParameterName(), "reason", "缺少必填参数"));
    }

    /** 查询或路径参数类型不匹配返回 400 JSON（避免在 SSE 端点落入 406/500）。 */
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<ApiError> handleTypeMismatch(MethodArgumentTypeMismatchException e) {
        String field = e.getName() != null ? e.getName() : "parameter";
        return jsonError(400, "INVALID_ARGUMENT", "请求参数类型不合法。",
                Map.of("field", field, "reason", "参数格式错误"));
    }

    /** 未匹配路由（含已退役端点）返回 404，不落入通用 500。 */
    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<ApiError> handleNoResource(NoResourceFoundException e) {
        return jsonError(404, "NOT_FOUND", "请求的资源不存在。", Map.of());
    }

    /** 客户端提前断开 SSE/异步连接属正常网络行为，静默收口不刷错误日志。 */
    @ExceptionHandler(AsyncRequestNotUsableException.class)
    public ResponseEntity<Void> handleAsyncNotUsable(AsyncRequestNotUsableException e) {
        log.debug("async client disconnected: {}", e.getMessage());
        return null;
    }

    /** SSE/异步请求超时：已提交响应时静默结束，未提交时返回 503 JSON。 */
    @ExceptionHandler(AsyncRequestTimeoutException.class)
    public ResponseEntity<ApiError> handleAsyncTimeout(AsyncRequestTimeoutException e, HttpServletResponse response) {
        if (response != null && response.isCommitted()) {
            log.debug("async response timed out after commit");
            return null;
        }
        return jsonError(503, "REQUEST_TIMEOUT", "请求处理超时，请稍后重试。", Map.of());
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiError> handleUnexpected(Exception e, HttpServletResponse response) {
        if (response != null && response.isCommitted()) {
            log.debug("error after response committed: {}", e.getClass().getSimpleName());
            return null;
        }
        log.error("unexpected error", e);
        return jsonError(500, "INTERNAL_ERROR", "服务内部错误。", Map.of());
    }

    private ResponseEntity<ApiError> jsonError(int status, String code, String message, Map<String, Object> details) {
        // 显式声明 application/json，确保 EventSource（Accept: text/event-stream）建流前失败仍返回标准 JSON 而非 406。
        return ResponseEntity.status(status)
                .contentType(MediaType.APPLICATION_JSON)
                .body(new ApiError(code, message, currentRequestId(), details == null ? Map.of() : details));
    }

    /** 复用请求可观测性过滤器的 request_id（DESIGN 20.2 日志关联）。 */
    private String currentRequestId() {
        String id = org.slf4j.MDC.get("request_id");
        return id != null ? id : "req_" + UUID.randomUUID();
    }
}
