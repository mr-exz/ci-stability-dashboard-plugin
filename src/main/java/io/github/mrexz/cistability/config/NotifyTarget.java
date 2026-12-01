package io.github.mrexz.cistability.config;

import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.Util;
import hudson.model.AbstractDescribableImpl;
import hudson.model.Descriptor;
import hudson.util.ComboBoxModel;
import hudson.util.FormValidation;
import io.github.mrexz.cistability.CiStabilityConfiguration;
import io.github.mrexz.cistability.notify.Notifier;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;
import org.kohsuke.stapler.QueryParameter;

/** Where the alerts of a view go: a connection (by id) and a channel on it. */
public class NotifyTarget extends AbstractDescribableImpl<NotifyTarget> {

    private final String connection;
    private String channel;

    @DataBoundConstructor
    public NotifyTarget(String connection) {
        this.connection = Util.fixEmptyAndTrim(connection);
    }

    public String getConnection() {
        return connection;
    }

    public String getChannel() {
        return channel;
    }

    /** Empty: the connection's default channel. */
    @DataBoundSetter
    public void setChannel(String channel) {
        this.channel = Util.fixEmptyAndTrim(channel);
    }

    @Extension
    public static class DescriptorImpl extends Descriptor<NotifyTarget> {
        @NonNull
        @Override
        public String getDisplayName() {
            return "Notify";
        }

        /** The ids of the saved connections (a connection added in the same form shows after saving). */
        public ComboBoxModel doFillConnectionItems() {
            ComboBoxModel m = new ComboBoxModel();
            for (Notifier n : CiStabilityConfiguration.get().getConnections()) {
                if (n.getId() != null) {
                    m.add(n.getId());
                }
            }
            return m;
        }

        public FormValidation doCheckConnection(@QueryParameter String value) {
            String id = Util.fixEmptyAndTrim(value);
            if (id == null) {
                return FormValidation.error("Pick a connection id");
            }
            return CiStabilityConfiguration.get().connection(id) == null
                    ? FormValidation.warning("No saved connection has this id (yet)")
                    : FormValidation.ok();
        }
    }
}
