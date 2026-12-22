package com.posthog.spring.boot;

import com.posthog.server.PostHogInterface;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** A Spring Boot application on a free port that sends to a {@link FakePostHog}. */
final class TestApp implements AutoCloseable {

    static final String TOKEN = "phc_testtoken";

    final FakePostHog postHog;
    final ConfigurableApplicationContext context;
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    private TestApp(FakePostHog postHog, ConfigurableApplicationContext context) {
        this.postHog = postHog;
        this.context = context;
    }

    static TestApp start(WebApplicationType type, Class<?> application, String... properties) throws IOException {
        FakePostHog postHog = new FakePostHog();
        try {
            return new TestApp(
                    postHog, builder(type, application, postHog, properties).sources(SendAtOnce.class).run());
        } catch (RuntimeException e) {
            postHog.close();
            throw e;
        }
    }

    static SpringApplicationBuilder builder(WebApplicationType type, Class<?> application, FakePostHog postHog, String... properties) {
        List<String> all = new ArrayList<>(List.of(
                "server.port=0",
                "spring.main.banner-mode=off",
                "spring.jmx.enabled=false",
                "posthog.project-token=" + TOKEN,
                "posthog.host=" + postHog.url()));
        all.addAll(List.of(properties));
        return new SpringApplicationBuilder(application).web(type).properties(all.toArray(String[]::new));
    }

    HttpResponse<String> get(String path, String... headers) throws IOException, InterruptedException {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url(path)));
        if (headers.length > 0) {
            request.headers(headers);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    String url(String path) {
        return "http://localhost:" + context.getEnvironment().getProperty("local.server.port") + path;
    }

    PostHogInterface client() {
        return context.getBean(PostHogInterface.class);
    }

    @Override
    public void close() {
        context.close();
        postHog.close();
    }

    @Configuration(proxyBeanMethods = false)
    static class SendAtOnce {

        @Bean
        PostHogConfigCustomizer sendAtOnce() {
            return config -> config.setFlushAt(1);
        }
    }
}
