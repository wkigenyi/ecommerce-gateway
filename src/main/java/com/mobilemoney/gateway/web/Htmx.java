package com.mobilemoney.gateway.web;

import jakarta.servlet.http.HttpServletRequest;

final class Htmx {

    private Htmx() {}

    static boolean isHtmx(HttpServletRequest req) {
        return "true".equals(req.getHeader("HX-Request"));
    }

    /** Encoded path and query of the current request (used to build pagination links that keep filters). */
    static String requestUri(HttpServletRequest req) {
        String query = req.getQueryString();
        return req.getRequestURI() + (query == null ? "" : "?" + query);
    }

    static int page(int page) {
        return Math.max(page, 0);
    }
}
