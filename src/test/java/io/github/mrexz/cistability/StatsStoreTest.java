package io.github.mrexz.cistability;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class StatsStoreTest {

    @TempDir
    Path tmp;

    private static StatsStore.RunRow plain(int n, String result) {
        return new StatsStore.RunRow(
                "promote-component", n, "promote-component", null, false, null, n * 1_000L, 60_000L, result);
    }

    @Test
    void rebuildKeepsTheOldFileAndStartsEmpty() throws Exception {
        File db = tmp.resolve("stats.db").toFile();
        StatsStore store = new StatsStore(db);
        try {
            store.upsertRuns(List.of(plain(1, "SUCCESS")));
            File kept = store.rebuild(1_800_000_000_000L);
            assertEquals("stats-before-rebuild-20270115-080000.db", kept.getName());
            assertTrue(kept.isFile());
            assertTrue(store.allRuns().isEmpty(), "a new, empty store");
            store.upsertRuns(List.of(plain(2, "SUCCESS")));
            assertEquals(1, store.importFrom(kept), "the kept file merges back");
            assertEquals(2, store.allRuns().size());
        } finally {
            store.close();
        }
    }

    @Test
    void aForeignMetaTableIsRecreated() throws Exception {
        File db = tmp.resolve("foreign.db").toFile();
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + db.getAbsolutePath());
                Statement st = c.createStatement()) {
            st.executeUpdate("CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT)");
            st.executeUpdate("INSERT INTO meta VALUES ('x', 'y')");
        }
        StatsStore store = new StatsStore(db);
        try {
            assertNull(store.meta(AlertService.BASELINE));
            store.putMeta(AlertService.BASELINE, "42");
            assertEquals("42", store.meta(AlertService.BASELINE));
        } finally {
            store.close();
        }
    }

    @Test
    void importMergesAnExport() throws Exception {
        StatsStore prod = new StatsStore(tmp.resolve("prod.db").toFile());
        StatsStore local = new StatsStore(tmp.resolve("local.db").toFile());
        File export = tmp.resolve("export.db").toFile();
        try {
            prod.upsertRuns(List.of(plain(1, "SUCCESS"), plain(2, "SUCCESS")));
            prod.snapshot(export);

            local.upsertRuns(List.of(plain(2, "FAILURE"), plain(9, "SUCCESS")));
            assertEquals(2, local.importFrom(export));

            List<StatsStore.RunRow> all = local.allRuns();
            assertEquals(3, all.size(), "#1 added, #2 replaced, #9 (local only) kept");
            assertEquals(
                    "SUCCESS",
                    all.stream()
                            .filter(r -> r.number() == 2)
                            .findFirst()
                            .orElseThrow()
                            .result(),
                    "the imported run replaces the same run");
        } finally {
            prod.close();
            local.close();
        }
    }

    @Test
    void whatARunProducedIsReplacedPerRunAndTravelsWithExports() throws Exception {
        StatsStore prod = new StatsStore(tmp.resolve("prod.db").toFile());
        StatsStore local = new StatsStore(tmp.resolve("local.db").toFile());
        File export = tmp.resolve("export.db").toFile();
        try {
            StatsStore.RunRow run = plain(1, "SUCCESS");
            prod.record(List.of(new StatsStore.Recorded(
                    run,
                    List.of(),
                    List.of(),
                    List.of(),
                    List.of(new StatsStore.ProducedRow(
                            "promote-component", 1, 0, "rpm", "old.rpm", null, List.of())))));
            // recorded again (recalculation): replaced, not added to
            prod.record(List.of(new StatsStore.Recorded(
                    run,
                    List.of(),
                    List.of(),
                    List.of(),
                    List.of(
                            new StatsStore.ProducedRow(
                                    "promote-component",
                                    1,
                                    0,
                                    "rpm",
                                    "api-1.0-1.x86_64.rpm",
                                    "https://repo/x/",
                                    List.of("Upload", "Publish")),
                            new StatsStore.ProducedRow(
                                    "promote-component", 1, 1, "image", "os.img", null, List.of())))));
            List<StatsStore.ProducedRow> got = prod.allProduced();
            assertEquals(2, got.size(), got.toString());
            assertEquals("api-1.0-1.x86_64.rpm", got.get(0).name());
            assertEquals("https://repo/x/", got.get(0).url());
            assertEquals(List.of("Upload", "Publish"), got.get(0).stages(), "innermost first");
            assertEquals(List.of(), got.get(1).stages());
            // runs only: what they produced is left alone
            prod.upsertRuns(List.of(run));
            assertEquals(2, prod.allProduced().size());

            prod.snapshot(export);
            local.importFrom(export);
            assertEquals(got, local.allProduced(), "it comes with an import");
        } finally {
            prod.close();
            local.close();
        }
    }

    @Test
    void stagesAreReplacedPerRunAndTravelWithExports() throws Exception {
        StatsStore prod = new StatsStore(tmp.resolve("prod.db").toFile());
        StatsStore local = new StatsStore(tmp.resolve("local.db").toFile());
        File export = tmp.resolve("export.db").toFile();
        try {
            StatsStore.RunRow run = plain(1, "SUCCESS");
            prod.record(List.of(new StatsStore.Recorded(
                    run,
                    List.of(
                            new StatsStore.StageRow("promote-component", 1, 0, "Build", "SUCCESS", 0L, 10L),
                            new StatsStore.StageRow("promote-component", 1, 1, "Test", "SUCCESS", 0L, 20L)))));
            // recorded again (recalculation): its stages are replaced, not added to
            prod.record(List.of(new StatsStore.Recorded(
                    run, List.of(new StatsStore.StageRow("promote-component", 1, 0, "Build", "FAILED", 0L, 5L)))));
            List<StatsStore.StageRow> st = prod.stagesOf("promote-component");
            assertEquals(1, st.size());
            assertEquals("FAILED", st.get(0).status());
            // runs only: stages are left alone
            prod.upsertRuns(List.of(run));
            assertEquals(1, prod.stagesOf("promote-component").size());

            prod.snapshot(export);
            local.importFrom(export);
            assertEquals(1, local.stagesOf("promote-component").size(), "stages come with an import");
            assertEquals(1, local.runsOf("promote-component").size());
            assertEquals(0, local.runsOf("image-build").size());
        } finally {
            prod.close();
            local.close();
        }
    }

    @Test
    void importRejectsOtherFilesAndChangesNothing() throws Exception {
        StatsStore local = new StatsStore(tmp.resolve("local.db").toFile());
        try {
            local.upsertRuns(List.of(plain(1, "SUCCESS")));

            File text = tmp.resolve("notes.db").toFile();
            Files.writeString(text.toPath(), "not a database");
            assertThrows(SQLException.class, () -> local.importFrom(text));

            File otherDb = tmp.resolve("other.db").toFile();
            try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + otherDb.getAbsolutePath());
                    Statement st = c.createStatement()) {
                st.executeUpdate("CREATE TABLE builds (job TEXT)");
            }
            SQLException e = assertThrows(SQLException.class, () -> local.importFrom(otherDb));
            assertTrue(e.getMessage().contains("no runs table"), e.getMessage());

            assertEquals(1, local.countRuns());
            local.upsertRuns(List.of(plain(2, "SUCCESS"))); // still usable: the source was detached
            assertEquals(2, local.countRuns());
        } finally {
            local.close();
        }
    }

    @Test
    void upsertReplacesTheSameRun() throws Exception {
        StatsStore store = new StatsStore(tmp.resolve("stats.db").toFile());
        try {
            store.upsertRuns(List.of(new StatsStore.RunRow(
                    "components/billing-build/master",
                    7,
                    "components/billing-build",
                    "master",
                    false,
                    "abc",
                    1_000L,
                    60_000L,
                    "FAILURE")));
            // recorded again (recalculation): replaced, not added
            store.upsertRuns(List.of(new StatsStore.RunRow(
                    "components/billing-build/master",
                    7,
                    "components/billing-build",
                    "master",
                    false,
                    "abc",
                    1_000L,
                    60_000L,
                    "SUCCESS")));
            store.upsertRuns(List.of(new StatsStore.RunRow(
                    "promote-component", 7, "promote-component", null, false, null, 2_000L, 30_000L, "SUCCESS")));

            assertEquals(2, store.countRuns());
            List<StatsStore.RunRow> all = store.allRuns();
            assertEquals("SUCCESS", all.get(0).result());
            assertEquals("abc", all.get(0).revision());
            StatsStore.RunRow plain = all.get(1);
            assertNull(plain.branch(), "a plain job has no branch");
            assertNull(plain.revision());
        } finally {
            store.close();
        }
    }
}
