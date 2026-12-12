package net.engio.mbassy.bus.error;

/** Android 替身。 */
public interface IPublicationErrorHandler {
    void handleError(PublicationError error);
}
