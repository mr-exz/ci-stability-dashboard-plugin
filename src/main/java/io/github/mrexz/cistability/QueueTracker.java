package io.github.mrexz.cistability;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.model.Item;
import hudson.model.Label;
import hudson.model.Queue;
import hudson.model.Run;
import hudson.model.queue.QueueListener;
import java.sql.SQLException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;
import jenkins.util.Timer;

/**
 * Follows every item through the build queue: how long it was blocked (by design: no concurrent builds, throttled,
 * ...) and how long it was ready but waited for an agent. When it leaves, a row goes to the store ({@code
 * queue_items}) — written a few seconds later, off the queue lock, when the build number is known.
 */
@Extension
public class QueueTracker extends QueueListener {

    private static final Logger LOGGER = Logger.getLogger(QueueTracker.class.getName());

    /** Waits for the executor to create the build, so the row has its number. */
    static final long WRITE_DELAY_SECONDS = 10;

    static final String QUIET = "quiet";
    static final String BLOCKED = "blocked";
    static final String AGENT = "agent";

    /** The time an item spent in each state so far. */
    static final class Track {
        String state;
        long since;
        long blockedMs;
        long agentMs;
        String why;

        /** Into {@code state} at {@code now}; the time in the state before is counted. */
        void enter(@NonNull String newState, long now) {
            close(now);
            state = newState;
            since = now;
        }

        void close(long now) {
            if (state != null) {
                long d = Math.max(0, now - since);
                if (BLOCKED.equals(state)) {
                    blockedMs += d;
                } else if (AGENT.equals(state)) {
                    agentMs += d;
                }
            }
            state = null;
            since = now;
        }
    }

    private final Map<Long, Track> tracks = new ConcurrentHashMap<>();

    private void enter(Queue.Item i, String state) {
        tracks.computeIfAbsent(i.getId(), k -> new Track()).enter(state, System.currentTimeMillis());
    }

    private void why(Queue.Item i) {
        Track t = tracks.get(i.getId());
        if (t == null) {
            return;
        }
        try {
            String w = i.getWhy();
            if (w != null && !w.isBlank()) {
                t.why = w.length() > 300 ? w.substring(0, 300) : w;
            }
        } catch (RuntimeException e) {
            LOGGER.log(Level.FINE, "CI stability: no reason for queue item " + i.getId(), e);
        }
    }

    @Override
    public void onEnterWaiting(Queue.WaitingItem wi) {
        enter(wi, QUIET);
    }

    @Override
    public void onEnterBlocked(Queue.BlockedItem bi) {
        enter(bi, BLOCKED);
    }

    @Override
    public void onLeaveBlocked(Queue.BlockedItem bi) {
        why(bi);
    }

    @Override
    public void onEnterBuildable(Queue.BuildableItem bi) {
        enter(bi, AGENT);
    }

    @Override
    public void onLeaveBuildable(Queue.BuildableItem bi) {
        why(bi);
    }

    @Override
    public void onLeft(Queue.LeftItem li) {
        long now = System.currentTimeMillis();
        Track t = tracks.remove(li.getId());
        long blocked;
        long agent;
        String why;
        if (t == null) { // in the queue since before Jenkins started: its states are unknown
            blocked = 0;
            agent = Math.max(0, now - li.getInQueueSince());
            why = null;
        } else {
            t.close(now);
            blocked = t.blockedMs;
            agent = t.agentMs;
            why = t.why;
        }
        Queue.Task task = li.task;
        Queue.Task owner = task.getOwnerTask();
        String job = owner instanceof Item it ? it.getFullName() : owner.getFullDisplayName();
        boolean node = owner != task;
        Integer number = null;
        if (node) {
            Queue.Executable oe = task.getOwnerExecutable();
            if (oe instanceof Run<?, ?> r) {
                number = r.getNumber();
            }
        }
        Label label = li.getAssignedLabel();
        Pending p = new Pending(
                li,
                li.getId(),
                job,
                number,
                node ? "node" : "build",
                label == null ? null : label.getName(),
                li.getInQueueSince(),
                now,
                blocked,
                agent,
                !li.isCancelled(),
                why);
        Timer.get().schedule(p::write, WRITE_DELAY_SECONDS, TimeUnit.SECONDS);
    }

    /** A row waiting for its build number (a build's number is known once the executor started it). */
    private record Pending(
            Queue.LeftItem left,
            long id,
            String job,
            @CheckForNull Integer number,
            String kind,
            @CheckForNull String label,
            long enteredMs,
            long leftMs,
            long blockedMs,
            long agentMs,
            boolean started,
            @CheckForNull String why) {

        void write() {
            Integer n = number;
            if (n == null && started) {
                try {
                    Queue.Executable e = left.getExecutable();
                    if (e instanceof Run<?, ?> r) {
                        n = r.getNumber();
                    }
                } catch (RuntimeException e) {
                    LOGGER.log(Level.FINE, "CI stability: no build for queue item " + id, e);
                }
            }
            try {
                StatsStore.get()
                        .addQueueItem(new StatsStore.QueueItemRow(
                                id, job, n, kind, label, enteredMs, leftMs, blockedMs, agentMs, started, why));
            } catch (SQLException | RuntimeException e) {
                LOGGER.log(Level.WARNING, "CI stability: cannot record queue item " + id, e);
            }
        }
    }
}
