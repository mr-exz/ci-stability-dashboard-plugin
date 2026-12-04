package io.github.mrexz.cistability.config;

import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.Util;
import hudson.model.AbstractDescribableImpl;
import hudson.model.Descriptor;
import io.github.mrexz.cistability.alert.BuildTimeRule;
import io.github.mrexz.cistability.alert.DurationRule;
import io.github.mrexz.cistability.alert.FlakyRule;
import io.github.mrexz.cistability.alert.LongRunningRule;
import io.github.mrexz.cistability.alert.RateRule;
import io.github.mrexz.cistability.alert.StreakRule;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;

/** The alert rules of a view, their thresholds, and the lanes they watch. */
public class AlertsConfig extends AbstractDescribableImpl<AlertsConfig> {

    public static final String DEFAULT_LANES = "main,release,all";

    private String lanes = DEFAULT_LANES;
    private StreakRule redStreak = new StreakRule();
    private RateRule successRate = new RateRule();
    private DurationRule durationRegression = new DurationRule();
    private FlakyRule flakiness = new FlakyRule();
    private BuildTimeRule buildTime = new BuildTimeRule();
    private LongRunningRule longRunning = new LongRunningRule();

    @DataBoundConstructor
    public AlertsConfig() {}

    protected Object readResolve() {
        if (lanes == null) {
            lanes = DEFAULT_LANES;
        }
        if (redStreak == null) {
            redStreak = new StreakRule();
        }
        if (successRate == null) {
            successRate = new RateRule();
        }
        if (durationRegression == null) {
            durationRegression = new DurationRule();
        }
        if (flakiness == null) {
            flakiness = new FlakyRule();
        }
        if (buildTime == null) {
            buildTime = new BuildTimeRule();
        }
        if (longRunning == null) {
            longRunning = new LongRunningRule();
        }
        return this;
    }

    public String getLanes() {
        return lanes;
    }

    /** Comma-separated lane keys alerts are evaluated for (lane names in lower case: main, release, pr, all). */
    @DataBoundSetter
    public void setLanes(String lanes) {
        String v = Util.fixEmptyAndTrim(lanes);
        this.lanes = v == null ? DEFAULT_LANES : v;
    }

    @NonNull
    public Set<String> laneKeys() {
        Set<String> out = new LinkedHashSet<>();
        Arrays.stream(lanes.split(","))
                .map(s -> s.trim().toLowerCase(Locale.ROOT))
                .filter(s -> !s.isEmpty())
                .forEach(out::add);
        return out;
    }

    public StreakRule getRedStreak() {
        return redStreak;
    }

    @DataBoundSetter
    public void setRedStreak(StreakRule redStreak) {
        this.redStreak = redStreak == null ? new StreakRule() : redStreak;
    }

    public RateRule getSuccessRate() {
        return successRate;
    }

    @DataBoundSetter
    public void setSuccessRate(RateRule successRate) {
        this.successRate = successRate == null ? new RateRule() : successRate;
    }

    public DurationRule getDurationRegression() {
        return durationRegression;
    }

    @DataBoundSetter
    public void setDurationRegression(DurationRule durationRegression) {
        this.durationRegression = durationRegression == null ? new DurationRule() : durationRegression;
    }

    public FlakyRule getFlakiness() {
        return flakiness;
    }

    @DataBoundSetter
    public void setFlakiness(FlakyRule flakiness) {
        this.flakiness = flakiness == null ? new FlakyRule() : flakiness;
    }

    public BuildTimeRule getBuildTime() {
        return buildTime;
    }

    @DataBoundSetter
    public void setBuildTime(BuildTimeRule buildTime) {
        this.buildTime = buildTime == null ? new BuildTimeRule() : buildTime;
    }

    public LongRunningRule getLongRunning() {
        return longRunning;
    }

    @DataBoundSetter
    public void setLongRunning(LongRunningRule longRunning) {
        this.longRunning = longRunning == null ? new LongRunningRule() : longRunning;
    }

    @Extension
    public static class DescriptorImpl extends Descriptor<AlertsConfig> {
        @NonNull
        @Override
        public String getDisplayName() {
            return "Alerts";
        }
    }
}
