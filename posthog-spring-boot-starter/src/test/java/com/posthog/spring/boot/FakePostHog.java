package com.posthog.spring.boot;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.zip.GZIPInputStream;

/** An ingestion endpoint that keeps the events it receives. */
final class FakePostHog implements AutoCloseable {

    private final HttpServer server;
    private final List<JsonObject> events = new CopyOnWriteArrayList<>();
    final List<String> requests = new CopyOnWriteArrayList<>();

    FakePostHog() throws IOException {
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/", exchange -> {
            requests.add(exchange.getRequestURI().getPath());
            try (InputStream raw = exchange.getRequestBody()) {
                if (exchange.getRequestURI().getPath().contains("batch")) {
                    try (InputStream unzipped = new GZIPInputStream(raw);
                            InputStreamReader body = new InputStreamReader(unzipped, StandardCharsets.UTF_8)) {
                        for (JsonElement event : JsonParser.parseReader(body).getAsJsonObject().getAsJsonArray("batch")) {
                            events.add(event.getAsJsonObject());
                        }
                    }
                }
            }
            byte[] answer = "{}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, answer.length);
            exchange.getResponseBody().write(answer);
            exchange.close();
        });
        server.start();
    }

    String url() {
        return "http://localhost:" + server.getAddress().getPort();
    }

    /** The exceptions received so far whose message holds {@code message}, after waiting for {@code count} of them. */
    List<CapturedException> exceptions(String message, int count) throws InterruptedException {
        long deadline = System.nanoTime() + 10_000_000_000L;
        while (find(message).size() < count && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        // Long enough for a duplicate or an unwanted capture to show up too.
        Thread.sleep(400);
        return find(message);
    }

    CapturedException exception(String message) throws InterruptedException {
        List<CapturedException> found = exceptions(message, 1);
        if (found.size() != 1) {
            throw new AssertionError("Expected one exception with \"" + message + "\" but got " + found.size() + " of " + events);
        }
        return found.get(0);
    }

    JsonObject event(String name) throws InterruptedException {
        long deadline = System.nanoTime() + 10_000_000_000L;
        while (events(name).isEmpty() && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        List<JsonObject> found = events(name);
        if (found.size() != 1) {
            throw new AssertionError("Expected one event \"" + name + "\" but got " + found.size() + " of " + events);
        }
        return found.get(0);
    }

    List<JsonObject> events(String name) {
        return events.stream().filter(event -> event.get("event").getAsString().equals(name)).toList();
    }

    private List<CapturedException> find(String message) {
        List<CapturedException> found = new ArrayList<>();
        for (JsonObject event : events("$exception")) {
            CapturedException exception = new CapturedException(event);
            if (exception.message().contains(message)) {
                found.add(exception);
            }
        }
        return found;
    }

    @Override
    public void close() {
        server.stop(0);
    }

    record CapturedException(JsonObject event) {

        JsonObject properties() {
            return event.getAsJsonObject("properties");
        }

        private JsonObject first() {
            return properties().getAsJsonArray("$exception_list").get(0).getAsJsonObject();
        }

        String message() {
            return first().has("value") ? first().get("value").getAsString() : "";
        }

        String type() {
            return first().get("type").getAsString();
        }

        String mechanism() {
            JsonObject mechanism = first().getAsJsonObject("mechanism");
            return mechanism.get("type").getAsString() + (mechanism.get("handled").getAsBoolean() ? " handled" : " unhandled");
        }

        String distinctId() {
            return event.get("distinct_id").getAsString();
        }

        /** A property as text, or null when the event has none. */
        String get(String property) {
            JsonElement value = properties().get(property);
            return value == null || value.isJsonNull() ? null : value.getAsString();
        }

        /** The classes of the frames marked as the application's own. */
        List<String> inAppModules() {
            List<String> modules = new ArrayList<>();
            for (JsonElement frame : first().getAsJsonObject("stacktrace").getAsJsonArray("frames")) {
                if (frame.getAsJsonObject().get("in_app").getAsBoolean()) {
                    modules.add(frame.getAsJsonObject().get("module").getAsString());
                }
            }
            return modules;
        }
    }
}
