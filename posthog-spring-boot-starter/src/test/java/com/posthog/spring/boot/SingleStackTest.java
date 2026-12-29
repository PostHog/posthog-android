package com.posthog.spring.boot;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

import java.io.File;
import java.lang.reflect.InvocationTargetException;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import org.junit.Test;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Most applications have only one of the two web stacks, or none, while the other tests have both. Here each
 * application runs in a class loader without the jars it wouldn't have, so that a class of the starter which
 * needs a missing one can't load either.
 */
public class SingleStackTest {

    private static final String SERVLET = "spring-webmvc|tomcat-embed-.*|jakarta\\.servlet-api|spring-boot-(webmvc|tomcat|servlet)";
    private static final String REACTIVE = "spring-webflux|reactor-.*|reactive-streams|netty-.*|spring-boot-(webflux|reactor.*)";
    private static final String WEB = "spring-web|spring-boot-(web-server|http-converter|http-codec)";

    @Test
    public void runsWithTheServletStackOnly() throws Exception {
        assertCaptures(WebApplicationType.SERVLET, "spring.servlet_filter", "org.springframework.web.reactive.DispatcherHandler", REACTIVE);
    }

    @Test
    public void runsWithTheReactiveStackOnly() throws Exception {
        assertCaptures(WebApplicationType.REACTIVE, "spring.web_filter", "jakarta.servlet.Servlet", SERVLET);
    }

    @Test
    public void runsWithoutAWebStack() throws Exception {
        assertCaptures(
                WebApplicationType.NONE, "spring.application_failed", "org.springframework.http.HttpStatus", SERVLET, REACTIVE, WEB);
    }

    private static void assertCaptures(WebApplicationType type, String source, String missingClass, String... missingJars)
            throws Exception {
        Pattern missing = Pattern.compile("(" + String.join("|", missingJars) + ")-\\d.*\\.jar");
        List<URL> classpath = new ArrayList<>();
        for (String entry : System.getProperty("java.class.path").split(File.pathSeparator)) {
            File file = new File(entry);
            if (!missing.matcher(file.getName()).matches()) {
                classpath.add(file.toURI().toURL());
            }
        }
        ClassLoader original = Thread.currentThread().getContextClassLoader();
        try (FakePostHog postHog = new FakePostHog();
                URLClassLoader loader =
                        new URLClassLoader(classpath.toArray(URL[]::new), ClassLoader.getPlatformClassLoader())) {
            assertThrows(ClassNotFoundException.class, () -> loader.loadClass(missingClass));
            Thread.currentThread().setContextClassLoader(loader);
            Class<?> isolated = loader.loadClass(App.class.getName());
            isolated.getMethod("failOnce", String.class, String[].class)
                    .invoke(null, type.name(), TestApp.arguments(postHog));

            assertEquals(source, postHog.exception("one stack").get("$exception_source"));
        } catch (InvocationTargetException e) {
            throw new AssertionError(e.getCause());
        } finally {
            Thread.currentThread().setContextClassLoader(original);
        }
    }

    /** Runs in the class loader of its own, so it only takes and returns types of the JDK. */
    public static final class App {

        private App() {}

        public static void failOnce(String type, String[] arguments) throws Exception {
            WebApplicationType webType = WebApplicationType.valueOf(type);
            if (webType == WebApplicationType.SERVLET) {
                // The JVM takes only one such factory, and the Tomcat of the other tests has set it.
                Class.forName("org.apache.catalina.webresources.TomcatURLStreamHandlerFactory").getMethod("disable").invoke(null);
            }
            SpringApplicationBuilder app =
                    new SpringApplicationBuilder(webType == WebApplicationType.NONE ? Job.class : Web.class).web(webType);
            if (webType == WebApplicationType.NONE) {
                try {
                    app.run(arguments).close();
                } catch (IllegalStateException e) {
                    // The runner is there to fail.
                }
                return;
            }
            try (ConfigurableApplicationContext context = app.run(arguments)) {
                URI url = URI.create("http://localhost:" + context.getEnvironment().getProperty("local.server.port") + "/fail");
                HttpClient.newHttpClient().send(HttpRequest.newBuilder(url).build(), HttpResponse.BodyHandlers.ofString());
            }
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    static class Job {

        @Bean
        ApplicationRunner failing() {
            return arguments -> {
                throw new IllegalStateException("one stack");
            };
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @Import(FailingController.class)
    static class Web {}

    @RestController
    static class FailingController {

        @GetMapping("/fail")
        String fail() {
            throw new IllegalStateException("one stack");
        }
    }
}
