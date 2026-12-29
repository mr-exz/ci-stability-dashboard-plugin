package io.github.mrexz.cistability;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;
import jenkins.model.Jenkins;
import org.sqlite.SQLiteConfig;
import org.sqlite.SQLiteDataSource;

/**
 * The local SQLite store, {@code $JENKINS_HOME/ci-stability/stats.db}: one row per finished run of a tracked
 * job, raw. Which section/row/lane a run belongs to is decided when the page is built ({@link Section}), so
 * changing sections never rewrites the store.
 *
 * <p>Rows are keyed on {@code (job, number)} and written with {@code INSERT OR REPLACE}: recording a run
 * twice (listener, then a recalculation) replaces it. Rows of runs Jenkins has since discarded are kept: that
 * history is what the store is for.
 *
 * <p>One connection, every access serialized on this object.
 */
public final class StatsStore {

    private static final Logger LOGGER = Logger.getLogger(StatsStore.class.getName());

    /** Key / value pairs of the store itself (the alert baseline). */
    static final String META_TABLE = "CREATE TABLE IF NOT EXISTS meta (k TEXT NOT NULL PRIMARY KEY, v TEXT NOT NULL)";

    static final String[] SCHEMA = {
        "CREATE TABLE IF NOT EXISTS runs ("
                + " job TEXT NOT NULL," // full name of the run's job: components/billing-build/master
                + " number INTEGER NOT NULL,"
                + " project TEXT NOT NULL," // multibranch project (components/billing-build) or the plain job
                + " branch TEXT," // branch item (master, PR-12); NULL for a plain job
                + " is_pr INTEGER NOT NULL,"
                + " revision TEXT," // SCM revision built, when known (flakiness)
                + " started_ms INTEGER NOT NULL,"
                + " duration_ms INTEGER NOT NULL,"
                + " result TEXT NOT NULL," // SUCCESS | UNSTABLE | FAILURE | ABORTED | NOT_BUILT
                + " PRIMARY KEY (job, number))",
        "CREATE INDEX IF NOT EXISTS idx_runs_project ON runs(project, started_ms)",
        // the stages of a Pipeline run, in execution order (Stage View model)
        "CREATE TABLE IF NOT EXISTS stages ("
                + " job TEXT NOT NULL,"
                + " number INTEGER NOT NULL,"
                + " idx INTEGER NOT NULL," // position in the run
                + " name TEXT NOT NULL,"
                + " status TEXT NOT NULL," // SUCCESS | FAILED | UNSTABLE | ABORTED | NOT_EXECUTED
                + " started_ms INTEGER NOT NULL,"
                + " duration_ms INTEGER NOT NULL,"
                + " PRIMARY KEY (job, number, idx))",
        // active alerts (WARNING / CRITICAL); a recovered alert is deleted. Notifications go out on changes only.
        "CREATE TABLE IF NOT EXISTS alerts ("
                + " key TEXT NOT NULL PRIMARY KEY,"
                + " rule TEXT NOT NULL,"
                + " project TEXT NOT NULL,"
                + " view TEXT NOT NULL,"
                + " row_label TEXT NOT NULL,"
                + " lane TEXT NOT NULL,"
                + " lane_name TEXT NOT NULL,"
                + " job TEXT,"
                + " level TEXT NOT NULL,"
                + " value TEXT NOT NULL,"
                + " detail TEXT NOT NULL,"
                + " since_ms INTEGER NOT NULL," // when it reached its current level
                + " updated_ms INTEGER NOT NULL)",
        META_TABLE,
        // run -> run relations (delivery flows): this run was started by / names / mentions another run
        "CREATE TABLE IF NOT EXISTS links ("
                + " job TEXT NOT NULL,"
                + " number INTEGER NOT NULL,"
                + " to_job TEXT NOT NULL,"
                + " to_number INTEGER NOT NULL,"
                + " kind TEXT NOT NULL," // upstream | parameter | changelog
                + " PRIMARY KEY (job, number, to_job, to_number, kind))",
        "CREATE INDEX IF NOT EXISTS idx_links_to ON links(to_job, to_number)",
        // the commits a branch run built (its changelog): ties a merged pull request to the first build of it
        "CREATE TABLE IF NOT EXISTS run_commits ("
                + " job TEXT NOT NULL,"
                + " number INTEGER NOT NULL,"
                + " sha TEXT NOT NULL,"
                + " PRIMARY KEY (job, number, sha))",
        "CREATE INDEX IF NOT EXISTS idx_run_commits_sha ON run_commits(sha)",
        // what a run produced (packages, images): said by its ciStabilityProduced steps, else its archived artifacts
        "CREATE TABLE IF NOT EXISTS produced ("
                + " job TEXT NOT NULL,"
                + " number INTEGER NOT NULL,"
                + " idx INTEGER NOT NULL," // position in the run
                + " kind TEXT NOT NULL," // rpm, image, ...: free text
                + " name TEXT NOT NULL,"
                + " url TEXT," // absolute, or relative to the run's URL (artifact/...)
                + " stages TEXT," // the stages the step ran in, innermost first, one per line; NULL: not known
                + " PRIMARY KEY (job, number, idx))",
        // pull requests of the tracked multibranch projects, from the SCM server (Bitbucket)
        "CREATE TABLE IF NOT EXISTS pull_requests ("
                + " project TEXT NOT NULL," // the multibranch project that builds the repository
                + " id INTEGER NOT NULL,"
                + " title TEXT NOT NULL,"
                + " author TEXT,"
                + " from_branch TEXT,"
                + " to_branch TEXT,"
                + " state TEXT NOT NULL," // OPEN | MERGED | DECLINED
                + " created_ms INTEGER NOT NULL,"
                + " updated_ms INTEGER NOT NULL,"
                + " closed_ms INTEGER,"
                + " merge_sha TEXT," // the commit the merge put on the target branch (squash, merge or head)
                + " first_commit_ms INTEGER," // the oldest commit of the pull request (author time)
                + " commits INTEGER NOT NULL DEFAULT 0,"
                + " url TEXT,"
                + " issue_keys TEXT NOT NULL DEFAULT ''," // comma-separated
                + " PRIMARY KEY (project, id))",
        // issues (tasks) the pull requests refer to, from the issue tracker (Jira)
        "CREATE TABLE IF NOT EXISTS issues ("
                + " key TEXT NOT NULL PRIMARY KEY,"
                + " summary TEXT,"
                + " type TEXT,"
                + " status TEXT,"
                + " created_ms INTEGER NOT NULL,"
                + " url TEXT,"
                + " fetched_ms INTEGER NOT NULL)",
        // the build queue, sampled every minute: how many builds waited, the longest wait; of them, those waiting
        // for an agent (the others are blocked: no concurrent builds, throttled, ...). Columns added later: below.
        "CREATE TABLE IF NOT EXISTS queue_samples ("
                + " at_ms INTEGER NOT NULL PRIMARY KEY,"
                + " length INTEGER NOT NULL,"
                + " longest_ms INTEGER NOT NULL)",
        // every item that left the build queue: whose (job, build number once known; kind build or node: the agent
        // a Pipeline's node block asked for), which label, how long it was blocked and how long it waited for an
        // agent, started or cancelled, and Jenkins' last reason
        "CREATE TABLE IF NOT EXISTS queue_items ("
                + " id INTEGER NOT NULL,"
                + " job TEXT NOT NULL,"
                + " number INTEGER,"
                + " kind TEXT NOT NULL,"
                + " label TEXT,"
                + " entered_ms INTEGER NOT NULL,"
                + " left_ms INTEGER NOT NULL,"
                + " blocked_ms INTEGER NOT NULL,"
                + " agent_ms INTEGER NOT NULL,"
                + " started INTEGER NOT NULL,"
                + " why TEXT,"
                + " PRIMARY KEY (id, entered_ms))",
        "CREATE INDEX IF NOT EXISTS idx_queue_items_left ON queue_items(left_ms)",
        // what each alert measured over time, with the thresholds then (Alerts tab charts); NULL critical: none
        "CREATE TABLE IF NOT EXISTS alert_samples ("
                + " key TEXT NOT NULL,"
                + " at_ms INTEGER NOT NULL,"
                + " value REAL NOT NULL,"
                + " warning REAL NOT NULL,"
                + " critical REAL,"
                + " level TEXT NOT NULL,"
                + " unit TEXT NOT NULL,"
                + " below INTEGER NOT NULL,"
                + " PRIMARY KEY (key, at_ms))",
        "CREATE INDEX IF NOT EXISTS idx_alert_samples_at ON alert_samples(at_ms)",
        // every alert notification: the history of fired and recovered alerts
        "CREATE TABLE IF NOT EXISTS alert_events ("
                + " at_ms INTEGER NOT NULL,"
                + " key TEXT NOT NULL,"
                + " kind TEXT NOT NULL," // WARNING | CRITICAL | RECOVERED
                + " previous TEXT NOT NULL,"
                + " rule TEXT NOT NULL,"
                + " project TEXT NOT NULL,"
                + " subject TEXT NOT NULL,"
                + " value TEXT NOT NULL,"
                + " detail TEXT NOT NULL,"
                + " PRIMARY KEY (key, at_ms, kind))",
        "CREATE INDEX IF NOT EXISTS idx_alert_events_at ON alert_events(at_ms)",
    };

