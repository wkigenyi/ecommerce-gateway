package com.mobilemoney.gateway.merchant;

import java.net.URI;
import java.net.URISyntaxException;

import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.common.error.ErrorCode;

public final class WebhookUrls {

    private WebhookUrls() {}

    /** Returns the trimmed URL, or null for null/blank input. Rejects non-http(s) and relative URLs. */
    public static String normalize(String url) {
        if (url == null || url.isBlank()) {
            return null;
        }
        String trimmed = url.trim();
        try {
            URI uri = new URI(trimmed);
            String scheme = uri.getScheme();
            if (scheme == null || !(scheme.equalsIgnoreCase("https") || scheme.equalsIgnoreCase("http"))
                    || uri.getHost() == null || uri.getUserInfo() != null) {
                throw invalid();
            }
            if (trimmed.length() > 1024) {
                throw invalid();
            }
            return trimmed;
        } catch (URISyntaxException e) {
            throw invalid();
        }
    }

    private static ApiException invalid() {
        return new ApiException(ErrorCode.VALIDATION_FAILED, "Webhook URL must be an absolute http(s) URL");
    }
}
