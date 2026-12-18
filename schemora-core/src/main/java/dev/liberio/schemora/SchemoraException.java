package dev.liberio.schemora;

/** Thrown when Schemora cannot do its job. The message always says what went wrong and what to do about it. */
public class SchemoraException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public SchemoraException(String message) {
        super(message);
    }

    public SchemoraException(String message, Throwable cause) {
        super(message, cause);
    }
}
