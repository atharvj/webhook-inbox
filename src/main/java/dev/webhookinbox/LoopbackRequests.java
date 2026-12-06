package dev.webhookinbox;

import java.io.IOException;
import java.util.Collections;
import java.util.Locale;
import java.util.Set;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
class LoopbackRequests extends OncePerRequestFilter {

    private static final Set<String> LOOPBACK_NAMES = Set.of("127.0.0.1", "localhost", "[::1]");
    private static final Set<String> LOOPBACK_ADDRESSES = Set.of("127.0.0.1", "::1", "0:0:0:0:0:0:0:1");
    private static final Set<String> READ_METHODS = Set.of("GET", "HEAD", "OPTIONS");

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String host = request.getServerName().toLowerCase(Locale.ROOT);
        if (!LOOPBACK_ADDRESSES.contains(request.getRemoteAddr())
                || !LOOPBACK_ADDRESSES.contains(request.getLocalAddr())
                || !LOOPBACK_NAMES.contains(host)
                || request.getServerPort() != request.getLocalPort()
                || !allowedBrowserRequest(request, host)) {
            response.sendError(HttpServletResponse.SC_FORBIDDEN);
            return;
        }

        response.setHeader("Cache-Control", "no-store");
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader("Referrer-Policy", "no-referrer");
        response.setHeader("Content-Security-Policy",
                "default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self' data:; "
                        + "connect-src 'self'; base-uri 'none'; frame-ancestors 'none'; form-action 'self'");
        chain.doFilter(request, response);
    }

    private static boolean allowedBrowserRequest(HttpServletRequest request, String host) {
        var origins = Collections.list(request.getHeaders("Origin"));
        String origin = "http://" + host + (request.getLocalPort() == 80 ? "" : ":" + request.getLocalPort());
        if (!origins.isEmpty() && (origins.size() != 1 || !origin.equals(origins.getFirst()))) {
            return false;
        }

        String site = request.getHeader("Sec-Fetch-Site");
        boolean operatorRoute = request.getServletPath().startsWith("/api/");
        if (operatorRoute && site != null && !"same-origin".equals(site) && !"none".equals(site)) {
            return false;
        }
        boolean browser = !origins.isEmpty() || site != null;
        return !browser || READ_METHODS.contains(request.getMethod())
                || (operatorRoute && "1".equals(request.getHeader("X-Webhook-Inbox-Client")));
    }
}
