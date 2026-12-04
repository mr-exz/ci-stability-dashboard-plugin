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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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

    static final String[] SCHEMA = {
        "CREATE TABLE IF NOT EXISTS runs ("
                + " job TEXT NOT NULL," // full name of the run's job: components/ddb-build/master
                + " number INTEGER NOT NULL,"
                + " project TEXT NOT NULL," // multibranch project (components/ddb-build) or the plain job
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
        "CREATE TABLE IF NOT EXISTS meta (k TEXT NOT NULL PRIMARY KEY, v TEXT NOT NULL)",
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
        // the build queue, sampled every minute: how many builds waited, the longest wait
        "CREATE TABLE IF NOT EXISTS queue_samples ("
                + " at_ms INTEGER NOT NULL PRIMARY KEY,"
                + " length INTEGER NOT NULL,"
                + " longest_ms INTEGER NOT NULL)",
    };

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
        } catch (SQLException e) {
            c.close();
            throw e;
        }
        LOGGER.log(Level.INFO, "CI stability store opened: {0}", dbFile);
        ActivityLog.info("store", "opened " + dbFile);
        conn = c;
        return c;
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
     * A run with its stages (empty for a non-Pipeline run), its links to other runs and the commits it built
     * (its changelog; branch runs only).
     */
    public record Recorded(
            @NonNull RunRow run,
            @NonNull List<StageRow> stages,
            @NonNull List<LinkRow> links,
            @NonNull List<String> commits) {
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
                        c.prepareStatement("INSERT OR IGNORE INTO run_commits(job,number,sha) VALUES (?,?,?)")) {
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
                if (srcHasTable(c, "pull_requests")) {
                    st.executeUpdate("INSERT OR REPLACE INTO main.pull_requests SELECT * FROM src.pull_requests");
                }
                if (srcHasTable(c, "issues")) {
                    st.executeUpdate("INSERT OR REPLACE INTO main.issues SELECT * FROM src.issues");
                }
                if (srcHasTable(c, "queue_samples")) { // the local copy of a production queue history
                    st.executeUpdate("INSERT OR IGNORE INTO main.queue_samples(at_ms,length,longest_ms)"
                            + " SELECT at_ms,length,longest_ms FROM src.queue_samples");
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
    private static boolean srcHasTable(Connection c, String table) throws SQLException {
        try (PreparedStatement ps =
                c.prepareStatement("SELECT COUNT(*) FROM src.sqlite_master WHERE type='table' AND name=?")) {
            ps.setString(1, table);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getInt(1) > 0;
            }
        }
    }

    /** One minute of the build queue: builds waiting, and how long the longest of them had waited. */
    public record QueueSample(long atMs, int length, long longestMs) {}

    /** Store a sample; samples older than {@link #QUEUE_KEEP_MS} go. */
    public synchronized void addQueueSample(@NonNull QueueSample q) throws SQLException {
        Connection c = connection();
        try (PreparedStatement ps =
                c.prepareStatement("INSERT OR REPLACE INTO queue_samples(at_ms,length,longest_ms) VALUES (?,?,?)")) {
            ps.setLong(1, q.atMs());
            ps.setInt(2, q.length());
            ps.setLong(3, q.longestMs());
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
                        + " SUM(CASE WHEN longest_ms > ? THEN 1 ELSE 0 END)"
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
                            rs.getInt(7)));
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
            long startMs, int samples, int maxLength, double avgLength, long maxWaitMs, int overLength, int overWait) {}

    /** The oldest queue sample, or 0 without any. */
    public synchronized long firstQueueSample() throws SQLException {
        try (Statement st = connection().createStatement();
                ResultSet rs = st.executeQuery("SELECT MIN(at_ms) FROM queue_samples")) {
            return rs.next() ? rs.getLong(1) : 0;
        }
    }

    /** Tests only. */
    synchronized void deleteAllRuns() throws SQLException {
        try (Statement st = connection().createStatement()) {
            st.executeUpdate("DELETE FROM runs");
            st.executeUpdate("DELETE FROM stages");
            st.executeUpdate("DELETE FROM links");
            st.executeUpdate("DELETE FROM run_commits");
            st.executeUpdate("DELETE FROM pull_requests");
            st.executeUpdate("DELETE FROM issues");
        }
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
