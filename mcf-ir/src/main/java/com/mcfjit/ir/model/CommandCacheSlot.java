package com.mcfjit.ir.model;

import java.util.Objects;

/**
 * Immutable callsite command carrier for zero-trim Brigadier leaf command dispatch.
 */
public final class CommandCacheSlot {
    private final String rawCommand;
    private final String trimmedCommand;

    public CommandCacheSlot(String rawCommand) {
        this.rawCommand = Objects.requireNonNull(rawCommand, "rawCommand");
        String t = rawCommand.trim();
        this.trimmedCommand = t.startsWith("/") ? t.substring(1) : t;
    }

    public String rawCommand() {
        return rawCommand;
    }

    public String trimmedCommand() {
        return trimmedCommand;
    }

    @Override
    public boolean equals(Object o) {
        return this == o || (o instanceof CommandCacheSlot that && rawCommand.equals(that.rawCommand));
    }

    @Override
    public int hashCode() {
        return rawCommand.hashCode();
    }

    @Override
    public String toString() {
        return rawCommand;
    }
}
