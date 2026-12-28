# posthog-spring-boot-starter

PostHog [error tracking](https://posthog.com/docs/error-tracking) for Spring Boot. It captures the exceptions that Spring catches before they reach the JVM, and creates the `posthog-server` client for you. It requires Spring Boot 3.5 or later, or 4.x, and Java 17.

```kotlin
implementation("com.posthog:posthog-spring-boot-starter:<version>")
```

```properties
posthog.project-token=<ph_project_token>
posthog.host=https://us.i.posthog.com
```

The environment variables `POSTHOG_PROJECT_TOKEN` and `POSTHOG_HOST` work too. Without a token the client does nothing, so tests and local runs need no setup.

Inject `PostHogInterface` to capture events or evaluate feature flags.

## What it captures

| Where | Captured |
| --- | --- |
| Spring MVC | exceptions of controllers, filters and views, and asynchronous results |
| WebFlux | errors of handlers, functional routes and filters |
| `@Async` | methods that don't return a `Future`, with the visitor of the request that started them |
| `@Scheduled` | methods that throw, and tasks you add with a `SchedulingConfigurer` |
| Startup | the exception that stopped the application |
| Other threads | exceptions that end a thread |

It doesn't change responses, logs or your own exception handlers. It leaves out responses below 500, such as 404s, validation errors and denied access, and visitors who disconnect. When your code already passes an exception to `captureException` and throws it on, it sends no second event, unless the exception ends the main thread and so the application.

Each request exception carries the method, the route pattern, the status, and the person and session of the visitor. These come from the [tracing headers](https://posthog.com/docs/libraries/js/config#tracing-headers) posthog-js adds to requests. Nothing about a visitor is sent when the consent cookie says they opted out.

The headers come from the browser, so they don't prove who the visitor is. `evaluateFlags()` uses them when you pass no distinct ID: pass the ID of the signed-in user when a flag decides about access.

### Page loads

A page load has no tracing headers. Set `posthog.request-context.read-posthog-cookie=true` to read the visitor from the posthog-js cookie then. Exceptions of an anonymous visitor carry their ID without creating a person.

It is off by default, because posthog-js keeps an opt-out in localStorage, which a server can't read. Turn it on when you don't offer an opt-out, or when posthog-js runs with `opt_out_capturing_persistence_type: 'cookie'`. Leave it off with `opt_out_capturing_by_default`: a visitor who never answered has no consent cookie, and would count as opted in.

## Options

| Property | Default | |
| --- | --- | --- |
| `posthog.enabled` | `true` | When `false`, the client does nothing. |
| `posthog.project-token` | `POSTHOG_PROJECT_TOKEN` | |
| `posthog.host` | `POSTHOG_HOST`, else US Cloud | |
| `posthog.personal-api-key` | | Only for local evaluation of feature flags. |
| `posthog.error-tracking.enabled` | `true` | |
| `posthog.error-tracking.in-app-includes` | the packages Spring Boot scans | Package prefixes of your code. |
| `posthog.request-context.enabled` | `true` | Reads the visitor of a request. Turn it off to open the `PostHogRequestContext` yourself. |
| `posthog.request-context.read-posthog-cookie` | `false` | Uses the posthog-js cookie when a request has no tracing headers. |

For any other option, declare a `PostHogConfigCustomizer` bean. To build the client yourself, declare a `PostHogInterface` bean: the starter then uses yours. Set `captureUncaughtExceptions(true)` on it to keep the last row of the first table. If the bean wraps the client, set `posthog.project-token` too: the starter needs the token to find the consent cookie, and sends nothing about visitors without it. With several such beans, mark one `@Primary`: the starter captures nothing otherwise.

## Limits

- In WebFlux, a 5xx that your own `@ExceptionHandler` answers isn't captured. Call `captureException` there.
- In WebFlux, events you capture yourself don't get the visitor of the request. Pass the distinct ID.
- Kafka and RabbitMQ listeners aren't covered.
- When a bean stops the application from starting, the exception isn't captured if you have a client bean of your own, or a `PostHogConfigCustomizer` that hasn't run yet, because `beforeSend` hooks could be left out. A warning says so.
- Exceptions of servlet filters ordered before `Ordered.HIGHEST_PRECEDENCE + 2` aren't captured. The starter runs there, inside the filter with which Spring Boot traces requests, so that exceptions carry the trace.
- Tasks that your code hands to a `TaskScheduler` or an executor itself are only captured when their exception ends a thread. Call `captureException` in them.
- `@Scheduled` methods that fail while the application shuts down, or that return a publisher with an error, aren't captured. For the latter, call `captureException` in `doOnError`.
- Errors that Reactor drops, such as those of a `subscribe()` without an error consumer, are only logged. Reactor has one hook for them in the whole JVM, so setting it is up to your application:

  ```java
  Hooks.onErrorDropped(error -> {
      logger.error("Reactor dropped an error", error);
      postHog.captureException(Exceptions.isErrorCallbackNotImplemented(error) ? error.getCause() : error);
  });
  ```
