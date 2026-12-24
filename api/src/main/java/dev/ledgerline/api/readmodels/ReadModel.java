package dev.ledgerline.api.readmodels;

import dev.ledgerline.api.streaming.EventHandler;

/** A table that is built from events alone, so it can be emptied and built again at any time. */
interface ReadModel extends EventHandler {

    /** Deletes all its rows. */
    void clear();
}
