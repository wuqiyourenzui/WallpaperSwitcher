package net.engio.mbassy.bus.error;

/** Android 替身：只保留 getCause / toString。 */
public class PublicationError {
    private final Throwable cause;
    private final String message;

    public PublicationError() {
        this(null, null);
    }

    public PublicationError(Throwable cause, String message) {
        this.cause = cause;
        this.message = message;
    }

    public Throwable getCause() {
        return cause;
    }

    public String getMessage() {
        return message;
    }

    @Override
    public String toString() {
        return "PublicationError{" + message + (cause == null ? "" : (", cause=" + cause)) + '}';
    }
}
