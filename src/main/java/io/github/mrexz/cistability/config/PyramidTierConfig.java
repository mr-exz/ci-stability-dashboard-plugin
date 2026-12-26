package io.github.mrexz.cistability.config;

import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.Util;
import hudson.model.AbstractDescribableImpl;
import hudson.model.Descriptor;
import java.util.ArrayList;
import java.util.List;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;

/**
 * One tier of a flow's pyramid (the History tab): a title and its boxes, left to right. A planned tier is drawn
 * dashed: something that does not run yet.
 */
public class PyramidTierConfig extends AbstractDescribableImpl<PyramidTierConfig> {

    private final String title;
    private boolean planned;
    private List<PyramidBoxConfig> boxes = new ArrayList<>();

    @DataBoundConstructor
    public PyramidTierConfig(String title) {
        this.title = Util.fixEmptyAndTrim(title);
    }

    protected Object readResolve() {
        if (boxes == null) {
            boxes = new ArrayList<>();
        }
        return this;
    }

    public String getTitle() {
        return title;
    }

    public boolean isPlanned() {
        return planned;
    }

    @DataBoundSetter
    public void setPlanned(boolean planned) {
        this.planned = planned;
    }

    @NonNull
    public List<PyramidBoxConfig> getBoxes() {
        return boxes;
    }

    @DataBoundSetter
    public void setBoxes(List<PyramidBoxConfig> boxes) {
        this.boxes = boxes == null ? new ArrayList<>() : new ArrayList<>(boxes);
    }

    @Extension
    public static class DescriptorImpl extends Descriptor<PyramidTierConfig> {
        @NonNull
        @Override
        public String getDisplayName() {
            return "Tier";
        }
    }
}
