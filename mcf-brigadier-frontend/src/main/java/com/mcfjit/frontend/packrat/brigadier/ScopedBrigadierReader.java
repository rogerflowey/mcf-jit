package com.mcfjit.frontend.packrat.brigadier;

import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.exceptions.CommandSyntaxException;

import java.util.Objects;

/**
 * {@link StringReader} adapter wrapping a {@link CommandTrackedInput} so opaque/black-box
 * Brigadier {@code ArgumentType.parse(reader, source)} implementations execute with exact
 * {@code examinedLength} tracking without falsely tainting the enclosing rule when using
 * Brigadier's ubiquitous {@code reader.getString().substring(start, reader.getCursor())} idiom.
 * <p>
 * Two {@link #getString()} modes are supported:
 * <ul>
 *   <li>{@code strictGetStringTaint == false} (default): {@link #getString()} returns
 *       {@code input.rawText()} without calling {@code noteFullInputExamined()}, assuming standard
 *       Brigadier slicing over characters already advanced via {@code canRead}/{@code peek}/
 *       {@code read}/{@code skip}.</li>
 *   <li>{@code strictGetStringTaint == true}: {@link #getString()} delegates to
 *       {@code input.getString()}, conservatively tainting the active Packrat rule.</li>
 * </ul>
 * {@link #getRead()} avoids tainting when the rule started at offset {@code 0} (recording exact
 * {@code [0, cursor)} examination) and taints otherwise because {@code [0, cursor)} reads before
 * {@code startPos}.
 */
public final class ScopedBrigadierReader extends StringReader {

    private final CommandTrackedInput<?> input;
    private final int startPos;
    private final boolean strictGetStringTaint;

    public ScopedBrigadierReader(CommandTrackedInput<?> input) {
        this(input, false);
    }

    public ScopedBrigadierReader(CommandTrackedInput<?> input, boolean strictGetStringTaint) {
        super(Objects.requireNonNull(input, "input").rawText());
        this.input = input;
        this.startPos = input.cursor();
        this.strictGetStringTaint = strictGetStringTaint;
        super.setCursor(this.startPos);
    }

    public CommandTrackedInput<?> trackedInput() {
        return input;
    }

    public int startPos() {
        return startPos;
    }

    public boolean isStrictGetStringTaint() {
        return strictGetStringTaint;
    }

    @Override
    public String getString() {
        if (strictGetStringTaint) {
            return input.getString();
        }
        return input.rawText();
    }

    @Override
    public String getRead() {
        if (startPos == 0) {
            return input.substring(0, input.cursor());
        }
        return input.getRead();
    }

    @Override
    public int getCursor() {
        return input.cursor();
    }

    @Override
    public void setCursor(int cursor) {
        if (cursor < startPos) {
            // Seeking before this rule's startPos makes the rule sensitive to earlier text: taint!
            input.getString();
        }
        input.setCursor(cursor);
        super.setCursor(cursor);
    }

    @Override
    public int getTotalLength() {
        return input.getTotalLength();
    }

    @Override
    public int getRemainingLength() {
        return input.getRemainingLength();
    }

    @Override
    public String getRemaining() {
        return input.getRemaining();
    }

    @Override
    public boolean canRead(int length) {
        return input.canRead(length);
    }

    @Override
    public boolean canRead() {
        return input.canRead();
    }

    @Override
    public char peek() {
        return input.peek();
    }

    @Override
    public char peek(int offset) {
        return input.peek(offset);
    }

    @Override
    public char read() {
        char c = input.read();
        super.setCursor(input.cursor());
        return c;
    }

    @Override
    public void skip() {
        input.skip();
        super.setCursor(input.cursor());
    }

    // Brigadier's built-in StringReader.read* methods access super's private cursor field directly
    // (including resetting this.cursor = start on parse failure). Keep super.cursor synchronized
    // around those methods while all character probes route through our tracked overrides.

    @Override
    public int readInt() throws CommandSyntaxException {
        super.setCursor(input.cursor());
        try {
            return super.readInt();
        } finally {
            input.setCursor(super.getCursor());
        }
    }

    @Override
    public long readLong() throws CommandSyntaxException {
        super.setCursor(input.cursor());
        try {
            return super.readLong();
        } finally {
            input.setCursor(super.getCursor());
        }
    }

    @Override
    public double readDouble() throws CommandSyntaxException {
        super.setCursor(input.cursor());
        try {
            return super.readDouble();
        } finally {
            input.setCursor(super.getCursor());
        }
    }

    @Override
    public float readFloat() throws CommandSyntaxException {
        super.setCursor(input.cursor());
        try {
            return super.readFloat();
        } finally {
            input.setCursor(super.getCursor());
        }
    }

    @Override
    public String readUnquotedString() {
        super.setCursor(input.cursor());
        try {
            return super.readUnquotedString();
        } finally {
            input.setCursor(super.getCursor());
        }
    }

    @Override
    public boolean readBoolean() throws CommandSyntaxException {
        super.setCursor(input.cursor());
        try {
            return super.readBoolean();
        } finally {
            input.setCursor(super.getCursor());
        }
    }
}
