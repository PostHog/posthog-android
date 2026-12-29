---
"posthog-spring-boot-starter": minor
---

Add `posthog-spring-boot-starter`, which creates the client from `posthog.*` properties and captures the exceptions Spring Boot catches: in Spring MVC and WebFlux requests, filters and views, `@Async` and `@Scheduled` methods, and a failed start. It requires Spring Boot 3.5 or later and Java 17.
