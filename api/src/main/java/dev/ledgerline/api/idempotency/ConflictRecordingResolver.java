package dev.ledgerline.api.idempotency;

import dev.ledgerline.api.ledger.ConcurrencyRetryPolicy;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerExceptionResolver;

/**
 * Lets the idempotency filter see a concurrency conflict that Spring MVC has already turned into a
 * response.
 *
 * <p>The filter owns the wrapped request transaction, so it is the transaction owner that K12 says
 * must retry a conflict — but an exception thrown inside a controller is resolved by MVC before the
 * filter sees anything. This post-processor wraps the application's
 * {@code handlerExceptionResolver} bean: when a conflict passes through, it is recorded on the
 * request before the normal resolvers (and therefore the response) run, the filter notices it,
 * rolls the attempt back, and hands the retry to the ledger's shared
 * {@link ConcurrencyRetryPolicy}. Every other exception is untouched.
 */
@Component
public class ConflictRecordingResolver implements BeanPostProcessor {

    /** Request attribute carrying the conflict of the attempt that just ran. */
    public static final String ATTRIBUTE = ConflictRecordingResolver.class.getName() + ".conflict";

    @Override
    public Object postProcessAfterInitialization(Object bean, String beanName) {
        if (!"handlerExceptionResolver".equals(beanName) || !(bean instanceof HandlerExceptionResolver delegate)) {
            return bean;
        }
        return (HandlerExceptionResolver) (request, response, handler, failure) -> {
            if (failure instanceof RuntimeException runtime && ConcurrencyRetryPolicy.isRetryable(runtime)) {
                request.setAttribute(ATTRIBUTE, runtime);
            }
            return delegate.resolveException(request, response, handler, failure);
        };
    }
}
