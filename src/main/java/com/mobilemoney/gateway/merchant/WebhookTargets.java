package com.mobilemoney.gateway.merchant;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Locale;
import java.util.regex.Pattern;

import org.springframework.stereotype.Component;

import com.mobilemoney.gateway.common.config.GatewayProperties;
import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.common.error.ErrorCode;

/**
 * Where webhooks may go. Merchants choose the address and the gateway calls it from inside its own network, so
 * internal addresses are refused: otherwise a merchant could reach the gateway's neighbours. LIVE events also need
 * HTTPS. {@code gateway.webhooks.allow-local-urls} lifts both, for development.
 *
 * <p>{@link #problem} looks at the address as written, when it is saved. A name can point anywhere, and later
 * somewhere else, so {@link #resolve} checks what it resolves to at the moment of each connection.
 */
@Component
public class WebhookTargets {

    /** A last label that is a number means the whole host is an IPv4 address, in one of its spellings. */
    private static final Pattern IPV4_LITERAL = Pattern.compile("(?:.*\\.)?(?:\\d+|0x[0-9a-f]*)");
    private static final String INTERNAL = "must be a public address, not one inside a private network";

    private final boolean allowLocal;

    public WebhookTargets(GatewayProperties props) {
        this.allowLocal = props.webhooks().allowLocalUrls();
    }

    /** {@link WebhookUrls#normalize}, then refused under {@code field} if webhooks may not go there. */
    public String normalize(String field, String url, boolean live) {
        String normalized;
        try {
            normalized = WebhookUrls.normalize(url);
        } catch (ApiException e) {
            throw ApiException.forField(ErrorCode.VALIDATION_FAILED, field, e.getMessage());
        }
        String problem = normalized == null ? null : problem(normalized, live);
        if (problem != null) {
            throw ApiException.forField(ErrorCode.VALIDATION_FAILED, field, problem);
        }
        return normalized;
    }

    /** Why webhooks may not go to this URL, judged without looking the name up; null when nothing is wrong. */
    public String problem(String url, boolean live) {
        if (allowLocal) {
            return null;
        }
        URI uri = URI.create(url);
        if (live && !"https".equalsIgnoreCase(uri.getScheme())) {
            return "Webhook URL must use https for LIVE payments";
        }
        return isInternalHost(uri.getHost()) ? "Webhook URL " + INTERNAL : null;
    }

    /** The addresses to connect to. Refused when any of them is internal. */
    public InetAddress[] resolve(String host) throws UnknownHostException {
        InetAddress[] found = InetAddress.getAllByName(host);
        if (!allowLocal) {
            for (InetAddress a : found) {
                if (!isPublic(a)) {
                    throw new RefusedAddressException("Webhook URL " + INTERNAL);
                }
            }
        }
        return found;
    }

    /** The host is, or resolves to, an address webhooks may not go to. */
    public static final class RefusedAddressException extends UnknownHostException {
        RefusedAddressException(String message) {
            super(message);
        }
    }

    private static boolean isInternalHost(String rawHost) {
        String host = rawHost.toLowerCase(Locale.ROOT);
        if (host.endsWith(".")) {
            host = host.substring(0, host.length() - 1);
        }
        if (host.startsWith("[") || IPV4_LITERAL.matcher(host).matches()) {
            try {
                return !isPublic(InetAddress.getByName(host)); // a literal: nothing is looked up
            } catch (UnknownHostException e) {
                return true;
            }
        }
        // Names that only mean something inside a network, such as "postgres" or "host.docker.internal".
        return !host.contains(".") || host.endsWith(".localhost") || host.endsWith(".local")
                || host.endsWith(".internal");
    }

    static boolean isPublic(InetAddress address) {
        if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
                || address.isSiteLocalAddress() || address.isMulticastAddress()) {
            return false;
        }
        byte[] b = address.getAddress();
        int first = b[0] & 0xff;
        int second = b[1] & 0xff;
        int third = b[2] & 0xff;
        if (address instanceof Inet4Address) {
            return !(first == 0
                    || first == 100 && second >= 64 && second <= 127      // carrier-grade NAT
                    || first == 192 && second == 0 && third == 0          // protocol assignments
                    || first == 198 && (second == 18 || second == 19)     // benchmarking
                    || first >= 240);                                     // reserved, broadcast
        }
        if (address instanceof Inet6Address) {
            boolean globalUnicast = (first & 0xe0) == 0x20;               // 2000::/3; leaves out fc00::/7, 64:ff9b::/96
            boolean sixToFour = first == 0x20 && second == 0x02;          // these two wrap an IPv4 address
            boolean teredo = first == 0x20 && second == 0x01 && b[2] == 0 && b[3] == 0;
            return globalUnicast && !sixToFour && !teredo;
        }
        return false;
    }
}
