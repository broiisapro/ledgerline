package dev.ledgerline.api.idempotency;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a handler that manages its own transactions and calls
 * {@link IdempotencyContext#complete(org.springframework.http.ResponseEntity)} from its final one
 * (decision K12). The idempotency filter then does not wrap the request in a transaction; this is
 * for flows that must make an external call (the processor) between two local transactions, which
 * the payment confirm flow does from Epic 04.
 */
@Target({ ElementType.METHOD, ElementType.TYPE })
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface IdempotencyManaged {
}
