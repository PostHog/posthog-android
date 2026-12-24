package com.posthog.spring.boot;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.google.gson.JsonObject;
import com.posthog.server.PostHogInterface;
import com.posthog.spring.boot.FakePostHog.CapturedException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import org.apache.catalina.connector.ClientAbortException;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;
import org.springframework.boot.SpringBootVersion;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.Ordered;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.async.DeferredResult;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.ModelAndView;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;
import org.springframework.web.servlet.view.AbstractView;

public class ServletApplicationTest {

    private static final String[] VISITOR = {"X-POSTHOG-DISTINCT-ID", "user-1", "X-POSTHOG-SESSION-ID", "session-1"};

    private static TestApp app;

    @BeforeClass
    public static void start() throws IOException {
        app = TestApp.start(WebApplicationType.SERVLET, Shop.class);
    }

    @AfterClass
    public static void stop() {
        app.close();
    }

    @Test
    public void runsOnTheSpringBootTheTaskNames() {
        assertEquals(System.getProperty("posthog.expectedSpringBoot"), SpringBootVersion.getVersion());
    }

    @Test
    public void capturesAnUnresolvedControllerException() throws Exception {
        HttpResponse<String> response = app.get("/orders/42/pay?card=secret", VISITOR);

        assertEquals(500, response.statusCode());
        assertTrue(response.body(), response.body().contains("\"path\":\"/orders/42/pay\""));
        CapturedException exception = app.postHog.exception("payment of 42");
        assertEquals("middleware unhandled", exception.mechanism());
        assertEquals("spring.servlet_filter", exception.get("$exception_source"));
        assertEquals("user-1", exception.distinctId());
        assertEquals("session-1", exception.get("$session_id"));
        assertEquals("/orders/{id}/pay", exception.get("$request_path"));
        assertEquals("GET", exception.get("$request_method"));
        assertEquals("500", exception.get("$response_status_code"));
        assertEquals("true", exception.get("$geoip_disable"));
        assertFalse(exception.event().toString().contains("secret"));
        assertEquals("still open", exception.get("request_span"));
    }

    @Test
    public void capturesA5xxThatAHandlerAnswers() throws Exception {
        assertEquals(502, app.get("/carrier").statusCode());
        assertEquals("middleware handled", app.postHog.exception("carrier down").mechanism());

        assertEquals(503, app.get("/handled/503").statusCode());
        CapturedException handled = app.postHog.exception("handled as 503");
        assertEquals("spring.handler_exception_resolver", handled.get("$exception_source"));
        assertEquals("503", handled.get("$response_status_code"));
    }

    @Test
    public void capturesWhatFiltersAndViewsThrow() throws Exception {
        assertEquals(500, app.get("/orders", "X-Region", "nowhere").statusCode());
        CapturedException filter = app.postHog.exception("region nowhere");
        assertEquals("IllegalArgumentException", filter.type());
        assertNull(filter.get("$request_path"));

        assertEquals(500, app.get("/page").statusCode());
        assertEquals("/page", app.postHog.exception("template is broken").get("$request_path"));
    }

    @Test
    public void capturesWhatAnAsynchronousResultThrows() throws Exception {
        assertEquals(500, app.get("/callable", VISITOR).statusCode());
        CapturedException exception = app.postHog.exception("callable failed");
        assertEquals("user-1", exception.distinctId());
    }

    @Test
    public void aCallableKeepsTheVisitorAndIsNotReportedTwice() throws Exception {
        assertEquals(500, app.get("/callable/captured", VISITOR).statusCode());

        CapturedException exception = app.postHog.exception("callable captured it");
        assertNull(exception.get("$exception_source"));
        assertEquals("user-1", exception.distinctId());
        assertEquals("session-1", exception.get("$session_id"));
    }

    @Test
    public void otherAsynchronousResultsAreNotReportedTwiceEither() throws Exception {
        for (String result : List.of("future", "deferred", "servlet-exception")) {
            assertEquals(500, app.get("/captured/" + result, VISITOR).statusCode());

            assertNull(result, app.postHog.exception(result + " captured it").get("$exception_source"));
        }
        assertEquals(List.of(), app.postHog.exceptions("its cause", 0));
    }

    @Test
    public void leavesExpectedErrorsAlone() throws Exception {
        assertEquals(404, app.get("/annotated-404").statusCode());
        assertEquals(409, app.get("/handled/409").statusCode());
        assertEquals(400, app.get("/orders/42/status?code=x").statusCode());
        assertEquals(404, app.get("/no-such-page").statusCode());

        assertEquals(List.of(), app.postHog.exceptions("annotated not found", 0));
        assertEquals(List.of(), app.postHog.exceptions("handled as 409", 0));
        assertEquals(List.of(), app.postHog.exceptions("no-such-page", 0));
        assertEquals(List.of(), app.postHog.exceptions("status", 0));
    }

