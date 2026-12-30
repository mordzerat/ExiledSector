package exiledsector.ui.socket;

import exiledsector.compat.XCoreJobsCompat;
import exiledsector.items.ItemStatTotals;
import exiledsector.items.modifier.ItemRarity;
import exiledsector.testkit.TestGame;
import exiledsector.testkit.TestXCore;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.stream.IntStream;

import static exiledsector.testkit.TestXCore.field;
import static org.junit.jupiter.api.Assertions.*;

class XCoreStorageTest {

    /*
     * @sps storage-jobs.search
     * @what Check that prefetched text matches preserve live stash filters and late searches never delay the grid.
     * @params none
     * @sideEffects Opens a campaign fixture, changes local filters and may submit, cancel and collect search jobs.
     * @throws Exception - Campaign setup, job delivery or inspection of search state fails.
     * @throws AssertionError - Results, filtering or job lifetime differ from expected search behavior.
     */
    @Test
    void onlyCurrentMatchesReachTheGridAtTheTypingDeadline() throws Exception {
        var rows = IntStream.range(0, 512).mapToObj(i -> new ItemStorageRow(null, i,
                i % 2 == 0 ? ItemRarity.RARE : ItemRarity.COMMON,
                List.of("flux capacity " + i, "shield"), i % 3 == 0 ? "ship" : null, ItemStatTotals.NONE, 1)).toList();
        var filter = new ItemStorageFilter();
        var query = new ItemStorageQuery();
        try (TestGame game = TestGame.openInCampaign(); TestXCore jobs = new TestXCore(game)) {
            query.prefetch(rows, " ; , ");
            assertNull(field(query, "pending"), "empty terms");
            query.prefetch(rows, "old");
            Object previous = field(query, "pending");
            filter.setQuery("\"FLUX capacity\" 500+; Shield");
            query.prefetch(rows, filter.query);
            Object current = field(query, "pending");
            assertEquals(jobs.active(), current != null);
            filter.rarities.add(ItemRarity.RARE);
            filter.setSort(ItemStorageFilter.Sort.OLDEST);
            if (jobs.active()) {
                assertTrue(((XCoreJobsCompat.Job) field(previous, "job")).isCancelled());
                jobs.until(((XCoreJobsCompat.Job) field(current, "job"))::isDone);
                assertNotNull(field(current, "matches"), "worker must deliver indices");
            }
            var expected = List.of(rows.get(500), rows.get(502), rows.get(506), rows.get(508));
            assertEquals(expected, query.apply(rows, filter, true));
            filter.setQuery("flux 500+");
            query.prefetch(rows, filter.query);
            Object late = field(query, "pending");
            assertEquals(expected, query.apply(rows, filter, true), "no campaign frames before deadline");
            if (jobs.active()) {
                assertTrue(((XCoreJobsCompat.Job) field(late, "job")).isCancelled());
                query.prefetch(rows, "shield");
                Object closing = field(query, "pending");
                query.clear();
                assertTrue(((XCoreJobsCompat.Job) field(closing, "job")).isCancelled());
            }
        }
    }
}
