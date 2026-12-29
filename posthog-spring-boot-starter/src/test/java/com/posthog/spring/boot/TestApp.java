package com.posthog.spring.boot;

import com.posthog.server.PostHogInterface;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
            return new TestApp(postHog, run(type, List.of(application, SendAtOnce.class), postHog, properties));
        } catch (RuntimeException e) {
            postHog.close();
            throw e;
        }
    }

    static ConfigurableApplicationContext run(
            WebApplicationType type, List<Class<?>> sources, FakePostHog postHog, String... properties) {
        return builder(type, sources).run(arguments(postHog, properties));
    }

    static SpringApplicationBuilder builder(WebApplicationType type, List<Class<?>> sources) {
        return new SpringApplicationBuilder(sources.toArray(Class<?>[]::new)).web(type);
    }

    /** The properties as arguments, which win over the environment variables of the machine that runs the tests. */
    static String[] arguments(FakePostHog postHog, String... properties) {
        Map<String, String> all = new LinkedHashMap<>(Map.of(
                "server.port", "0",
                "spring.main.banner-mode", "off",
                "spring.jmx.enabled", "false",
                "posthog.project-token", TOKEN,
                "POSTHOG_PROJECT_TOKEN", "",
                "posthog.host", postHog.url()));
        for (String property : properties) {
            all.put(property.substring(0, property.indexOf('=')), property.substring(property.indexOf('=') + 1));
        }
        return all.entrySet().stream().map(property -> "--" + property).toArray(String[]::new);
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
