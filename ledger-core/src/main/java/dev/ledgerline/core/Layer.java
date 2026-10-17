package dev.ledgerline.core;

/** Balance layers. Every entry must sum to zero per currency per layer (FR-1.2). */
public enum Layer {
    POSTED,
    PENDING,
    ENCUMBERED
}