    /** Alert samples: kept this long; a new one at most this often per alert (or when its level changes). */
    static final long ALERT_SAMPLES_KEEP_MS = 90 * 24 * 3600_000L;

    static final long ALERT_SAMPLE_EVERY_MS = 5 * 60_000L;

    /** Columns added to existing tables after their first release: table, column, definition. */
    private static final String[][] ADDED_COLUMNS = {
        {"queue_samples", "agent_length", "INTEGER NOT NULL DEFAULT 0"},
        {"queue_samples", "agent_longest_ms", "INTEGER NOT NULL DEFAULT 0"},
    };

    /** A queue item waited for an agent when it did at least this long. */
    static final long WAITED_MS = 60_000L;

    /** Queue samples older than this are deleted. */
    static final long QUEUE_KEEP_MS = 400 * 24 * 3600_000L;

    private static StatsStore instance;

    private final File dbFile;

    @CheckForNull
    private Connection conn;

    StatsStore(@NonNull File dbFile) {
        this.dbFile = dbFile;
    }

    /** The store of this Jenkins, opened on first use. */
    @NonNull
    public static synchronized StatsStore get() {
        if (instance == null) {
            instance = new StatsStore(new File(new File(Jenkins.get().getRootDir(), "ci-stability"), "stats.db"));
        }
        return instance;
    }

    /**
     * Jenkins shutdown: close the store if it was ever opened and forget it, so the next {@link #get()} opens
     * the store of the (possibly different) Jenkins home again — a restart in the same JVM, tests.
     */
    static synchronized void shutdown() {
        if (instance != null) {
            instance.close();
            instance = null;
        }
    }

    @NonNull
    public File getDbFile() {
        return dbFile;
    }

    @SuppressFBWarnings(
            value = "SQL_NONCONSTANT_STRING_PASSED_TO_EXECUTE",
            justification = "executes the SCHEMA array, compile-time constants only; no input reaches it")
    private Connection connection() throws SQLException {
        if (conn != null) {
            return conn;
        }
        File dir = dbFile.getParentFile();
        try {
            Files.createDirectories(dir.toPath());
        } catch (IOException e) {
            throw new SQLException("cannot create " + dir, e);
        }
        // sqlite-jdbc unpacks its native library into java.io.tmpdir; a noexec /tmp breaks the load.
        // Keep it next to the store unless the admin chose a place.
        if (System.getProperty("org.sqlite.tmpdir") == null) {
            File nativeDir = new File(dir, "native");
            try {
                Files.createDirectories(nativeDir.toPath());
                System.setProperty("org.sqlite.tmpdir", nativeDir.getAbsolutePath());
            } catch (IOException e) {
                // keep the default (java.io.tmpdir): it works unless /tmp is noexec
                LOGGER.log(Level.WARNING, "cannot create " + nativeDir + ", sqlite-jdbc uses java.io.tmpdir", e);
            }
        }
        SQLiteConfig config = new SQLiteConfig();
        config.setJournalMode(SQLiteConfig.JournalMode.WAL);
        config.setSynchronous(SQLiteConfig.SynchronousMode.NORMAL);
        config.setBusyTimeout(10_000);
        // Not DriverManager: it does not see drivers of a plugin class loader.
        SQLiteDataSource ds = new SQLiteDataSource(config);
        ds.setUrl("jdbc:sqlite:" + dbFile.getAbsolutePath());
        Connection c = ds.getConnection();
        try (Statement st = c.createStatement()) {
            for (String sql : SCHEMA) {
                st.executeUpdate(sql);
            }
            repairMeta(c);
            addColumns(c);
            // 18.3/18.4 stored multibranch scans as builds: a started "build" without a number is one
            st.executeUpdate("UPDATE queue_items SET kind='scan' WHERE kind='build' AND number IS NULL AND started=1");
        } catch (SQLException e) {
            c.close();
            throw e;
        }
        LOGGER.log(Level.INFO, "CI stability store opened: {0}", dbFile);
        ActivityLog.info("store", "opened " + dbFile);
        conn = c;
        return c;
    }

    /**
     * A {@code meta} table without the columns this store uses (k, v) — e.g. from a file another tool made — is
     * recreated: it only holds the alert baseline, so the next evaluation records the states silently again.
     */
    private static void repairMeta(Connection c) throws SQLException {
        Set<String> cols = columns(c, "meta");
        if (cols.contains("k") && cols.contains("v")) {
            return;
        }
        LOGGER.log(Level.WARNING, "CI stability: table meta has columns {0}, not (k, v): recreated", cols);
        ActivityLog.warning("store", "table meta had columns " + cols + ", not (k, v): recreated");
        try (Statement st = c.createStatement()) {
            st.executeUpdate("DROP TABLE meta");
            st.executeUpdate(META_TABLE);
        }
    }

    @SuppressFBWarnings(
            value = "SQL_NONCONSTANT_STRING_PASSED_TO_EXECUTE",
            justification = "ADDED_COLUMNS: compile-time constants only; no input reaches it")
    private static void addColumns(Connection c) throws SQLException {
        for (String[] a : ADDED_COLUMNS) {
            if (!columns(c, a[0]).contains(a[1])) {
                try (Statement st = c.createStatement()) {
                    st.executeUpdate("ALTER TABLE " + a[0] + " ADD COLUMN " + a[1] + " " + a[2]);
                }
            }
        }
    }

    @SuppressFBWarnings(
            value = "SQL_NONCONSTANT_STRING_PASSED_TO_EXECUTE",
            justification = "table names from this class only; no input reaches it")
    private static Set<String> columns(Connection c, String table) throws SQLException {
        Set<String> cols = new HashSet<>();
        try (Statement st = c.createStatement();
                ResultSet rs = st.executeQuery("PRAGMA table_info(" + table + ")")) {
            while (rs.next()) {
                cols.add(rs.getString("name"));
            }
        }
        return cols;
    }

    /** One finished run, as stored. */
    public record RunRow(
            @NonNull String job,
            int number,
            @NonNull String project,
            @CheckForNull String branch,
            boolean pr,
            @CheckForNull String revision,
            long startedMs,
            long durationMs,
            @NonNull String result) {}

    /** One stage of a stored run. */
    public record StageRow(
            @NonNull String job,
            int number,
            int idx,
            @NonNull String name,
            @NonNull String status,
            long startedMs,
            long durationMs) {}

