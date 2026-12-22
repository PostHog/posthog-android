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
 * The outermost filter, so it also sees what other filters and the view throw. It changes nothing about
 * the response: the exception goes on to the container, which logs it and renders the error page.
 */
final class PostHogServletFilter extends OncePerRequestFilter implements Ordered {

    static final String EXCEPTION = PostHogServletFilter.class.getName() + ".exception";
    private static final String REPORTED = PostHogServletFilter.class.getName() + ".reported";
    private static final String ROUTE = "org.springframework.web.servlet.HandlerMapping.bestMatchingPattern";

    private final PostHogInterface postHog;
    private final VisitorResolver visitors;
    private final ExceptionReporter reporter;

    /** @param reporter null when error tracking is off, and then the filter only opens the request context */
    PostHogServletFilter(PostHogInterface postHog, VisitorResolver visitors, ExceptionReporter reporter) {
        this.postHog = postHog;
        this.visitors = visitors;
        this.reporter = reporter;
    }

    @Override
    public int getOrder() {
        return HIGHEST_PRECEDENCE;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return postHog instanceof PostHog client && client.getProjectToken() == null;
    }

    /** The result of a Callable, a DeferredResult or a streamed body comes back in a dispatch of its own. */
    @Override
    protected boolean shouldNotFilterAsyncDispatch() {
        return false;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Visitor visitor = visitors.resolve(request::getHeader, name -> cookie(request, name));
        WebAsyncManager async = WebAsyncUtils.getAsyncManager(request);
        if (async.getCallableInterceptor(CallableContext.class) == null) {
            async.registerCallableInterceptor(CallableContext.class, new CallableContext(visitor, request));
        }
        try (PostHogRequestContext.Scope ignored = PostHogRequestContext.beginScope(postHog, visitor.asContext(), true)) {
            chain.doFilter(request, response);
        } catch (IOException | ServletException | RuntimeException | Error exception) {
            report(cause(exception), Boundary.SERVLET_FILTER, visitor, request, 500);
            throw exception;
        }
        if (!isAsyncStarted(request)
                && response.getStatus() >= 500
                && request.getAttribute(EXCEPTION) instanceof Throwable exception) {
            report(cause(exception), Boundary.EXCEPTION_RESOLVER, visitor, request, response.getStatus());
        }
    }

    /** Spring wraps what a controller or view throws in a ServletException. */
    private static Throwable cause(Throwable exception) {
        return exception instanceof ServletException && exception.getCause() != null ? exception.getCause() : exception;
    }

    private void report(Throwable exception, Boundary boundary, Visitor visitor, HttpServletRequest request, int status) {
        if (reporter == null || ClientDisconnect.caused(exception) || request.getAttribute(REPORTED) == exception) {
            return;
        }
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

    /**
     * A controller can return a Callable, which Spring runs on another thread. This opens the request
     * context there, and notes when the application captured the exception on that thread itself.
     */
    private final class CallableContext implements CallableProcessingInterceptor {

        private final Visitor visitor;
        private final HttpServletRequest request;
        private PostHogRequestContext.Scope scope;

        CallableContext(Visitor visitor, HttpServletRequest request) {
            this.visitor = visitor;
            this.request = request;
        }

        @Override
        public <T> void preProcess(NativeWebRequest webRequest, Callable<T> task) {
            scope = PostHogRequestContext.beginScope(postHog, visitor.asContext(), true);
        }

        @Override
        public <T> void postProcess(NativeWebRequest webRequest, Callable<T> task, Object result) {
            scope.close();
            if (result instanceof Throwable exception
                    && postHog instanceof PostHog client
                    && client.consumeReportedByApp(exception)) {
                request.setAttribute(REPORTED, exception);
            }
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
