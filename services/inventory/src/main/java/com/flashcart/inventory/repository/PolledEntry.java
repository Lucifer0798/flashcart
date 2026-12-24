package com.flashcart.inventory.repository;

import java.time.Instant;

import com.flashcart.inventory.domain.WaitlistEntry;

/**
 * One of a shopper's queue entries as the poll shows it, read in the same statement as the entry.
 *
 * @param entry     the entry
 * @param ahead     waiters before it, while it is still waiting; otherwise null
 * @param heldUntil when the unit held for it lapses, while that hold is live; otherwise null
 */
public record PolledEntry(WaitlistEntry entry, Long ahead, Instant heldUntil) {
}
