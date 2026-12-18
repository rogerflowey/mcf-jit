package com.mcfjit.ir.model;

import java.util.Objects;

/**
 * Target score holder for Minecraft scoreboard operations.
 */
public sealed interface ScoreHolder permits
        ScoreHolder.Named,
        ScoreHolder.SelfEntity,
        ScoreHolder.Selected,
        ScoreHolder.MacroHolder {

    SelfEntity SELF = new SelfEntity();

    record Named(String name) implements ScoreHolder {
        public Named { Objects.requireNonNull(name, "name"); }
    }

    record SelfEntity() implements ScoreHolder {}

    record Selected(SelectorPlan selector) implements ScoreHolder {
        public Selected { Objects.requireNonNull(selector, "selector"); }
    }

    record MacroHolder(String paramName) implements ScoreHolder {
        public MacroHolder { Objects.requireNonNull(paramName, "paramName"); }
    }

    static ScoreHolder parse(String raw) {
        String s = raw.trim();
        if (s.startsWith("$(") && s.endsWith(")")) {
            return new MacroHolder(s.substring(2, s.length() - 1));
        }
        if (s.equals("@s")) return SELF;
        if (s.startsWith("@")) return new Selected(SelectorPlan.parse(s));
        return new Named(s);
    }
}
