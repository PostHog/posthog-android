package com.posthog.spring.boot;

import com.posthog.server.PostHog;
import com.posthog.server.PostHogInterface;
import com.posthog.spring.boot.ExceptionReporter.Boundary;
import java.util.HashMap;
import java.util.Map;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.http.HttpCookie;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.web.ErrorResponse;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import org.springframework.web.util.pattern.PathPattern;
import reactor.core.publisher.Mono;

/**
 * The outermost WebFlux filter. It sees every error no handler of the application resolved, on whatever
 * thread it happened, and passes it on to Spring Boot's error handler.
 */
final class PostHogWebFilter implements WebFilter, Ordered {

    private static final String ROUTE = "org.springframework.web.reactive.HandlerMapping.bestMatchingPattern";

    private final PostHogInterface postHog;
    private final VisitorResolver visitors;
    private final ExceptionReporter reporter;

    PostHogWebFilter(PostHogInterface postHog, VisitorResolver visitors, ExceptionReporter reporter) {
        this.postHog = postHog;
        this.visitors = visitors;
        this.reporter = reporter;
    }

    @Override
    public int getOrder() {
        return HIGHEST_PRECEDENCE;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        return chain.filter(exchange).doOnError(exception -> report(exception, exchange));
    }

    private void report(Throwable exception, ServerWebExchange exchange) {
        int status = status(exception);
        if (status < 500 || ClientDisconnect.caused(exception)) {
            return;
        }
        ServerHttpRequest request = exchange.getRequest();
        String token = postHog instanceof PostHog client ? client.getProjectToken() : null;
        Visitor visitor = visitors.resolve(token, request.getHeaders()::getFirst, name -> cookie(request, name));
        Map<String, Object> properties = new HashMap<>();
        properties.put("$request_method", request.getMethod().name());
        properties.put("$response_status_code", status);
        // The pattern, such as /orders/{id}: the path itself can hold a token or personal data.
        if (exchange.getAttribute(ROUTE) instanceof PathPattern route) {
            properties.put("$request_path", route.getPatternString());
        }
        String userAgent = request.getHeaders().getFirst("User-Agent");
        if (!visitor.optedOut() && userAgent != null) {
            properties.put("$user_agent", userAgent);
        }
        reporter.report(exception, Boundary.WEB_FILTER, visitor, properties);
    }

    /** The status Spring Boot answers an unresolved exception with. */
    private static int status(Throwable exception) {
        if (exception instanceof ErrorResponse response) {
            return response.getStatusCode().value();
        }
        ResponseStatus status = AnnotatedElementUtils.findMergedAnnotation(exception.getClass(), ResponseStatus.class);
        return status == null ? 500 : status.code().value();
    }

    private static String cookie(ServerHttpRequest request, String name) {
        HttpCookie cookie = request.getCookies().getFirst(name);
        return cookie == null ? null : cookie.getValue();
    }
}
