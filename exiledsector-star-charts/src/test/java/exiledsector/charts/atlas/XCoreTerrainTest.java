package exiledsector.charts.atlas;

import exiledsector.testkit.TestGame;
import exiledsector.testkit.TestXCore;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Set;

import static exiledsector.testkit.TestXCore.field;
import static org.junit.jupiter.api.Assertions.*;

class XCoreTerrainTest {

    /*
     * @sps atlas-warmup.parity
     * @what Compare prepared terrain and lane caches with direct generation and reject stale site choices.
     * @params none
     * @sideEffects Opens a campaign fixture, runs optional jobs, changes a test save and generates cloud masks and routes.
     * @throws Exception - Plugin setup, callback polling or cache inspection fails.
     * @throws AssertionError - A gate is read off thread, caches are published incorrectly or terrain differs.
     */
    @Test
    void lanesAndTerrainRespectRevealedSites() throws Exception {
        try (TestGame game = TestGame.openInCampaign(); TestXCore jobs = new TestXCore(game)) {
            Thread owner = Thread.currentThread();
            AtlasRegion storms = new AtlasRegion("storm", 4f, 0, "weather", "storms", Map.of(), Map.of(), Map.of(),
                    -1, 0f, 1f, 0.75f, Map.of(), 0.6f, 0.4f);
            AtlasRules rules = TestAtlasRules.over(AtlasRegion.DEFAULT_NORMAL, storms)
                    .voidRule(new AtlasAnomalyChance(0.25f, 0f, 0.25f)).build();
            AtlasUnlocks gates = new AtlasUnlocks(id -> {
                assertSame(owner, Thread.currentThread());
                return "weather".equals(id);
            }, Set.of("storms"));
            AtlasState state = new AtlasState(713L);
            var target = new AtlasGenerator(state.seed(), rules, gates, AtlasEffects.NONE, state);
            var reference = new AtlasGenerator(state.seed(), rules, gates, AtlasEffects.NONE, state);
            var lanes = (Map<?, ?>) field(target, "laneCache");
            var masks = (Map<?, ?>) field(field(target, "terrain"), "blocks");
            var stale = AtlasWarmup.offer(target, state);
            state.recordReveal(reference, Set.of(AtlasCell.ORIGIN));
            assertTrue(state.recordedSites() > 0);
            if (jobs.active()) {
                assertNotNull(stale);
                jobs.until(stale::isDone);
                assertTrue(lanes.isEmpty() && masks.isEmpty());
                var job = AtlasWarmup.offer(target, state);
                assertNotNull(job);
                jobs.until(job::isDone);
                assertFalse(lanes.isEmpty());
                assertFalse(masks.isEmpty());
            } else {
                assertNull(stale);
                assertTrue(lanes.isEmpty() && masks.isEmpty());
            }
            for (AtlasCell cell : AtlasCell.ORIGIN.around(5)) {
                assertEquals(reference.lanes(cell), target.lanes(cell));
                for (int x = 0; x < 4; x++) {
                    for (int y = 0; y < 4; y++) {
                        float u = cell.gridX() + x / 4f;
                        float v = cell.gridY() + y / 4f;
                        assertEquals(reference.cloudAt(u, v), target.cloudAt(u, v));
                    }
                }
            }
        }
    }
}
