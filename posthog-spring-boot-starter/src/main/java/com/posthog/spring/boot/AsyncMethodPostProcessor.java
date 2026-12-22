package com.posthog.spring.boot;

import com.posthog.server.PostHogInterface;
import com.posthog.server.PostHogRequestContext;
import com.posthog.server.PostHogRequestContextData;
import com.posthog.spring.boot.ExceptionReporter.Boundary;
import java.util.concurrent.Future;
import org.aopalliance.intercept.MethodInterceptor;
import org.aopalliance.intercept.MethodInvocation;
import org.springframework.aop.Advisor;
import org.springframework.aop.Pointcut;
import org.springframework.aop.ProxyMethodInvocation;
import org.springframework.aop.framework.Advised;
import org.springframework.aop.support.DefaultPointcutAdvisor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.scheduling.annotation.AsyncAnnotationAdvisor;

/**
 * Surrounds Spring's own {@code @Async} advice on the proxies it already made: one interceptor runs on
 * the caller's thread and notes its request context, the other runs on the task's thread, restores that
 * context and captures what the method throws. The executor and the application's {@code AsyncConfigurer}
 * stay as they are.
 *
 * <p>Not ordered on purpose: Spring then runs it after the ordered processor that makes the proxies.
 */
final class AsyncMethodPostProcessor implements BeanPostProcessor {

    private static final String CONTEXT = AsyncMethodPostProcessor.class.getName() + ".context";

    private final ObjectProvider<PostHogInterface> postHog;
    private final ObjectProvider<ExceptionReporter> reporter;

    AsyncMethodPostProcessor(ObjectProvider<PostHogInterface> postHog, ObjectProvider<ExceptionReporter> reporter) {
        this.postHog = postHog;
        this.reporter = reporter;
    }

    @Override
    public Object postProcessAfterInitialization(Object bean, String beanName) {
        if (bean instanceof Advised advised && !advised.isFrozen()) {
            for (Advisor advisor : advised.getAdvisors()) {
                if (advisor instanceof AsyncAnnotationAdvisor async) {
                    Pointcut asyncMethods = async.getPointcut();
                    int index = advised.indexOf(advisor);
                    advised.addAdvisor(index + 1, new DefaultPointcutAdvisor(asyncMethods, (MethodInterceptor) this::runTask));
                    advised.addAdvisor(index, new DefaultPointcutAdvisor(asyncMethods, (MethodInterceptor) this::noteContext));
                    break;
                }
            }
        }
        return bean;
    }

    private Object noteContext(MethodInvocation invocation) throws Throwable {
        if (invocation instanceof ProxyMethodInvocation proxied) {
            proxied.setUserAttribute(CONTEXT, PostHogRequestContext.current());
        }
        return invocation.proceed();
    }

    private Object runTask(MethodInvocation invocation) throws Throwable {
        Object context = invocation instanceof ProxyMethodInvocation proxied ? proxied.getUserAttribute(CONTEXT) : null;
        if (!(context instanceof PostHogRequestContextData data)) {
            return proceed(invocation);
        }
        try (PostHogRequestContext.Scope ignored = PostHogRequestContext.beginScope(postHog.getObject(), data, true)) {
            return proceed(invocation);
        }
    }

    private Object proceed(MethodInvocation invocation) throws Throwable {
        try {
            return invocation.proceed();
        } catch (Throwable exception) {
            // A caller that holds a Future receives the exception and decides what it means.
            if (!Future.class.isAssignableFrom(invocation.getMethod().getReturnType())) {
                reporter.getObject().report(exception, Boundary.ASYNC);
            }
            throw exception;
        }
    }
}
