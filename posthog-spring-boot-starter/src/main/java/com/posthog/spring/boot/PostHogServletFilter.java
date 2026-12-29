package com.posthog.spring.boot;

import com.posthog.server.PostHog;
import com.posthog.server.PostHogInterface;
import com.posthog.server.PostHogRequestContext;
import com.posthog.spring.boot.ExceptionReporter.Boundary;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Callable;
import org.springframework.core.Ordered;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.context.request.async.CallableProcessingInterceptor;
import org.springframework.web.context.request.async.WebAsyncManager;
import org.springframework.web.context.request.async.WebAsyncUtils;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * One of the outermost filters, so it also sees what other filters and the view throw. It changes nothing
 * about the response: the exception goes on to the container, which logs it and renders the error page.
 */
final class PostHogServletFilter extends OncePerRequestFilter implements Ordered {

    static final String EXCEPTION = PostHogServletFilter.class.getName() + ".exception";
    private static final String ROUTE = "org.springframework.web.servlet.HandlerMapping.bestMatchingPattern";

    private final PostHogInterface postHog;
    private final boolean opensContext;
    private final VisitorResolver visitors;
    private final ExceptionReporter reporter;

    /**
     * @param opensContext false when the application turned the request context off, and may open its own
     * @param reporter null when error tracking is off, and then the filter only opens the request context
     */
    PostHogServletFilter(
            PostHogInterface postHog, boolean opensContext, VisitorResolver visitors, ExceptionReporter reporter) {
        this.postHog = postHog;
        this.opensContext = opensContext;
        this.visitors = visitors;
        this.reporter = reporter;
    }

    @Override
    public int getOrder() {
        // Right inside the filter with which Spring Boot traces a request, so that exceptions carry its trace.
        return HIGHEST_PRECEDENCE + 2;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !opensContext && reporter == null
                || postHog instanceof PostHog client && client.getProjectToken() == null;
    }

    /** The result of a Callable, a DeferredResult or a streamed body comes back in a dispatch of its own. */
    @Override
    protected boolean shouldNotFilterAsyncDispatch() {
        return false;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        // Also reports within the context, so that an exception doesn't get the visitor of one further out.
        try (PostHogRequestContext.Scope ignored = opensContext ? openContext(request) : null) {
            try {
                chain.doFilter(request, response);
            } catch (IOException | ServletException | RuntimeException | Error exception) {
                report(exception, Boundary.SERVLET_FILTER, request, 500);
                throw exception;
            }
            if (!isAsyncStarted(request)
                    && response.getStatus() >= 500
                    && request.getAttribute(EXCEPTION) instanceof Throwable exception) {
                report(exception, Boundary.EXCEPTION_RESOLVER, request, response.getStatus());
            }
        }
    }

    private PostHogRequestContext.Scope openContext(HttpServletRequest request) {
        Visitor visitor = visitor(request);
        WebAsyncManager async = WebAsyncUtils.getAsyncManager(request);
        if (async.getCallableInterceptor(CallableContext.class) == null) {
            async.registerCallableInterceptor(CallableContext.class, new CallableContext(visitor));
        }
        return PostHogRequestContext.beginScope(postHog, visitor.asContext(), true);
    }

    private Visitor visitor(HttpServletRequest request) {
        return visitors.resolve(request::getHeader, name -> cookie(request, name));
    }

    /** Spring wraps what a controller or view throws in a ServletException. */
    private static Throwable cause(Throwable exception) {
        return exception instanceof ServletException && exception.getCause() != null ? exception.getCause() : exception;
    }

    private void report(Throwable thrown, Boundary boundary, HttpServletRequest request, int status) {
        Throwable exception = cause(thrown);
        if (reporter == null || ClientDisconnect.caused(exception)) {
            return;
        }
        // The application can have captured either of the two.
        if (exception != thrown && reporter.consumeReported(thrown)) {
            return;
        }
        Visitor visitor = visitor(request);
        Map<String, Object> properties = new HashMap<>();
        properties.put("$request_method", request.getMethod());
        properties.put("$response_status_code", status);
        // The pattern, such as /orders/{id}: the path itself can hold a token or personal data.
        if (request.getAttribute(ROUTE) instanceof String route) {
            properties.put("$request_path", route);
        }
        if (!visitor.optedOut() && request.getHeader("User-Agent") != null) {
            properties.put("$user_agent", request.getHeader("User-Agent"));
        }
        reporter.report(exception, boundary, visitor, properties);
    }

    /** A controller can return a Callable, which Spring runs on another thread. This opens the context there. */
    private final class CallableContext implements CallableProcessingInterceptor {

        private final Visitor visitor;
        private PostHogRequestContext.Scope scope;

        CallableContext(Visitor visitor) {
            this.visitor = visitor;
        }

        @Override
        public <T> void preProcess(NativeWebRequest webRequest, Callable<T> task) {
            scope = PostHogRequestContext.beginScope(postHog, visitor.asContext(), true);
        }

        @Override
        public <T> void postProcess(NativeWebRequest webRequest, Callable<T> task, Object result) {
            scope.close();
        }
    }

    private static String cookie(HttpServletRequest request, String name) {
        Cookie[] cookies = request.getCookies();
        if (cookies != null) {
            for (Cookie cookie : cookies) {
                if (cookie.getName().equals(name)) {
                    return cookie.getValue();
                }
            }
        }
        return null;
    }
}
