package io.github.mrexz.cistability;

import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.init.Terminator;
import hudson.model.Run;
import hudson.model.listeners.RunListener;
import java.sql.SQLException;
import java.util.List;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Records every finished run of a tracked job (with its Pipeline stages) the moment it is finalized: no
 * polling of Jenkins, and the row survives the build discarder deleting the run later.
 *
 * <p>A store failure is logged and never fails or delays the build.
 */
@Extension
public class RunCollector extends RunListener<Run<?, ?>> {

    private static final Logger LOGGER = Logger.getLogger(RunCollector.class.getName());

    @Override
    public void onFinalized(@NonNull Run<?, ?> run) {
        // onFinalized, not onCompleted: result and duration are final and the run is written to disk.
        try {
            StatsStore.Recorded rec = RunExtractor.extract(run, CiStabilityConfiguration.get()::tracks);
            if (rec != null) {
                StatsStore.get().record(List.of(rec));
                AlertService.get().evaluateSoon();
            }
        } catch (SQLException | RuntimeException e) {
            LOGGER.log(Level.WARNING, "CI stability: cannot record " + run.getExternalizableId(), e);
        }
    }

    @Terminator
    public static void closeStore() {
        StatsStore.shutdown();
    }
}
