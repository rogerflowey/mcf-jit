package com.mcfjit.ir.model;

import java.util.Objects;

/**
 * Destination target for {@link IrOp.StoreScope}.
 */
public sealed interface StoreTarget permits
        StoreTarget.ScoreTarget,
        StoreTarget.StorageTarget,
        StoreTarget.EntityFieldTarget,
        StoreTarget.EntityPathTarget {

    enum NumericType {
        BYTE, SHORT, INT, LONG, FLOAT, DOUBLE;

        public static NumericType parse(String raw) {
            return switch (raw.trim().toLowerCase()) {
                case "byte" -> BYTE;
                case "short" -> SHORT;
                case "int" -> INT;
                case "long" -> LONG;
                case "float" -> FLOAT;
                case "double" -> DOUBLE;
                default -> throw new IllegalArgumentException("Unknown store numeric type: " + raw);
            };
        }

        public NbtValue boxScaled(int rawValue, double scale) {
            double v = rawValue * scale;
            return switch (this) {
                case BYTE -> new NbtValue.NbtByte((byte) v);
                case SHORT -> new NbtValue.NbtShort((short) v);
                case INT -> new NbtValue.NbtInt((int) v);
                case LONG -> new NbtValue.NbtLong((long) v);
                case FLOAT -> new NbtValue.NbtFloat((float) v);
                case DOUBLE -> new NbtValue.NbtDouble(v);
            };
        }
    }

    record ScoreTarget(ScoreSlot slot) implements StoreTarget {
        public ScoreTarget { Objects.requireNonNull(slot, "slot"); }
    }

    record StorageTarget(ResourceId ns, CompiledPath path, NumericType numericType, double scale) implements StoreTarget {
        public StorageTarget {
            Objects.requireNonNull(ns, "ns");
            Objects.requireNonNull(path, "path");
            Objects.requireNonNull(numericType, "numericType");
        }
    }

    record EntityFieldTarget(EntityRef target, EntityFieldId field, NumericType numericType, double scale) implements StoreTarget {
        public EntityFieldTarget {
            Objects.requireNonNull(target, "target");
            Objects.requireNonNull(field, "field");
            Objects.requireNonNull(numericType, "numericType");
        }
    }

    record EntityPathTarget(EntityRef target, CompiledPath path, NumericType numericType, double scale) implements StoreTarget {
        public EntityPathTarget {
            Objects.requireNonNull(target, "target");
            Objects.requireNonNull(path, "path");
            Objects.requireNonNull(numericType, "numericType");
        }
    }
}
