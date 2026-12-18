package dev.liberio.schemora;

/** What {@link Schemora#migrate()} does. */
public enum Mode {
    /** Apply pending migrations (default). */
    MIGRATE,
    /** Change nothing; fail if this service has pending migrations or its history is invalid. */
    VALIDATE
}
