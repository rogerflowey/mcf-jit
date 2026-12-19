package com.mcfjit.turbo.common;

/**
 * Per-server runtime feature toggle state for Datapack Turbo (ADR-7).
 * <p>
 * Owned by a {@link TurboServerContext} instance anchored to a single server lifecycle so
 * toggling features in one world never leaks into another world on singleplayer world switches.
 */
public final class TurboConfigState {

    private volatile boolean enabled = true;
    private volatile boolean entityIndexEnabled = true;
    private volatile boolean advancementIndexEnabled = true;
    private volatile boolean nbtFilterEnabled = true;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public boolean isEntityIndexEnabled() {
        return enabled && entityIndexEnabled;
    }

    public boolean isRawEntityIndexEnabled() {
        return entityIndexEnabled;
    }

    public void setEntityIndexEnabled(boolean entityIndexEnabled) {
        this.entityIndexEnabled = entityIndexEnabled;
    }

    public boolean isAdvancementIndexEnabled() {
        return enabled && advancementIndexEnabled;
    }

    public boolean isRawAdvancementIndexEnabled() {
        return advancementIndexEnabled;
    }

    public void setAdvancementIndexEnabled(boolean advancementIndexEnabled) {
        this.advancementIndexEnabled = advancementIndexEnabled;
    }

    public boolean isNbtFilterEnabled() {
        return enabled && nbtFilterEnabled;
    }

    public boolean isRawNbtFilterEnabled() {
        return nbtFilterEnabled;
    }

    public void setNbtFilterEnabled(boolean nbtFilterEnabled) {
        this.nbtFilterEnabled = nbtFilterEnabled;
    }

    public boolean isAllEnabled() {
        return enabled && entityIndexEnabled && advancementIndexEnabled && nbtFilterEnabled;
    }

    public void setAllEnabled(boolean value) {
        this.enabled = value;
        this.entityIndexEnabled = value;
        this.advancementIndexEnabled = value;
        this.nbtFilterEnabled = value;
    }

    public void resetDefaults() {
        setAllEnabled(true);
    }
}
