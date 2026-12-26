package io.github.mrexz.cistability;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/** The time an item spends in each queue state. */
class QueueTrackerTest {

    @Test
    void blockedThenWaitingForAnAgent() {
        QueueTracker.Track t = new QueueTracker.Track();
        t.enter(QueueTracker.QUIET, 0);
        t.enter(QueueTracker.BLOCKED, 5_000); // quiet period does not count
        t.enter(QueueTracker.AGENT, 65_000);
        t.enter(QueueTracker.BLOCKED, 95_000);
        t.enter(QueueTracker.AGENT, 100_000);
        t.close(160_000);
        assertEquals(65_000, t.blockedMs);
        assertEquals(90_000, t.agentMs);
    }
}
