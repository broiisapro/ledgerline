package dev.ledgerline.api.idempotency;

/**
 * What {@link IdempotencyStore#claim} decided:
 *
 * <ul>
 *   <li>{@link New} the key is ours, run the request;
 *   <li>{@link Replay} the key completed before with the same fingerprint, return the stored
 *       response byte for byte and add {@code Idempotent-Replayed: true};
 *   <li>{@link InProgress} the original request is still in flight, answer {@code 409};
 *   <li>{@link Mismatch} the key was used with a different fingerprint, answer {@code 422}.
 * </ul>
 */
public sealed interface Claim permits Claim.New, Claim.Replay, Claim.InProgress, Claim.Mismatch {

    record New() implements Claim {}

    record Replay(StoredResponse response) implements Claim {}

    record InProgress() implements Claim {}

    record Mismatch() implements Claim {}
}
