package com.excent.audioenhancer.selection.model;

import java.util.IdentityHashMap;

/** One wake per player. The player thread reads current facts after claiming the ticket. */
public final class PolicyReconciliationStateMachine {
    public static final class Ticket {
        private final Object player;
        private boolean running;
        private boolean dirty;
        private Ticket(Object player) { this.player = player; }
    }

    private final IdentityHashMap<Object, Ticket> pending = new IdentityHashMap<>();

    /** Null means an existing wake will read the new facts. */
    public synchronized Ticket request(Object player) {
        Ticket ticket = pending.get(player);
        if (ticket != null) {
            if (ticket.running) ticket.dirty = true;
            return null;
        }
        ticket = new Ticket(player);
        pending.put(player, ticket);
        return ticket;
    }

    public synchronized boolean start(Ticket ticket) {
        if (pending.get(ticket.player) != ticket || ticket.running) return false;
        ticket.running = true;
        return true;
    }

    /** A concurrent wake or an invalid sample requires one more pass on the player handler. */
    public synchronized boolean finish(Ticket ticket, boolean invalidated) {
        if (pending.get(ticket.player) != ticket || !ticket.running) return false;
        if (invalidated || ticket.dirty) {
            ticket.running = ticket.dirty = false;
            return true;
        }
        cancel(ticket);
        return false;
    }

    public synchronized void cancel(Ticket ticket) { pending.remove(ticket.player, ticket); }
    public synchronized void clear() { pending.clear(); }
}
