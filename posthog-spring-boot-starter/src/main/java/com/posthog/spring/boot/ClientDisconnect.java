package com.posthog.spring.boot;

import java.util.Set;

/**
 * Tells a visitor who left before the response was complete from an error of the application.
 *
 * <p>Spring's DisconnectedClientHelper also goes by messages such as "connection reset by peer", which a
 * lost database connection has too. That is fine for a log level, but here it would lose real errors, so
 * only the types that servers use for their own client count.
 */
final class ClientDisconnect {

    private static final Set<String> SERVER_SIDE = Set.of(
            "org.apache.catalina.connector.ClientAbortException",
            "org.eclipse.jetty.io.EofException",
            "org.springframework.web.context.request.async.AsyncRequestNotUsableException",
            "reactor.netty.channel.AbortedException");

    /** Below these, the lost connection is one the application opened to another service. */
    private static final Set<String> OUTGOING_CALL = Set.of(
            "org.springframework.web.client.RestClientException",
            "org.springframework.web.reactive.function.client.WebClientException");

    private static final int MAX_CAUSES = 50;

    private ClientDisconnect() {}

    static boolean caused(Throwable exception) {
        Throwable current = exception;
        for (int i = 0; current != null && i < MAX_CAUSES; i++) {
            if (isA(current, OUTGOING_CALL)) {
                return false;
            }
            if (isA(current, SERVER_SIDE)) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private static boolean isA(Throwable exception, Set<String> types) {
        for (Class<?> type = exception.getClass(); type != Object.class; type = type.getSuperclass()) {
            if (types.contains(type.getName())) {
                return true;
            }
        }
        return false;
    }
}
