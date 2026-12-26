package io.github.mrexz.cistability.notify;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.ExtensionPoint;
import hudson.model.AbstractDescribableImpl;
import hudson.model.Descriptor;
import java.io.IOException;

/**
 * A connection to a chat service (Mattermost now; Telegram and others are further subclasses with their own
 * {@link NotifierDescriptor}). Configured once in the global configuration ({@code connections:}) and referred
 * to by id from the views' {@code notify:} targets, each with its own channel.
 */
public abstract class Notifier extends AbstractDescribableImpl<Notifier> implements ExtensionPoint {

    /** The id views refer to. */
    @CheckForNull
    public abstract String getId();

    /**
     * Deliver one notification. Throw on failure: the caller logs it and goes on with the other targets.
     *
     * @param channel the target's channel (Mattermost channel, Telegram chat id, ...); null: the connection's
     *     default
     */
    public abstract void send(@NonNull Notification notification, @CheckForNull String channel)
            throws IOException, InterruptedException;

    /** Descriptor of a connection type. */
    public abstract static class NotifierDescriptor extends Descriptor<Notifier> {}
}
