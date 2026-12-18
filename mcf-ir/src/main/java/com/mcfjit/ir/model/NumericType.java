package com.mcfjit.ir.model;

/**
 * Numeric storage encoding for {@code execute store <result|success> <storage|entity> ... <type> <scale>}.
 */
public enum NumericType {
    BYTE,
    SHORT,
    INT,
    LONG,
    FLOAT,
    DOUBLE;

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
