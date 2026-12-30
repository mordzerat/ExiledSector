package exiledsector.charts.atlas;

import com.fs.starfarer.api.EveryFrameScript;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.SectorAPI;
import exiledsector.compat.XCoreJobsCompat;
import org.apache.log4j.Logger;

import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Calculate the cold lane graph and cloud masks before a player opens an existing Atlas. */
public final class AtlasWarmup implements EveryFrameScript {
    private static final Logger LOG = Logger.getLogger(AtlasWarmup.class);
    private static final int MAX_CELLS = 64;
    private int frames;

    /*
     * @sps atlas-warmup.schedule
     * @what Schedule one attempt after campaign scripts have had a frame to initialize.
     * @params sector - Campaign being loaded.
     * @pre Run on the game thread for an enabled Star Charts domain.
     * @sideEffects May install a transient script. Does not create Atlas state.
     */
    public static void schedule(SectorAPI sector) {
        if (XCoreJobsCompat.available() && AtlasState.getIfCreated(sector) != null) {
            sector.removeTransientScriptsOfClass(AtlasWarmup.class);
            sector.addTransientScript(new AtlasWarmup());
        }
    }

    /*
     * @sps atlas-warmup.done
     * @what Check whether the one submission opportunity has passed.
     * @params none
     * @sideEffects none
     * @returns True from the second update onward.
     */
    @Override
    public boolean isDone() {
        return frames >= 2;
    }

    /*
     * @sps atlas-warmup.paused
     * @what Allow preparation before unpausing a loaded campaign.
     * @params none
     * @sideEffects none
     * @returns True.
     */
    @Override
    public boolean runWhilePaused() {
        return true;
    }

    /*
     * @sps atlas-warmup.advance
     * @what Offer one bounded calculation on the second campaign update.
     * @params amount - Elapsed time, unused because readiness depends on frame order.
     * @sideEffects Counts updates, reads campaign state, may initialize the runtime generator, submit work or log a failure.
     */
    @Override
    public void advance(float amount) {
        if (++frames != 2) return;
        try {
            SectorAPI sector = Global.getSector();
            AtlasState state = AtlasState.getIfCreated(sector);
            if (state != null) offer(AtlasRuntime.generator(sector), state);
        } catch (RuntimeException error) {
            LOG.warn("Atlas cache preparation skipped", error);
        }
    }

    /*
     * @sps atlas-warmup.offer
     * @what Isolate the terrain rules, saved regions and visibility seeds from the live campaign.
     * @params target - Generator whose normal queries remain available immediately.
     * @params state - Current Atlas save used by the generator.
     * @pre Both inputs refer to the same campaign.
     * @sideEffects Reads mod gates and state. May enqueue work and fill only this generator's caches on delivery if recorded regions still match.
     * @returns Accepted handle or null if the scheduler declines.
     */
    static XCoreJobsCompat.Job offer(AtlasGenerator target, AtlasState state) {
        AtlasRules rules = target.rules();
        // Exclude anomaly callbacks, live gate predicates and the save from the worker.
        AtlasRules terrain = new AtlasRules(rules.regions(), Map.of(), Map.of(), rules.voidRule(),
                AtlasAnomalyChance.NEVER, rules.specials(), List.of());
        AtlasUnlocks gates = target.terrainGates();
        Map<Long, String> recorded = state.regionSnapshot();
        Set<AtlasCell> seeds = state.completedCells();
        seeds.addAll(state.cellsWith(AtlasState.LANES_REVEALED));
        List<AtlasCell> centres = seeds.stream().limit(MAX_CELLS).toList();
        long seed = target.seed();
        return XCoreJobsCompat.trySubmit(() -> prepare(seed, terrain, gates, recorded, centres), prepared -> {
            // Saved site assignments only grow via putIfAbsent. A reveal can race this calculation.
            if (state.recordedSites() == recorded.size()) target.acceptWarmup(prepared);
        }, error -> LOG.warn("Atlas cache preparation failed, using on-demand generation", error)).orElse(null);
    }

    /*
     * @sps atlas-warmup.prepare
     * @what Compute lane visibility, void flags and cloud masks around up to 64 distinct cells in breadth-first order.
     * @params seed - Atlas seed.
     * @params rules - Detached terrain and region data without live anomaly callbacks.
     * @params gates - Snapshot of active region gates.
     * @params recorded - Previously revealed site choices.
     * @params centres - Completed and revealed starting cells.
     * @sideEffects Populates private generator caches only.
     * @returns A generator ready to transfer its computed entries to the game thread.
     */
    private static AtlasGenerator prepare(long seed, AtlasRules rules, AtlasUnlocks gates, Map<Long, String> recorded,
                                          List<AtlasCell> centres) {
        AtlasGenerator local = new AtlasGenerator(seed, rules, gates, AtlasEffects.NONE, recorded::get);
        ArrayDeque<AtlasCell> frontier = new ArrayDeque<>(centres);
        Set<AtlasCell> seen = new HashSet<>(centres);
        for (int range = 0; range <= AtlasReach.VISIBLE_LANES && !frontier.isEmpty(); range++) {
            for (int count = frontier.size(); count > 0; count--) {
                for (AtlasCell next : local.lanes(frontier.remove())) {
                    if (seen.size() < MAX_CELLS && seen.add(next)) frontier.add(next);
                }
            }
        }
        return local;
    }
}
