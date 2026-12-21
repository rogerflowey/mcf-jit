package com.mcfjit.frontend.packrat.brigadier;

import com.mcfjit.frontend.packrat.core.TrackingStringReader;
import com.mojang.brigadier.tree.CommandNode;

/**
 * {@link TrackingStringReader} specialization carrying Brigadier execution context required for
 * permission checks and bounded redirect traversal during an incremental Packrat parse.
 * <p>
 * {@code source} may be {@code null} for source-less tests (in which case {@link #canUse(CommandNode)}
 * always returns {@code true}). {@link #permissionKey()} identifies the permission scope for
 * session partitioning. {@link #currentRedirectDepth()} is incremented via {@link #enterRedirect()}
 * and balanced via {@link #exitRedirect()} in a {@code finally} block.
 *
 * @param <S> Brigadier command source type
 */
public class CommandTrackedInput<S> extends TrackingStringReader {

    public static final int DEFAULT_MAX_REDIRECT_DEPTH = 64;

    private final S source;
    private final Object permissionKey;
    private final int maxRedirectDepth;
    private int currentRedirectDepth;

    public CommandTrackedInput(String text, S source) {
        this(text, source, null, DEFAULT_MAX_REDIRECT_DEPTH);
    }

    public CommandTrackedInput(String text, S source, Object permissionKey) {
        this(text, source, permissionKey, DEFAULT_MAX_REDIRECT_DEPTH);
    }

    public CommandTrackedInput(String text, S source, Object permissionKey, int maxRedirectDepth) {
        super(text);
        if (maxRedirectDepth < 0) {
            throw new IllegalArgumentException("maxRedirectDepth must be >= 0, got " + maxRedirectDepth);
        }
        this.source = source;
        this.permissionKey = permissionKey;
        this.maxRedirectDepth = maxRedirectDepth;
        this.currentRedirectDepth = 0;
    }

    public S source() {
        return source;
    }

    public Object permissionKey() {
        return permissionKey;
    }

    public int maxRedirectDepth() {
        return maxRedirectDepth;
    }

    public int currentRedirectDepth() {
        return currentRedirectDepth;
    }

    /**
     * Checks whether {@code node} is usable by {@link #source()}, returning {@code true} when
     * {@code source == null} (source-less mode).
     */
    public boolean canUse(CommandNode<S> node) {
        return source == null || node.canUse(source);
    }

    /**
     * Attempts to enter a Brigadier redirect hop. Returns {@code true} and increments
     * {@link #currentRedirectDepth()} iff {@code currentRedirectDepth < maxRedirectDepth};
     * otherwise returns {@code false} without modifying the depth.
     */
    public boolean enterRedirect() {
        if (currentRedirectDepth >= maxRedirectDepth) {
            return false;
        }
        currentRedirectDepth++;
        return true;
    }

    /**
     * Exits a previously entered Brigadier redirect hop (must be called in {@code finally}
     * whenever {@link #enterRedirect()} returned {@code true}).
     */
    public void exitRedirect() {
        if (currentRedirectDepth <= 0) {
            throw new IllegalStateException("Redirect depth underflow");
        }
        currentRedirectDepth--;
    }
}