    /** A run with its stages (empty for a non-Pipeline run). */
    /**
     * A relation of a run to another run.
     *
     * @param kind {@code upstream} (started by it), {@code parameter} (a parameter holds its URL), {@code changelog}
     *     (a commit message of the run's changes mentions its URL)
     */
    public record LinkRow(
            @NonNull String job,
            int number,
            @NonNull String toJob,
            int toNumber,
            @NonNull String kind) {}

    /**
     * Something a run produced: a package, an image.
     *
     * @param kind what it is ({@code rpm}, {@code image}, ...): free text, the heading it is listed under
     * @param url where it is: absolute, or relative to the run's URL ({@code artifact/...}); null: not known
     * @param stages the stages it was produced in, innermost first; empty: not known (an archived artifact)
     */
    public record ProducedRow(
            @NonNull String job,
            int number,
            int idx,
            @NonNull String kind,
            @NonNull String name,
            @CheckForNull String url,
            @NonNull List<String> stages) {}

    /**
     * A run with its stages (empty for a non-Pipeline run), its links to other runs, the commits it built
     * (its changelog; branch runs only) and what it produced.
     */
    public record Recorded(
            @NonNull RunRow run,
            @NonNull List<StageRow> stages,
            @NonNull List<LinkRow> links,
            @NonNull List<String> commits,
            @NonNull List<ProducedRow> produced) {
        public Recorded(
                @NonNull RunRow run,
                @NonNull List<StageRow> stages,
                @NonNull List<LinkRow> links,
                @NonNull List<String> commits) {
            this(run, stages, links, commits, List.of());
        }

        public Recorded(@NonNull RunRow run, @NonNull List<StageRow> stages) {
            this(run, stages, List.of(), List.of());
        }

        public Recorded(@NonNull RunRow run, @NonNull List<StageRow> stages, @NonNull List<LinkRow> links) {
            this(run, stages, links, List.of());
        }
    }

    /** A commit a stored run built. */
    public record CommitRow(
            @NonNull String job, int number, @NonNull String sha) {}

    /**
     * A pull request as the SCM server reports it.
     *
     * @param state {@code OPEN}, {@code MERGED} or {@code DECLINED}
     * @param closedMs when it was merged or declined
     * @param mergeSha the commit the merge put on the target branch
     * @param firstCommitMs author time of its oldest commit
     * @param issueKeys the issues (tasks) it refers to
     */
    public record PullRequestRow(
            @NonNull String project,
            int id,
            @NonNull String title,
            @CheckForNull String author,
            @CheckForNull String fromBranch,
            @CheckForNull String toBranch,
            @NonNull String state,
            long createdMs,
            long updatedMs,
            @CheckForNull Long closedMs,
            @CheckForNull String mergeSha,
            @CheckForNull Long firstCommitMs,
            int commits,
            @CheckForNull String url,
            @NonNull List<String> issueKeys) {}

    /** An issue (task) as the issue tracker reports it. */
    public record IssueRow(
            @NonNull String key,
            @CheckForNull String summary,
            @CheckForNull String type,
            @CheckForNull String status,
            long createdMs,
            @CheckForNull String url,
            long fetchedMs) {}

    /** Write runs; their stored stages are left as they are. */
    public synchronized void upsertRuns(@NonNull List<RunRow> rows) throws SQLException {
        record(rows.stream().map(r -> new Recorded(r, List.of())).toList(), false);
    }

    /** Write runs with their stages: the stages stored for each run are replaced by the given ones. */
    public synchronized void record(@NonNull List<Recorded> recorded) throws SQLException {
        record(recorded, true);
    }

    private void record(@NonNull List<Recorded> recorded, boolean replaceStages) throws SQLException {
        if (recorded.isEmpty()) {
            return;
        }
        Connection c = connection();
        c.setAutoCommit(false);
        try (PreparedStatement run = c.prepareStatement("INSERT OR REPLACE INTO runs"
                        + "(job,number,project,branch,is_pr,revision,started_ms,duration_ms,result)"
                        + " VALUES (?,?,?,?,?,?,?,?,?)");
                PreparedStatement del = c.prepareStatement("DELETE FROM stages WHERE job=? AND number=?");
                PreparedStatement stage = c.prepareStatement("INSERT OR REPLACE INTO stages"
                        + "(job,number,idx,name,status,started_ms,duration_ms) VALUES (?,?,?,?,?,?,?)");
                PreparedStatement delLinks = c.prepareStatement("DELETE FROM links WHERE job=? AND number=?");
                PreparedStatement link = c.prepareStatement(
                        "INSERT OR REPLACE INTO links(job,number,to_job,to_number,kind) VALUES (?,?,?,?,?)");
                PreparedStatement delCommits = c.prepareStatement("DELETE FROM run_commits WHERE job=? AND number=?");
                PreparedStatement commit =
                        c.prepareStatement("INSERT OR IGNORE INTO run_commits(job,number,sha) VALUES (?,?,?)");
                PreparedStatement delProduced = c.prepareStatement("DELETE FROM produced WHERE job=? AND number=?");
                PreparedStatement produced = c.prepareStatement(
                        "INSERT OR REPLACE INTO produced(job,number,idx,kind,name,url,stages) VALUES (?,?,?,?,?,?,?)")) {
            for (Recorded rec : recorded) {
                RunRow r = rec.run();
                run.setString(1, r.job());
                run.setInt(2, r.number());
                run.setString(3, r.project());
                setNullable(run, 4, r.branch());
                run.setInt(5, r.pr() ? 1 : 0);
                setNullable(run, 6, r.revision());
                run.setLong(7, r.startedMs());
                run.setLong(8, r.durationMs());
                run.setString(9, r.result());
                run.addBatch();
                if (replaceStages) {
                    del.setString(1, r.job());
                    del.setInt(2, r.number());
                    del.addBatch();
                    delLinks.setString(1, r.job());
                    delLinks.setInt(2, r.number());
                    delLinks.addBatch();
                    delCommits.setString(1, r.job());
                    delCommits.setInt(2, r.number());
                    delCommits.addBatch();
                    delProduced.setString(1, r.job());
                    delProduced.setInt(2, r.number());
                    delProduced.addBatch();
                }
            }
            run.executeBatch();
            if (replaceStages) {
                del.executeBatch();
                for (Recorded rec : recorded) {
                    for (StageRow s : rec.stages()) {
                        stage.setString(1, s.job());
                        stage.setInt(2, s.number());
                        stage.setInt(3, s.idx());
                        stage.setString(4, s.name());
                        stage.setString(5, s.status());
                        stage.setLong(6, s.startedMs());
                        stage.setLong(7, s.durationMs());
                        stage.addBatch();
                    }
                }
                stage.executeBatch();
                delLinks.executeBatch();
                for (Recorded rec : recorded) {
                    for (LinkRow l : rec.links()) {
                        link.setString(1, l.job());
                        link.setInt(2, l.number());
                        link.setString(3, l.toJob());
                        link.setInt(4, l.toNumber());
                        link.setString(5, l.kind());
                        link.addBatch();
                    }
                }
                link.executeBatch();
                delCommits.executeBatch();
                for (Recorded rec : recorded) {
                    for (String sha : rec.commits()) {
                        commit.setString(1, rec.run().job());
                        commit.setInt(2, rec.run().number());
                        commit.setString(3, sha);
                        commit.addBatch();
                    }
                }
                commit.executeBatch();
                delProduced.executeBatch();
                for (Recorded rec : recorded) {
                    for (ProducedRow p : rec.produced()) {
                        produced.setString(1, p.job());
                        produced.setInt(2, p.number());
                        produced.setInt(3, p.idx());
                        produced.setString(4, p.kind());
                        produced.setString(5, p.name());
                        setNullable(produced, 6, p.url());
                        setNullable(produced, 7, p.stages().isEmpty() ? null : String.join("\n", p.stages()));
                        produced.addBatch();
                    }
                }
                produced.executeBatch();
            }
            c.commit();
        } catch (SQLException e) {
            c.rollback();
            throw e;
        } finally {
            c.setAutoCommit(true);
        }
    }

