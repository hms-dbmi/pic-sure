package edu.harvard.dbmi.avillach.secretscanning.notify;

/** Who a {@link Notification} is for: the deployment's alert recipients, or the leaked token's owner. */
public enum Audience {
    ALERT, OWNER
}
