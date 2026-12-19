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

        /**
         * Returns {@code true} if this holder is the scoreboard wildcard {@code "*"},
         * which aliases ALL tracked score holders (both entities and fake players) on the objective.
         */
        public boolean isWildcard() {
            return "*".equals(name);
        }

        /**
         * Returns {@code true} if this named score holder could be a real online player username
         * or entity UUID (and therefore MAY alias {@code @s} on the same objective).
         * Fake players prefixed with {@code #}, {@code $}, {@code .}, {@code %}, etc. can never alias an entity.
         */
        public boolean mayAliasEntity() {
            return ScoreHolder.mayAliasEntity(name);
        }
    }

    static boolean mayAliasEntity(String holderName) {
        if (holderName == null || holderName.isEmpty()) return false;
        if ("*".equals(holderName)) return true;
        char c0 = holderName.charAt(0);
        if (c0 == '#' || c0 == '$' || c0 == '.' || c0 == '%' || c0 == '!' || c0 == '@') {
            return false;
        }
        for (int i = 0; i < holderName.length(); i++) {
            char c = holderName.charAt(i);
            boolean valid = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '_' || c == '-';
            if (!valid) return false;
        }
        return true;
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