    /** The stored runs of one project (multibranch project or plain job), oldest first. */
    @NonNull
    public synchronized List<RunRow> runsOf(@NonNull String project) throws SQLException {
        try (PreparedStatement ps = connection()
                .prepareStatement("SELECT job,number,project,branch,is_pr,revision,started_ms,duration_ms,result"
                        + " FROM runs WHERE project=? ORDER BY started_ms")) {
            ps.setString(1, project);
            try (ResultSet rs = ps.executeQuery()) {
                return readRuns(rs);
            }
        }
    }

    /** The stored stages of the runs of one project. */
    @NonNull
    public synchronized List<StageRow> stagesOf(@NonNull String project) throws SQLException {
        List<StageRow> out = new ArrayList<>();
        try (PreparedStatement ps = connection()
                .prepareStatement("SELECT s.job,s.number,s.idx,s.name,s.status,s.started_ms,s.duration_ms"
                        + " FROM stages s JOIN runs r ON r.job=s.job AND r.number=s.number"
                        + " WHERE r.project=? ORDER BY s.job, s.number, s.idx")) {
            ps.setString(1, project);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new StageRow(
                            rs.getString(1),
                            rs.getInt(2),
                            rs.getInt(3),
                            rs.getString(4),
                            rs.getString(5),
                            rs.getLong(6),
                            rs.getLong(7)));
                }
            }
        }
        return out;
    }

    private static List<RunRow> readRuns(ResultSet rs) throws SQLException {
        List<RunRow> out = new ArrayList<>();
        while (rs.next()) {
            out.add(new RunRow(
                    rs.getString(1),
                    rs.getInt(2),
                    rs.getString(3),
                    rs.getString(4),
                    rs.getInt(5) != 0,
                    rs.getString(6),
                    rs.getLong(7),
                    rs.getLong(8),
                    rs.getString(9)));
        }
        return out;
    }

    private static void setNullable(PreparedStatement ps, int i, @CheckForNull String v) throws SQLException {
        if (v == null) {
            ps.setNull(i, Types.VARCHAR);
        } else {
            ps.setString(i, v);
        }
    }

    /** Every stored run, oldest first. */
    @NonNull
    public synchronized List<RunRow> allRuns() throws SQLException {
        try (Statement st = connection().createStatement();
                ResultSet rs = st.executeQuery("SELECT job,number,project,branch,is_pr,revision,"
                        + "started_ms,duration_ms,result FROM runs ORDER BY started_ms")) {
            return readRuns(rs);
        }
    }

    public synchronized int countRuns() throws SQLException {
        try (Statement st = connection().createStatement();
                ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM runs")) {
            return rs.next() ? rs.getInt(1) : 0;
        }
    }

    /**
     * Write a consistent, self-contained copy of the store to {@code target} (which must not exist or be
     * empty). {@code VACUUM INTO} includes what still sits in the WAL, which a plain file copy would miss.
     */
    public synchronized void snapshot(@NonNull File target) throws SQLException {
        try (PreparedStatement ps = connection().prepareStatement("VACUUM INTO ?")) {
            ps.setString(1, target.getAbsolutePath());
            ps.executeUpdate();
        }
    }

    /**
     * Merge an exported store ({@link #snapshot}) into this one: every run of {@code src} is written by its
     * {@code (job, number)} key, replacing the same run here; runs only here are kept. Returns the number of
     * runs imported. Fails (and changes nothing) when {@code src} is not a SQLite file with a {@code runs} table.
     */
    public synchronized int importFrom(@NonNull File src) throws SQLException {
        Connection c = connection();
        try (PreparedStatement ps = c.prepareStatement("ATTACH DATABASE ? AS src")) {
            ps.setString(1, src.getAbsolutePath());
            ps.executeUpdate();
        }
        try {
            if (!srcHasTable(c, "runs")) {
                throw new SQLException("not a CI Stability export: it has no runs table");
            }
            c.setAutoCommit(false);
            try (Statement st = c.createStatement()) {
                int n = st.executeUpdate("INSERT OR REPLACE INTO main.runs"
                        + "(job,number,project,branch,is_pr,revision,started_ms,duration_ms,result)"
                        + " SELECT job,number,project,branch,is_pr,revision,started_ms,duration_ms,result"
                        + " FROM src.runs");
                if (srcHasTable(c, "links")) {
                    st.executeUpdate("DELETE FROM main.links WHERE (job, number) IN"
                            + " (SELECT DISTINCT job, number FROM src.links)");
                    st.executeUpdate("INSERT OR REPLACE INTO main.links(job,number,to_job,to_number,kind)"
                            + " SELECT job,number,to_job,to_number,kind FROM src.links");
                }
                if (srcHasTable(c, "run_commits")) {
                    st.executeUpdate("INSERT OR IGNORE INTO main.run_commits(job,number,sha)"
                            + " SELECT job,number,sha FROM src.run_commits");
                }
                if (srcHasTable(c, "produced")) {
                    st.executeUpdate("DELETE FROM main.produced WHERE (job, number) IN"
                            + " (SELECT DISTINCT job, number FROM src.produced)");
                    st.executeUpdate("INSERT OR REPLACE INTO main.produced(job,number,idx,kind,name,url,stages)"
                            + " SELECT job,number,idx,kind,name,url,stages FROM src.produced");
                }
                if (srcHasTable(c, "pull_requests")) {
                    st.executeUpdate("INSERT OR REPLACE INTO main.pull_requests SELECT * FROM src.pull_requests");
                }
                if (srcHasTable(c, "issues")) {
                    st.executeUpdate("INSERT OR REPLACE INTO main.issues SELECT * FROM src.issues");
                }
                if (srcHasTable(c, "queue_samples")) { // the local copy of a production queue history
                    st.executeUpdate(
                            srcHasColumn(c, "queue_samples", "agent_length")
                                    ? "INSERT OR IGNORE INTO main.queue_samples"
                                            + "(at_ms,length,longest_ms,agent_length,agent_longest_ms)"
                                            + " SELECT at_ms,length,longest_ms,agent_length,agent_longest_ms"
                                            + " FROM src.queue_samples"
                                    : "INSERT OR IGNORE INTO main.queue_samples(at_ms,length,longest_ms)"
                                            + " SELECT at_ms,length,longest_ms FROM src.queue_samples");
                }
                if (srcHasTable(c, "alert_events")) {
                    st.executeUpdate("INSERT OR IGNORE INTO main.alert_events SELECT * FROM src.alert_events");
                }
                if (srcHasTable(c, "alert_samples")) {
                    st.executeUpdate("INSERT OR IGNORE INTO main.alert_samples SELECT * FROM src.alert_samples");
                }
                if (srcHasTable(c, "queue_items")) {
                    st.executeUpdate("INSERT OR IGNORE INTO main.queue_items"
                            + "(id,job,number,kind,label,entered_ms,left_ms,blocked_ms,agent_ms,started,why)"
                            + " SELECT id,job,number,kind,label,entered_ms,left_ms,blocked_ms,agent_ms,started,why"
                            + " FROM src.queue_items");
                }
                if (srcHasTable(c, "stages")) { // exports made before stages were recorded have none
                    st.executeUpdate("DELETE FROM main.stages WHERE (job, number) IN"
                            + " (SELECT DISTINCT job, number FROM src.stages)");
                    st.executeUpdate("INSERT OR REPLACE INTO main.stages"
                            + "(job,number,idx,name,status,started_ms,duration_ms)"
                            + " SELECT job,number,idx,name,status,started_ms,duration_ms FROM src.stages");
                }
                c.commit();
                return n;
            } catch (SQLException e) {
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(true);
            }
        } finally {
            try (Statement st = c.createStatement()) {
                st.executeUpdate("DETACH DATABASE src");
            }
        }
    }

    /** An active alert, as stored. */
    public record AlertState(
            @NonNull String key,
            @NonNull String rule,
            @NonNull String project,
            @NonNull String view,
            @NonNull String row,
            @NonNull String lane,
            @NonNull String laneName,
            @CheckForNull String job,
            @NonNull String level,
            @NonNull String value,
            @NonNull String detail,
            long sinceMs,
            long updatedMs) {}

    /** Active alerts by key. */
    @NonNull
    public synchronized Map<String, AlertState> alerts() throws SQLException {
        Map<String, AlertState> out = new LinkedHashMap<>();
        try (Statement st = connection().createStatement();
                ResultSet rs = st.executeQuery("SELECT key,rule,project,view,row_label,lane,lane_name,job,level,"
                        + "value,detail,since_ms,updated_ms FROM alerts ORDER BY since_ms DESC")) {
            while (rs.next()) {
                AlertState a = new AlertState(
                        rs.getString(1),
                        rs.getString(2),
                        rs.getString(3),
                        rs.getString(4),
                        rs.getString(5),
                        rs.getString(6),
                        rs.getString(7),
                        rs.getString(8),
                        rs.getString(9),
                        rs.getString(10),
                        rs.getString(11),
                        rs.getLong(12),
                        rs.getLong(13));
                out.put(a.key(), a);
            }
        }
        return out;
    }

    public synchronized void putAlert(@NonNull AlertState a) throws SQLException {
        try (PreparedStatement ps = connection()
                .prepareStatement("INSERT OR REPLACE INTO alerts(key,rule,project,view,row_label,lane,lane_name,job,"
                        + "level,value,detail,since_ms,updated_ms) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
            ps.setString(1, a.key());
            ps.setString(2, a.rule());
            ps.setString(3, a.project());
            ps.setString(4, a.view());
            ps.setString(5, a.row());
            ps.setString(6, a.lane());
            ps.setString(7, a.laneName());
            setNullable(ps, 8, a.job());
            ps.setString(9, a.level());
            ps.setString(10, a.value());
            ps.setString(11, a.detail());
            ps.setLong(12, a.sinceMs());
            ps.setLong(13, a.updatedMs());
            ps.executeUpdate();
        }
    }

    public synchronized void deleteAlert(@NonNull String key) throws SQLException {
        try (PreparedStatement ps = connection().prepareStatement("DELETE FROM alerts WHERE key=?")) {
            ps.setString(1, key);
            ps.executeUpdate();
        }
    }

    @CheckForNull
    public synchronized String meta(@NonNull String k) throws SQLException {
        try (PreparedStatement ps = connection().prepareStatement("SELECT v FROM meta WHERE k=?")) {
            ps.setString(1, k);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    public synchronized void putMeta(@NonNull String k, @NonNull String v) throws SQLException {
        try (PreparedStatement ps = connection().prepareStatement("INSERT OR REPLACE INTO meta(k,v) VALUES (?,?)")) {
            ps.setString(1, k);
            ps.setString(2, v);
            ps.executeUpdate();
        }
    }

    /** Every stored stage. */
    @NonNull
    public synchronized List<StageRow> allStages() throws SQLException {
        List<StageRow> out = new ArrayList<>();
        try (Statement st = connection().createStatement();
                ResultSet rs =
                        st.executeQuery("SELECT job,number,idx,name,status,started_ms,duration_ms FROM stages")) {
            while (rs.next()) {
                out.add(new StageRow(
                        rs.getString(1),
                        rs.getInt(2),
                        rs.getInt(3),
                        rs.getString(4),
                        rs.getString(5),
                        rs.getLong(6),
                        rs.getLong(7)));
            }
        }
        return out;
    }

    /** Every stored link. */
    @NonNull
    public synchronized List<LinkRow> allLinks() throws SQLException {
        List<LinkRow> out = new ArrayList<>();
        try (Statement st = connection().createStatement();
                ResultSet rs = st.executeQuery("SELECT job,number,to_job,to_number,kind FROM links")) {
            while (rs.next()) {
                out.add(new LinkRow(rs.getString(1), rs.getInt(2), rs.getString(3), rs.getInt(4), rs.getString(5)));
            }
        }
        return out;
    }

    /** Everything the stored runs produced, in each run's order. */
    @NonNull
    public synchronized List<ProducedRow> allProduced() throws SQLException {
        List<ProducedRow> out = new ArrayList<>();
        try (Statement st = connection().createStatement();
                ResultSet rs = st.executeQuery(
                        "SELECT job,number,idx,kind,name,url,stages FROM produced ORDER BY job,number,idx")) {
            while (rs.next()) {
                String stages = rs.getString(7);
                out.add(new ProducedRow(
                        rs.getString(1),
                        rs.getInt(2),
                        rs.getInt(3),
                        rs.getString(4),
                        rs.getString(5),
                        rs.getString(6),
                        stages == null || stages.isEmpty() ? List.of() : List.of(stages.split("\n"))));
            }
        }
        return out;
    }

    /** Every stored run commit. */
    @NonNull
    public synchronized List<CommitRow> allRunCommits() throws SQLException {
        List<CommitRow> out = new ArrayList<>();
        try (Statement st = connection().createStatement();
                ResultSet rs = st.executeQuery("SELECT job,number,sha FROM run_commits")) {
            while (rs.next()) {
                out.add(new CommitRow(rs.getString(1), rs.getInt(2), rs.getString(3)));
            }
        }
        return out;
    }

    /** Write pull requests, replacing the stored row of the same {@code (project, id)}. */
    public synchronized void upsertPullRequests(@NonNull List<PullRequestRow> rows) throws SQLException {
        if (rows.isEmpty()) {
            return;
        }
        Connection c = connection();
        c.setAutoCommit(false);
        try (PreparedStatement ps = c.prepareStatement("INSERT OR REPLACE INTO pull_requests"
                + "(project,id,title,author,from_branch,to_branch,state,created_ms,updated_ms,closed_ms,merge_sha,"
                + "first_commit_ms,commits,url,issue_keys) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
            for (PullRequestRow p : rows) {
                ps.setString(1, p.project());
                ps.setInt(2, p.id());
                ps.setString(3, p.title());
                setNullable(ps, 4, p.author());
                setNullable(ps, 5, p.fromBranch());
                setNullable(ps, 6, p.toBranch());
                ps.setString(7, p.state());
                ps.setLong(8, p.createdMs());
                ps.setLong(9, p.updatedMs());
                setNullable(ps, 10, p.closedMs());
                setNullable(ps, 11, p.mergeSha());
                setNullable(ps, 12, p.firstCommitMs());
                ps.setInt(13, p.commits());
                setNullable(ps, 14, p.url());
                ps.setString(15, String.join(",", p.issueKeys()));
                ps.addBatch();
            }
            ps.executeBatch();
            c.commit();
        } catch (SQLException e) {
            c.rollback();
            throw e;
        } finally {
            c.setAutoCommit(true);
        }
    }

    /** Every stored pull request. */
    @NonNull
    public synchronized List<PullRequestRow> allPullRequests() throws SQLException {
        List<PullRequestRow> out = new ArrayList<>();
        try (Statement st = connection().createStatement();
                ResultSet rs = st.executeQuery("SELECT project,id,title,author,from_branch,to_branch,state,created_ms,"
                        + "updated_ms,closed_ms,merge_sha,first_commit_ms,commits,url,issue_keys"
                        + " FROM pull_requests ORDER BY created_ms")) {
            while (rs.next()) {
                String keys = rs.getString(15);
                out.add(new PullRequestRow(
                        rs.getString(1),
                        rs.getInt(2),
                        rs.getString(3),
                        rs.getString(4),
                        rs.getString(5),
                        rs.getString(6),
                        rs.getString(7),
                        rs.getLong(8),
                        rs.getLong(9),
                        nullableLong(rs, 10),
                        rs.getString(11),
                        nullableLong(rs, 12),
                        rs.getInt(13),
                        rs.getString(14),
                        keys == null || keys.isEmpty() ? List.of() : List.of(keys.split(","))));
            }
        }
        return out;
    }

    /** The stored {@code updated_ms} of each pull request of a project, by id: what needs no fetching again. */
    @NonNull
    public synchronized Map<Integer, Long> pullRequestVersions(@NonNull String project) throws SQLException {
        Map<Integer, Long> out = new java.util.HashMap<>();
        try (PreparedStatement ps =
                connection().prepareStatement("SELECT id,updated_ms FROM pull_requests WHERE project=?")) {
            ps.setString(1, project);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.put(rs.getInt(1), rs.getLong(2));
                }
            }
        }
        return out;
    }

    /** Write issues, replacing the stored row of the same key. */
    public synchronized void upsertIssues(@NonNull List<IssueRow> rows) throws SQLException {
        if (rows.isEmpty()) {
            return;
        }
        Connection c = connection();
        c.setAutoCommit(false);
        try (PreparedStatement ps = c.prepareStatement("INSERT OR REPLACE INTO issues"
                + "(key,summary,type,status,created_ms,url,fetched_ms) VALUES (?,?,?,?,?,?,?)")) {
            for (IssueRow i : rows) {
                ps.setString(1, i.key());
                setNullable(ps, 2, i.summary());
                setNullable(ps, 3, i.type());
                setNullable(ps, 4, i.status());
                ps.setLong(5, i.createdMs());
                setNullable(ps, 6, i.url());
                ps.setLong(7, i.fetchedMs());
                ps.addBatch();
            }
            ps.executeBatch();
            c.commit();
        } catch (SQLException e) {
            c.rollback();
            throw e;
        } finally {
            c.setAutoCommit(true);
        }
    }

    /** Every stored issue, by key. */
    @NonNull
    public synchronized Map<String, IssueRow> allIssues() throws SQLException {
        Map<String, IssueRow> out = new LinkedHashMap<>();
        try (Statement st = connection().createStatement();
                ResultSet rs =
                        st.executeQuery("SELECT key,summary,type,status,created_ms,url,fetched_ms FROM issues")) {
            while (rs.next()) {
                IssueRow i = new IssueRow(
                        rs.getString(1),
                        rs.getString(2),
                        rs.getString(3),
                        rs.getString(4),
                        rs.getLong(5),
                        rs.getString(6),
                        rs.getLong(7));
                out.put(i.key(), i);
            }
        }
        return out;
    }

    @CheckForNull
    private static Long nullableLong(ResultSet rs, int i) throws SQLException {
        long v = rs.getLong(i);
        return rs.wasNull() ? null : v;
    }

    private static void setNullable(PreparedStatement ps, int i, @CheckForNull Long v) throws SQLException {
        if (v == null) {
            ps.setNull(i, Types.INTEGER);
        } else {
            ps.setLong(i, v);
        }
    }

    /** Whether the attached import source ({@code src}) has the table. */
    @SuppressFBWarnings(
            value = "SQL_NONCONSTANT_STRING_PASSED_TO_EXECUTE",
            justification = "table names from this class only; no input reaches it")
    private static boolean srcHasColumn(Connection c, String table, String column) throws SQLException {
        try (Statement st = c.createStatement();
                ResultSet rs = st.executeQuery("PRAGMA src.table_info(" + table + ")")) {
            while (rs.next()) {
                if (column.equals(rs.getString("name"))) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean srcHasTable(Connection c, String table) throws SQLException {
        try (PreparedStatement ps =
                c.prepareStatement("SELECT COUNT(*) FROM src.sqlite_master WHERE type='table' AND name=?")) {
            ps.setString(1, table);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getInt(1) > 0;
            }
        }
    }

    /**
     * One minute of the build queue: builds waiting, and how long the longest of them had waited; of them, those
     * waiting for an agent (time since they could start).
     */
    public record QueueSample(long atMs, int length, long longestMs, int agentLength, long agentLongestMs) {
        public QueueSample(long atMs, int length, long longestMs) {
            this(atMs, length, longestMs, length, longestMs);
        }
    }

    /** Store a sample; samples older than {@link #QUEUE_KEEP_MS} go. */
    public synchronized void addQueueSample(@NonNull QueueSample q) throws SQLException {
        Connection c = connection();
        try (PreparedStatement ps = c.prepareStatement("INSERT OR REPLACE INTO queue_samples"
                + "(at_ms,length,longest_ms,agent_length,agent_longest_ms) VALUES (?,?,?,?,?)")) {
            ps.setLong(1, q.atMs());
            ps.setInt(2, q.length());
            ps.setLong(3, q.longestMs());
            ps.setInt(4, q.agentLength());
            ps.setLong(5, q.agentLongestMs());
            ps.executeUpdate();
        }
        try (PreparedStatement ps = c.prepareStatement("DELETE FROM queue_samples WHERE at_ms < ?")) {
            ps.setLong(1, q.atMs() - QUEUE_KEEP_MS);
            ps.executeUpdate();
        }
    }

    /**
     * The samples in {@code [from, to)} in buckets of {@code bucketMs} (aligned to UTC multiples), oldest first.
     * {@code overLength} / {@code overWaitMs}: count the samples above them (minutes over a threshold).
     */
    @NonNull
    public synchronized List<QueueBucket> queueBuckets(
            long from, long to, long bucketMs, int overLength, long overWaitMs) throws SQLException {
        List<QueueBucket> out = new ArrayList<>();
        try (PreparedStatement ps = connection()
                .prepareStatement("SELECT (at_ms / ?) * ? AS b, COUNT(*), MAX(length), AVG(length), MAX(longest_ms),"
                        + " SUM(CASE WHEN length > ? THEN 1 ELSE 0 END),"
                        + " SUM(CASE WHEN longest_ms > ? THEN 1 ELSE 0 END),"
                        + " MAX(agent_length), AVG(agent_length), MAX(agent_longest_ms)"
                        + " FROM queue_samples WHERE at_ms >= ? AND at_ms < ? GROUP BY b ORDER BY b")) {
            ps.setLong(1, bucketMs);
            ps.setLong(2, bucketMs);
            ps.setInt(3, overLength);
            ps.setLong(4, overWaitMs);
            ps.setLong(5, from);
            ps.setLong(6, to);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new QueueBucket(
                            rs.getLong(1),
                            rs.getInt(2),
                            rs.getInt(3),
                            rs.getDouble(4),
                            rs.getLong(5),
                            rs.getInt(6),
                            rs.getInt(7),
                            rs.getInt(8),
                            rs.getDouble(9),
                            rs.getLong(10)));
                }
            }
        }
        return out;
    }

    /**
     * Queue samples aggregated over a bucket.
     *
     * @param samples how many minutes were sampled
     * @param overLength samples with more builds waiting than the threshold asked for
     * @param overWait samples with a longer wait than the threshold asked for
     */
    public record QueueBucket(
            long startMs,
            int samples,
            int maxLength,
            double avgLength,
            long maxWaitMs,
            int overLength,
            int overWait,
            int maxAgentLength,
            double avgAgentLength,
            long maxAgentWaitMs) {}

    /**
     * An item that left the build queue.
     *
     * @param id the queue id (unique with {@code enteredMs})
     * @param job the job full name (of a node block: its Pipeline)
     * @param number the build, when known
     * @param kind {@code build} (a build waiting to start) or {@code node} (a Pipeline's node block waiting for an
     *     agent)
     * @param blockedMs time blocked (no concurrent builds, throttled, ...): by design
     * @param agentMs time ready to run, waiting for an agent (executor)
     */
    public record QueueItemRow(
            long id,
            @NonNull String job,
            @CheckForNull Integer number,
            @NonNull String kind,
            @CheckForNull String label,
            long enteredMs,
            long leftMs,
            long blockedMs,
            long agentMs,
            boolean started,
            @CheckForNull String why) {}

    /** Store an item that left the queue; items older than {@link #QUEUE_KEEP_MS} go. */
    public synchronized void addQueueItem(@NonNull QueueItemRow r) throws SQLException {
        Connection c = connection();
        try (PreparedStatement ps = c.prepareStatement("INSERT OR REPLACE INTO queue_items"
                + "(id,job,number,kind,label,entered_ms,left_ms,blocked_ms,agent_ms,started,why)"
                + " VALUES (?,?,?,?,?,?,?,?,?,?,?)")) {
            ps.setLong(1, r.id());
            ps.setString(2, r.job());
            Integer number = r.number();
            if (number == null) {
                ps.setNull(3, Types.INTEGER);
            } else {
                ps.setInt(3, number);
            }
            ps.setString(4, r.kind());
            setNullable(ps, 5, r.label());
            ps.setLong(6, r.enteredMs());
            ps.setLong(7, r.leftMs());
            ps.setLong(8, r.blockedMs());
            ps.setLong(9, r.agentMs());
            ps.setInt(10, r.started() ? 1 : 0);
            setNullable(ps, 11, r.why());
            ps.executeUpdate();
        }
        try (PreparedStatement ps = c.prepareStatement("DELETE FROM queue_items WHERE left_ms < ?")) {
            ps.setLong(1, r.leftMs() - QUEUE_KEEP_MS);
            ps.executeUpdate();
        }
    }

    /**
     * Items that left the queue in {@code [from, to)} after waiting (agent + blocked) at least {@link #WAITED_MS},
     * the longest first.
     */
    @NonNull
    public synchronized List<QueueItemRow> longestQueueItems(long from, long to, int limit) throws SQLException {
        List<QueueItemRow> out = new ArrayList<>();
        try (PreparedStatement ps = connection()
                .prepareStatement("SELECT id,job,number,kind,label,entered_ms,left_ms,blocked_ms,agent_ms,started,why"
                        + " FROM queue_items WHERE left_ms >= ? AND left_ms < ? AND agent_ms + blocked_ms >= ?"
                        + " ORDER BY agent_ms + blocked_ms DESC LIMIT ?")) {
            ps.setLong(1, from);
            ps.setLong(2, to);
            ps.setLong(3, WAITED_MS);
            ps.setInt(4, limit);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    int n = rs.getInt(3);
                    Integer number = rs.wasNull() ? null : n;
                    out.add(new QueueItemRow(
                            rs.getLong(1),
                            rs.getString(2),
                            number,
                            rs.getString(4),
                            rs.getString(5),
                            rs.getLong(6),
                            rs.getLong(7),
                            rs.getLong(8),
                            rs.getLong(9),
                            rs.getInt(10) == 1,
                            rs.getString(11)));
                }
            }
        }
        return out;
    }

    /**
     * Queue items per bucket: how many entered, how many started (left to run), and of those that left, the agent
     * waits; builds and node blocks only. {@code scans}: multibranch scans that entered, apart.
     */
    public record QueueFlow(
            long startMs, int entered, int started, int waited, long agentWaitMax, long agentWaitSum, int scans) {}

    @NonNull
    public synchronized List<QueueFlow> queueFlow(long from, long to, long bucketMs) throws SQLException {
        java.util.TreeMap<Long, long[]> b = new java.util.TreeMap<>();
        try (PreparedStatement ps = connection()
                .prepareStatement("SELECT (entered_ms / ?) * ? AS b, SUM(kind <> 'scan'), SUM(kind = 'scan')"
                        + " FROM queue_items WHERE entered_ms >= ? AND entered_ms < ? GROUP BY b")) {
            ps.setLong(1, bucketMs);
            ps.setLong(2, bucketMs);
            ps.setLong(3, from);
            ps.setLong(4, to);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long[] v = b.computeIfAbsent(rs.getLong(1), k -> new long[6]);
                    v[0] = rs.getLong(2);
                    v[5] = rs.getLong(3);
                }
            }
        }
        try (PreparedStatement ps = connection()
                .prepareStatement("SELECT (left_ms / ?) * ? AS b, SUM(started),"
                        + " SUM(CASE WHEN agent_ms >= ? THEN 1 ELSE 0 END), MAX(agent_ms), SUM(agent_ms)"
                        + " FROM queue_items WHERE left_ms >= ? AND left_ms < ? AND kind <> 'scan' GROUP BY b")) {
            ps.setLong(1, bucketMs);
            ps.setLong(2, bucketMs);
            ps.setLong(3, WAITED_MS);
            ps.setLong(4, from);
            ps.setLong(5, to);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long[] v = b.computeIfAbsent(rs.getLong(1), k -> new long[6]);
                    v[1] = rs.getLong(2);
                    v[2] = rs.getLong(3);
                    v[3] = rs.getLong(4);
                    v[4] = rs.getLong(5);
                }
            }
        }
        List<QueueFlow> out = new ArrayList<>();
        b.forEach((k, v) -> out.add(new QueueFlow(k, (int) v[0], (int) v[1], (int) v[2], v[3], v[4], (int) v[5])));
        return out;
    }

    /** The agent waits (ms) of items that left in {@code [from, to)}, with their label and when they left. */
    public record AgentWait(@NonNull String label, long agentMs, long leftMs) {}

    /** Every build or node block (not scans) that waited for an agent at least {@code minMs}. */
    @NonNull
    public synchronized List<AgentWait> agentWaits(long from, long to, long minMs) throws SQLException {
        List<AgentWait> out = new ArrayList<>();
        try (PreparedStatement ps = connection()
                .prepareStatement("SELECT COALESCE(label,''), agent_ms, left_ms FROM queue_items"
                        + " WHERE left_ms >= ? AND left_ms < ? AND agent_ms >= ? AND kind <> 'scan'")) {
            ps.setLong(1, from);
            ps.setLong(2, to);
            ps.setLong(3, minMs);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new AgentWait(rs.getString(1), rs.getLong(2), rs.getLong(3)));
                }
            }
        }
        return out;
    }

    /** How long a build was in the queue (blocked and waiting for an agent) before it left it. */
    public record QueueWait(@NonNull String job, long waitMs) {}

    /** The builds (not node blocks, not scans) that left the queue in {@code [from, to)}, with their job. */
    @NonNull
    public synchronized List<QueueWait> queueWaits(long from, long to) throws SQLException {
        List<QueueWait> out = new ArrayList<>();
        try (PreparedStatement ps = connection()
                .prepareStatement("SELECT job, blocked_ms + agent_ms FROM queue_items"
                        + " WHERE left_ms >= ? AND left_ms < ? AND kind = 'build'")) {
            ps.setLong(1, from);
            ps.setLong(2, to);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new QueueWait(rs.getString(1), rs.getLong(2)));
                }
            }
        }
        return out;
    }

    /** Per label, the builds and node blocks (not scans) that left the queue in {@code [from, to)}. */
    @NonNull
    public synchronized Map<String, int[]> queueItemsByLabel(long from, long to) throws SQLException {
        Map<String, int[]> out = new LinkedHashMap<>();
        try (PreparedStatement ps = connection()
                .prepareStatement("SELECT COALESCE(label,''), COUNT(*), SUM(started), SUM(blocked_ms > 0)"
                        + " FROM queue_items WHERE left_ms >= ? AND left_ms < ? AND kind <> 'scan' GROUP BY 1")) {
            ps.setLong(1, from);
            ps.setLong(2, to);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.put(rs.getString(1), new int[] {rs.getInt(2), rs.getInt(3), rs.getInt(4)});
                }
            }
        }
        return out;
    }

    /** The oldest queue item record, or 0 without any. */
    public synchronized long firstQueueItem() throws SQLException {
        try (Statement st = connection().createStatement();
                ResultSet rs = st.executeQuery("SELECT MIN(left_ms) FROM queue_items")) {
            return rs.next() ? rs.getLong(1) : 0;
        }
    }

    /** The oldest queue sample, or 0 without any. */
    public synchronized long firstQueueSample() throws SQLException {
        try (Statement st = connection().createStatement();
                ResultSet rs = st.executeQuery("SELECT MIN(at_ms) FROM queue_samples")) {
            return rs.next() ? rs.getLong(1) : 0;
        }
    }

    /** A point of an alert's measurement. */
    public record AlertSample(
            @NonNull String key,
            long atMs,
            double value,
            double warning,
            double critical,
            @NonNull String level,
            @NonNull String unit,
            boolean below) {}

    /**
     * Store a sample unless the alert has one less than {@link #ALERT_SAMPLE_EVERY_MS} old at the same level;
     * samples older than {@link #ALERT_SAMPLES_KEEP_MS} go. Returns whether it was stored.
     */
    public synchronized boolean addAlertSample(@NonNull AlertSample a) throws SQLException {
        Connection c = connection();
        try (PreparedStatement ps =
                c.prepareStatement("SELECT at_ms, level FROM alert_samples WHERE key=? ORDER BY at_ms DESC LIMIT 1")) {
            ps.setString(1, a.key());
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()
                        && a.atMs() - rs.getLong(1) < ALERT_SAMPLE_EVERY_MS
                        && a.level().equals(rs.getString(2))) {
                    return false;
                }
            }
        }
        try (PreparedStatement ps = c.prepareStatement("INSERT OR REPLACE INTO alert_samples"
                + "(key,at_ms,value,warning,critical,level,unit,below) VALUES (?,?,?,?,?,?,?,?)")) {
            ps.setString(1, a.key());
            ps.setLong(2, a.atMs());
            ps.setDouble(3, a.value());
            ps.setDouble(4, a.warning());
            if (Double.isNaN(a.critical())) {
                ps.setNull(5, Types.REAL);
            } else {
                ps.setDouble(5, a.critical());
            }
            ps.setString(6, a.level());
            ps.setString(7, a.unit());
            ps.setInt(8, a.below() ? 1 : 0);
            ps.executeUpdate();
        }
        try (PreparedStatement ps = c.prepareStatement("DELETE FROM alert_samples WHERE at_ms < ?")) {
            ps.setLong(1, a.atMs() - ALERT_SAMPLES_KEEP_MS);
            ps.executeUpdate();
        }
        return true;
    }

    /** The samples of these alerts in {@code [from, to)}, oldest first. */
    @NonNull
    public synchronized List<AlertSample> alertSamples(@NonNull java.util.Collection<String> keys, long from, long to)
            throws SQLException {
        List<AlertSample> out = new ArrayList<>();
        try (PreparedStatement ps = connection()
                .prepareStatement("SELECT key,at_ms,value,warning,critical,level,unit,below FROM alert_samples"
                        + " WHERE key=? AND at_ms >= ? AND at_ms < ? ORDER BY at_ms")) {
            for (String k : keys) {
                ps.setString(1, k);
                ps.setLong(2, from);
                ps.setLong(3, to);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        double crit = rs.getDouble(5);
                        out.add(new AlertSample(
                                rs.getString(1),
                                rs.getLong(2),
                                rs.getDouble(3),
                                rs.getDouble(4),
                                rs.wasNull() ? Double.NaN : crit,
                                rs.getString(6),
                                rs.getString(7),
                                rs.getInt(8) == 1));
                    }
                }
            }
        }
        return out;
    }

    /** An alert notification, as stored. */
    public record AlertEvent(
            long atMs,
            @NonNull String key,
            @NonNull String kind,
            @NonNull String previous,
            @NonNull String rule,
            @NonNull String project,
            @NonNull String subject,
            @NonNull String value,
            @NonNull String detail) {}

    public synchronized void addAlertEvent(@NonNull AlertEvent e) throws SQLException {
        try (PreparedStatement ps = connection()
                .prepareStatement("INSERT OR REPLACE INTO alert_events"
                        + "(at_ms,key,kind,previous,rule,project,subject,value,detail) VALUES (?,?,?,?,?,?,?,?,?)")) {
            ps.setLong(1, e.atMs());
            ps.setString(2, e.key());
            ps.setString(3, e.kind());
            ps.setString(4, e.previous());
            ps.setString(5, e.rule());
            ps.setString(6, e.project());
            ps.setString(7, e.subject());
            ps.setString(8, e.value());
            ps.setString(9, e.detail());
            ps.executeUpdate();
        }
        try (PreparedStatement ps = connection().prepareStatement("DELETE FROM alert_events WHERE at_ms < ?")) {
            ps.setLong(1, e.atMs() - QUEUE_KEEP_MS);
            ps.executeUpdate();
        }
    }

    /** The notifications in {@code [from, to)}, newest first, at most {@code limit}. */
    @NonNull
    public synchronized List<AlertEvent> alertEvents(long from, long to, int limit) throws SQLException {
        List<AlertEvent> out = new ArrayList<>();
        try (PreparedStatement ps = connection()
                .prepareStatement("SELECT at_ms,key,kind,previous,rule,project,subject,value,detail FROM alert_events"
                        + " WHERE at_ms >= ? AND at_ms < ? ORDER BY at_ms DESC LIMIT ?")) {
            ps.setLong(1, from);
            ps.setLong(2, to);
            ps.setInt(3, limit);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new AlertEvent(
                            rs.getLong(1),
                            rs.getString(2),
                            rs.getString(3),
                            rs.getString(4),
                            rs.getString(5),
                            rs.getString(6),
                            rs.getString(7),
                            rs.getString(8),
                            rs.getString(9)));
                }
            }
        }
        return out;
    }

    /** Tests only. */
    synchronized void deleteAllRuns() throws SQLException {
        try (Statement st = connection().createStatement()) {
            st.executeUpdate("DELETE FROM runs");
            st.executeUpdate("DELETE FROM stages");
            st.executeUpdate("DELETE FROM links");
            st.executeUpdate("DELETE FROM run_commits");
            st.executeUpdate("DELETE FROM produced");
            st.executeUpdate("DELETE FROM pull_requests");
            st.executeUpdate("DELETE FROM issues");
        }
    }

    /**
     * Start over with an empty store: the current file is flushed, closed and renamed to {@code
     * stats-before-rebuild-<UTC time>.db} next to it (kept, never deleted: Import can merge it back); the next use
     * creates a new file with this plugin's tables only. Returns the kept file.
     */
    @NonNull
    public synchronized File rebuild(long nowMs) throws SQLException, IOException {
        if (conn != null) {
            try (Statement st = conn.createStatement()) {
                st.execute("PRAGMA wal_checkpoint(TRUNCATE)"); // everything into the main file before it moves
            }
        }
        close();
        File dir = dbFile.getParentFile();
        String stamp = java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
                .withZone(java.time.ZoneOffset.UTC)
                .format(java.time.Instant.ofEpochMilli(nowMs));
        File kept = new File(dir, "stats-before-rebuild-" + stamp + ".db");
        if (dbFile.exists()) {
            Files.move(dbFile.toPath(), kept.toPath());
        }
        for (String suffix : new String[] {"-wal", "-shm"}) { // empty after the checkpoint
            Files.deleteIfExists(new File(dir, dbFile.getName() + suffix).toPath());
        }
        return kept;
    }

    /** Close the connection (Jenkins shutdown, tests). The next use reopens it. */
    public synchronized void close() {
        if (conn != null) {
            try {
                conn.close();
            } catch (SQLException e) {
                LOGGER.log(Level.FINE, "closing " + dbFile, e);
            }
            conn = null;
        }
    }
}
