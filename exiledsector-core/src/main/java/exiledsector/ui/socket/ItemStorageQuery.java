package exiledsector.ui.socket;

import exiledsector.compat.XCoreJobsCompat;

import java.util.BitSet;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

final class ItemStorageQuery {

    private static final Comparator<ItemStorageRow> NEWEST_FIRST = Comparator.comparingInt(ItemStorageRow::storeOrder).reversed();
    private static final Comparator<ItemStorageRow> RAREST_FIRST = Comparator.comparingInt((ItemStorageRow row) -> row.rarity().ordinal()).reversed();

    static final int PREFETCH_MIN_ROWS = 256;

    // Only the panel holds live rows. Callbacks write to their own request, even after a refresh.
    private static final class Pending {
        private String query;
        private XCoreJobsCompat.Job job;
        private BitSet matches;
    }

    private List<ItemStorageRow> source;
    private List<List<String>> lines;
    private Pending pending;

    /*
     * @sps item-storage-query.prefetch
     * @what Use the typing delay to find matching text in a large stash when xCORE accepts a job.
     * @params rows - Current ordered rows, replaced as a unit when the stash changes.
     * @params query - Latest text in the search field.
     * @pre Call on the game thread.
     * @sideEffects Cancels prior work, caches a detached text snapshot per row list and may submit a search.
     */
    void prefetch(List<ItemStorageRow> rows, String query) {
        cancel();
        if (rows.size() < PREFETCH_MIN_ROWS || query.isBlank() || !XCoreJobsCompat.available()) return;
        ItemStorageSearch search = ItemStorageSearch.parse(query);
        if (search.isEmpty()) return;
        if (source != rows) {
            lines = rows.stream().map(row -> List.copyOf(row.searchLines())).toList();
            source = rows;
        }
        List<List<String>> snapshot = lines;
        Pending request = new Pending();
        request.query = query;
        request.job = XCoreJobsCompat.trySubmit(() -> search.matchingRows(snapshot), hits -> request.matches = hits, error -> {
            // A missing result uses the normal search when the typing delay expires.
        }).orElse(null);
        if (request.job != null) pending = request;
    }

    /*
     * @sps item-storage-query.cancel
     * @what Retire a superseded search while keeping the snapshot for further typing.
     * @params none
     * @pre Call on the game thread.
     * @sideEffects Requests cancellation of incomplete work and discards the request and its matches.
     */
    private void cancel() {
        if (pending != null) {
            if (pending.matches == null) pending.job.cancel();
            pending = null;
        }
    }

    /*
     * @sps item-storage-query.clear
     * @what Release the search state when the panel or its rows are replaced.
     * @params none
     * @pre Call on the game thread.
     * @sideEffects Cancels outstanding work and drops the row and text references.
     */
    void clear() {
        cancel();
        source = null;
        lines = null;
    }

    /*
     * @sps item-storage-query.apply
     * @what Combine matching text with the current status, rarity, optional modifier and sort settings.
     * @params rows - Display source in storage order.
     * @params filter - Active settings including the committed query.
     * @params withModifierSearch - Whether to apply advanced modifier constraints.
     * @pre Call on the game thread.
     * @sideEffects Cancels late work for the committed query and calculates any missing matches immediately.
     * @returns A sorted list of matching rows using prefetched indices only for the same text and row list.
     */
    List<ItemStorageRow> apply(List<ItemStorageRow> rows, ItemStorageFilter filter, boolean withModifierSearch) {
        BitSet hits = null;
        if (pending != null && source == rows && pending.query.equals(filter.query)) {
            hits = pending.matches;
            if (hits == null) cancel();
        }
        ItemStorageSearch search = hits == null ? ItemStorageSearch.parse(filter.query) : null;
        Stream<ItemStorageRow> candidates = hits == null ? rows.stream() : hits.stream().mapToObj(rows::get);
        return candidates
                .filter(row -> matchesStatus(row, filter))
                .filter(row -> filter.rarities.isEmpty() || filter.rarities.contains(row.rarity()))
                .filter(row -> search == null || search.matches(row.searchLines()))
                .filter(row -> !withModifierSearch || filter.modifierSearch.matches(row.statTotals()))
                .sorted(order(filter.sort))
                .toList();
    }

    private static Comparator<ItemStorageRow> order(ItemStorageFilter.Sort sort) {
        return switch (sort) {
            case NEWEST -> NEWEST_FIRST;
            case OLDEST -> NEWEST_FIRST.reversed();
            case RAREST -> RAREST_FIRST.thenComparing(NEWEST_FIRST);
        };
    }

    private static boolean matchesStatus(ItemStorageRow row, ItemStorageFilter filter) {
        ItemStorageFilter.Status status = row.installed() ? ItemStorageFilter.Status.INSTALLED : ItemStorageFilter.Status.FREE;
        return filter.statuses.isEmpty() || filter.statuses.contains(status);
    }
}
