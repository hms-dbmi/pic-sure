package edu.harvard.dbmi.avillach.secretscanning.notify;

/**
 * Sends notifications one way. Every bean of this type is given every {@link Notification}, on a thread of its own, and is called again
 * when it throws, up to three attempts in all. A notification for the alert recipients can have no recipients; a notifier that needs
 * addresses then sends nothing.
 */
public interface Notifier {

    /** Sends the notification, or throws a {@link RuntimeException} so that the attempt is repeated. */
    void send(Notification notification);
}
