package dev.ledgerline.core;

/** Result of a post or a reversal: either the stored entry or the reason it was rejected. */
public sealed interface PostResult permits PostResult.Posted, PostResult.Rejected {

    /**
     * The entry was stored.
     *
     * @param overdrawnByForcedEntry true when a forced entry type (FR-1.6) took a touched account
     *     below its overdraft limit; the caller surfaces this on the response and in the timeline
     */
    record Posted(JournalEntry entry, boolean overdrawnByForcedEntry) implements PostResult {}

    record Rejected(RejectionCode code, String detail) implements PostResult {}
}