    @Test
    public void leavesAVisitorWhoDisconnectsAlone() throws Exception {
        HttpResponse<InputStream> response = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()
                .send(HttpRequest.newBuilder(URI.create(app.url("/stream"))).timeout(Duration.ofSeconds(5)).build(),
                        HttpResponse.BodyHandlers.ofInputStream());
        response.body().read();
        response.body().close();

        // The same outside Spring MVC, where nothing resolves it and it leaves the filter chain.
        app.get("/orders", "X-Region", "disconnected");

        assertEquals(List.of(), app.postHog.exceptions("Broken pipe", 0));
        assertEquals(List.of(), app.postHog.exceptions("ServletOutputStream", 0));
    }

    @Test
    public void capturesALostConnectionToAnotherService() throws Exception {
        assertEquals(500, app.get("/orders", "X-Region", "database").statusCode());

        app.postHog.exception("query failed");
    }

    @Test
    public void sendsOneEventWhenTheApplicationCapturedItItself() throws Exception {
        for (int i = 1; i <= 2; i++) {
            assertEquals(500, app.get("/captured-by-app", VISITOR).statusCode());
            List<CapturedException> found = app.postHog.exceptions("reported by hand", i);
            assertEquals(i, found.size());
            assertNull(found.get(i - 1).get("$exception_source"));
            assertEquals("user-1", found.get(i - 1).distinctId());
            assertEquals("session-1", found.get(i - 1).get("$session_id"));
        }
    }

    @Test
    public void eventsOfTheRequestCarryItsVisitor() throws Exception {
        app.get("/event/from-header", VISITOR);
        app.get("/callable/event", VISITOR);

        for (String name : List.of("from-header", "from-callable")) {
            JsonObject event = app.postHog.event(name);
            assertEquals("user-1", event.get("distinct_id").getAsString());
            assertEquals("session-1", event.getAsJsonObject("properties").get("$session_id").getAsString());
        }
    }

    @Test
    public void leavesTheCookieAloneByDefault() throws Exception {
        String identified = cookie("cookie-user", "identified");
        app.get("/event/without-cookie", "Cookie", identified);
        app.get("/orders/without-cookie/pay", "Cookie", identified);

        assertFalse(app.postHog.event("without-cookie").toString().contains("cookie-user"));
        assertFalse(app.postHog.event("without-cookie").toString().contains("session-c"));
        String exception = app.postHog.exception("payment of without-cookie").event().toString();
        assertFalse(exception.contains("cookie-user"));
        assertFalse(exception.contains("session-c"));
    }

    @Test
    public void readsTheVisitorOfAPageLoadFromTheCookieWhenAllowed() throws Exception {
        try (TestApp app = TestApp.start(
                WebApplicationType.SERVLET, Shop.class, "posthog.request-context.read-posthog-cookie=true")) {
            app.get("/orders/identified/pay", "Cookie", cookie("cookie-user", "identified"));
            CapturedException identified = app.postHog.exception("payment of identified");
            assertEquals("cookie-user", identified.distinctId());
            assertNull(identified.get("$process_person_profile"));

            String anonymous = cookie("anonymous-7", "anonymous");
            app.get("/orders/anonymous/pay", "Cookie", anonymous);
            CapturedException exception = app.postHog.exception("payment of anonymous");
            assertEquals("anonymous-7", exception.distinctId());
            assertEquals("session-c", exception.get("$session_id"));
            assertEquals("false", exception.get("$process_person_profile"));

            // An event would create a person for the anonymous ID.
            app.get("/event/anonymous", "Cookie", anonymous);
            assertFalse(app.postHog.event("anonymous").toString().contains("anonymous-7"));
            assertTrue(app.postHog.event("anonymous").toString().contains("session-c"));

            app.get("/orders/opted-out/pay", "Cookie", anonymous + "; __ph_opt_in_out_" + TestApp.TOKEN + "=0", "User-Agent", "secret-browser");
            CapturedException optedOut = app.postHog.exception("payment of opted-out");
            assertFalse(optedOut.event().toString().contains("anonymous-7"));
            assertFalse(optedOut.event().toString().contains("secret-browser"));
            assertNull(optedOut.get("$session_id"));
            assertEquals("false", optedOut.get("$process_person_profile"));
        }
    }

