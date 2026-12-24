package com.mcfjit.frontend.packrat.brigadier;

import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.exceptions.CommandSyntaxException;

/**
 * Cross-version Brigadier runtime compatibility helpers.
 * <p>
 * Brigadier 1.3.10+ (MC 1.21+) introduced the 2-argument default method
 * {@code ArgumentType.parse(StringReader, Object)} for source-aware argument parsing
 * (e.g. selector permission checks). Brigadier 1.2.9 (MC 1.20.4) only declares the
 * 1-argument {@code ArgumentType.parse(StringReader)}. The static final feature probe
 * below constant-folds under C2 so neither version incurs reflection overhead.
 */
public final class BrigadierCompat {

    private static final boolean HAS_SOURCE_AWARE_PARSE;

    static {
        boolean found = false;
        try {
            ArgumentType.class.getMethod("parse", StringReader.class, Object.class);
            found = true;
        } catch (NoSuchMethodException ignored) {
        }
        HAS_SOURCE_AWARE_PARSE = found;
    }

    private BrigadierCompat() {}

    /**
     * Parses an argument with source context on Brigadier 1.3.10+ (MC 1.21+), falling back
     * seamlessly to 1-arg {@link ArgumentType#parse(StringReader)} on Brigadier 1.2.9 (MC 1.20.4).
     */
    public static <T> T parseArgument(ArgumentType<T> argType, StringReader reader, Object source)
            throws CommandSyntaxException {
        if (HAS_SOURCE_AWARE_PARSE) {
            return argType.parse(reader, source);
        }
        return argType.parse(reader);
    }
}
