package com.mobilemoney.gateway.web;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.common.error.ErrorCode;

/**
 * Errors on dashboard pages. Full page loads get an error page; htmx requests get an alert swapped into the
 * page's flash area (htmx ignores non-2xx responses, so those are sent as 200 with {@code HX-Retarget}).
 */
@ControllerAdvice(basePackageClasses = DashboardExceptionHandler.class)
@Order(Ordered.HIGHEST_PRECEDENCE)
class DashboardExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(DashboardExceptionHandler.class);

    @ExceptionHandler(ApiException.class)
    String api(ApiException ex, HttpServletRequest req, HttpServletResponse res, Model model) {
        if (ex.code().status().is5xxServerError()) {
            log.warn("Dashboard error {}: {}", ex.code(), ex.getMessage(), ex);
        }
        return render(ex.code().status(), ex.getMessage(), req, res, model);
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    String badParam(MethodArgumentTypeMismatchException ex, HttpServletRequest req, HttpServletResponse res,
                    Model model) {
        HttpStatus status = ex.getName().equals("id") ? HttpStatus.NOT_FOUND : HttpStatus.BAD_REQUEST;
        return render(status, status == HttpStatus.NOT_FOUND ? "Not found" : "Invalid value for " + ex.getName(),
                req, res, model);
    }

    @ExceptionHandler({DataIntegrityViolationException.class, OptimisticLockingFailureException.class})
    String conflict(RuntimeException ex, HttpServletRequest req, HttpServletResponse res, Model model) {
        log.info("Dashboard conflict: {}", ex.getMessage());
        return render(ErrorCode.CONFLICT.status(), "That change conflicts with existing data. Reload and try again.",
                req, res, model);
    }

    private static String render(HttpStatus status, String message, HttpServletRequest req, HttpServletResponse res,
                                 Model model) {
        model.addAttribute("message", message);
        model.addAttribute("status", status.value());
        model.addAttribute("error", status.getReasonPhrase());
        if (Htmx.isHtmx(req)) {
            res.setHeader("HX-Retarget", "#flash");
            res.setHeader("HX-Reswap", "innerHTML");
            model.addAttribute("tone", "bad");
            return "fragments/common :: alert";
        }
        res.setStatus(status.value());
        return status == HttpStatus.NOT_FOUND ? "error/404" : "error";
    }
}