    private static String cookie(String distinctId, String userState) {
        long now = System.currentTimeMillis();
        return "ph_phc_testtoken_posthog=" + VisitorResolverTest.state(distinctId, userState, now, now);
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @Import({Orders.class, Handlers.class})
    static class Shop {

        /** Stands for the filter in which Spring Boot traces a request, at the same place. */
        @Bean
        TracingFilter tracingFilter() {
            return new TracingFilter();
        }

        @Bean
        PostHogConfigCustomizer noteSpan() {
            return config -> config.addBeforeSend(event -> {
                event.getProperties().put("request_span", TracingFilter.open.get() == null ? "closed" : "still open");
                return event;
            });
        }

        @Bean
        OncePerRequestFilter regionFilter() {
            return new OncePerRequestFilter() {
                @Override
                protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                        throws ServletException, IOException {
                    if ("disconnected".equals(request.getHeader("X-Region"))) {
                        throw new ClientAbortException(new IOException("Broken pipe"));
                    }
                    if ("database".equals(request.getHeader("X-Region"))) {
                        throw new IllegalStateException("query failed", new IOException("Connection reset by peer"));
                    }
                    if (request.getHeader("X-Region") != null) {
                        throw new IllegalArgumentException("region " + request.getHeader("X-Region"));
                    }
                    chain.doFilter(request, response);
                }
            };
        }
    }

    static class TracingFilter extends OncePerRequestFilter implements Ordered {

        static final ThreadLocal<Boolean> open = new ThreadLocal<>();

        @Override
        public int getOrder() {
            return HIGHEST_PRECEDENCE + 1;
        }

        @Override
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                throws ServletException, IOException {
            open.set(true);
            try {
                chain.doFilter(request, response);
            } finally {
                open.remove();
            }
        }
    }

    @RestController
    static class Orders {

        private final PostHogInterface postHog;

        Orders(PostHogInterface postHog) {
            this.postHog = postHog;
        }

        @GetMapping("/orders/{id}/pay")
        String pay(@PathVariable("id") String id) {
            throw new IllegalStateException("payment of " + id);
        }

        @GetMapping("/orders/{id}/status")
        String status(@PathVariable("id") String id, @RequestParam("code") int code) {
            return id + code;
        }

        @GetMapping("/carrier")
        String carrier() {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "carrier down");
        }

        @GetMapping("/handled/{status}")
        String handled(@PathVariable("status") int status) {
            throw new HandledException(status);
        }

        @GetMapping("/annotated-404")
        String annotated() {
            throw new MissingException();
        }

        @GetMapping("/page")
        ModelAndView page() {
            return new ModelAndView(new AbstractView() {
                @Override
                protected void renderMergedOutputModel(Map<String, Object> model, HttpServletRequest request, HttpServletResponse response) {
                    throw new IllegalStateException("template is broken");
                }
            });
        }

        @GetMapping("/callable")
        Callable<String> callable() {
            return () -> {
                throw new IllegalStateException("callable failed");
            };
        }

        @GetMapping("/callable/captured")
        Callable<String> capturedCallable() {
            return () -> {
                IllegalStateException exception = new IllegalStateException("callable captured it");
                postHog.captureException(exception);
                throw exception;
            };
        }

        private <T extends Throwable> T captured(T exception) {
            postHog.captureException(exception);
            return exception;
        }

        @GetMapping("/captured/future")
        CompletableFuture<String> future() {
            return CompletableFuture.supplyAsync(() -> {
                throw captured(new IllegalStateException("future captured it"));
            });
        }

        @GetMapping("/captured/deferred")
        DeferredResult<String> deferred() {
            DeferredResult<String> result = new DeferredResult<>();
            new Thread(() -> result.setErrorResult(captured(new IllegalStateException("deferred captured it")))).start();
            return result;
        }

        @GetMapping("/captured/servlet-exception")
        Callable<String> servletException() {
            return () -> {
                throw captured(new ServletException("servlet-exception captured it", new IllegalStateException("its cause")));
            };
        }

        @GetMapping("/callable/event")
        Callable<String> callableEvent() {
            return () -> {
                postHog.capture("from-callable");
                return "ok";
            };
        }

        @GetMapping("/stream")
        StreamingResponseBody stream() {
            return out -> {
                for (int i = 0; i < 200; i++) {
                    out.write("x".repeat(20_000).getBytes(StandardCharsets.UTF_8));
                    out.flush();
                }
            };
        }

        private static final RuntimeException REUSED = new IllegalStateException("reported by hand");

        @GetMapping("/captured-by-app")
        String capturedByApp() {
            postHog.captureException(REUSED);
            throw REUSED;
        }

        @GetMapping("/event/{name}")
        String event(@PathVariable("name") String name) {
            postHog.capture(name);
            return name;
        }
    }

    @RestControllerAdvice
    static class Handlers {

        @ExceptionHandler(HandledException.class)
        ResponseEntity<String> handle(HandledException exception) {
            return ResponseEntity.status(exception.status).body("handled");
        }
    }

    static class HandledException extends RuntimeException {

        final int status;

        HandledException(int status) {
            super("handled as " + status);
            this.status = status;
        }
    }

    @ResponseStatus(HttpStatus.NOT_FOUND)
    static class MissingException extends RuntimeException {

        MissingException() {
            super("annotated not found");
        }
    }
}
