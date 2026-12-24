package com.posthog.spring.boot;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.posthog.server.PostHogInterface;
import com.posthog.spring.boot.FakePostHog.CapturedException;
import java.io.IOException;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerResponse;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.WebFilter;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

public class ReactiveApplicationTest {

    private static final String[] VISITOR = {"X-POSTHOG-DISTINCT-ID", "user-1", "X-POSTHOG-SESSION-ID", "session-1"};

    private static TestApp app;

    @BeforeClass
    public static void start() throws IOException {
        app = TestApp.start(WebApplicationType.REACTIVE, Ferries.class);
    }

    @AfterClass
    public static void stop() {
        app.close();
    }

    @Test
    public void capturesAHandlerThatFailsOnAnotherThread() throws Exception {
        HttpResponse<String> response = app.get("/ferries/7/seats", VISITOR);

        assertEquals(500, response.statusCode());
        assertTrue(response.body(), response.body().contains("\"path\":\"/ferries/7/seats\""));
        CapturedException exception = app.postHog.exception("seats of 7");
        assertEquals("middleware unhandled", exception.mechanism());
        assertEquals("spring.web_filter", exception.get("$exception_source"));
        assertEquals("user-1", exception.distinctId());
        assertEquals("session-1", exception.get("$session_id"));
        assertEquals("/ferries/{id}/seats", exception.get("$request_path"));
    }

    @Test
    public void sendsOneEventWhenTheApplicationCapturedItItself() throws Exception {
        assertEquals(500, app.get("/captured-by-app", VISITOR).statusCode());

        assertNull(app.postHog.exception("captured on another thread").get("$exception_source"));
    }

    @Test
    public void capturesFunctionalRoutesFiltersAnd5xxStatuses() throws Exception {
        assertEquals(500, app.get("/tides/9").statusCode());
        assertEquals("/tides/{port}", app.postHog.exception("tides of 9").get("$request_path"));

        assertEquals(500, app.get("/ferries/7/seats", "X-Version", "broken").statusCode());
        assertNull(app.postHog.exception("version broken").get("$request_path"));

        assertEquals(502, app.get("/status/502").statusCode());
        assertEquals("502", app.postHog.exception("status 502").get("$response_status_code"));
    }

    @Test
    public void leavesExpectedErrorsAlone() throws Exception {
        assertEquals(404, app.get("/status/404").statusCode());
        assertEquals(404, app.get("/no-such-page").statusCode());

        assertEquals(List.of(), app.postHog.exceptions("status 404", 0));
        assertEquals(List.of(), app.postHog.exceptions("no-such-page", 0));
    }

    @Test
    public void capturesAnErrorReactorDrops() throws Exception {
        assertEquals(200, app.get("/book").statusCode());

        CapturedException exception = app.postHog.exception("mail not sent");
        assertEquals("IllegalStateException", exception.type());
        assertEquals("reactor.on_error_dropped", exception.get("$exception_source"));
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @Import(FerryController.class)
    static class Ferries {

        @Bean
        RouterFunction<ServerResponse> tides() {
            return RouterFunctions.route()
                    .GET("/tides/{port}", request -> {
                        throw new IllegalStateException("tides of " + request.pathVariable("port"));
                    })
                    .build();
        }

        @Bean
        WebFilter versionFilter() {
            return (exchange, chain) -> {
                String version = exchange.getRequest().getHeaders().getFirst("X-Version");
                if (version != null) {
                    throw new IllegalArgumentException("version " + version);
                }
                return chain.filter(exchange);
            };
        }
    }

    @RestController
    static class FerryController {

        private final PostHogInterface postHog;

        FerryController(PostHogInterface postHog) {
            this.postHog = postHog;
        }

        @GetMapping("/captured-by-app")
        Mono<String> capturedByApp() {
            return Mono.<String>fromCallable(() -> {
                IllegalStateException exception = new IllegalStateException("captured on another thread");
                postHog.captureException(exception);
                throw exception;
            }).subscribeOn(Schedulers.boundedElastic()).publishOn(Schedulers.parallel());
        }

        @GetMapping("/ferries/{id}/seats")
        Mono<String> seats(@PathVariable("id") String id) {
            return Mono.delay(Duration.ofMillis(20)).map(tick -> {
                throw new IllegalStateException("seats of " + id);
            });
        }

        @GetMapping("/status/{status}")
        Mono<String> status(@PathVariable("status") int status) {
            return Mono.error(new ResponseStatusException(HttpStatus.valueOf(status), "status " + status));
        }

        @GetMapping("/book")
        Mono<String> book() {
            Mono.delay(Duration.ofMillis(20)).map(tick -> {
                throw new IllegalStateException("mail not sent");
            }).subscribe();
            return Mono.just("booked");
        }
    }
}
