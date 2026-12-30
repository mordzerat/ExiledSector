package exiledsector.ui.slipstream;

import exiledsector.compat.XCoreJobsCompat;
import exiledsector.testkit.TestGame;
import exiledsector.testkit.TestXCore;
import exiledsector.ui.TreeViewport;
import org.junit.jupiter.api.Test;

import java.util.Random;

import static exiledsector.testkit.TestXCore.field;
import static org.junit.jupiter.api.Assertions.*;

class XCoreSlipstreamTest {

    /*
     * @sps slipstream-jobs.corridor-parity
     * @what Compare corridor geometry and subsequent sky randomness against a synchronous route using the same seed.
     * @params none
     * @sideEffects Opens a simulated campaign, captures obstacles, advances skies and may dispatch, saturate and reset the xCORE queue.
     * @throws Exception - The campaign fixture, worker pump or private state inspection fails.
     * @throws AssertionError - Routing, callback timing, retry behavior or random draws differ from the expected path.
     */
    @Test
    void corridorPlanningPreservesTheSeededRouteAndSkyRandomness() throws Exception {
        int rounds = Integer.getInteger("xcore.test.rounds", 2);
        assertTrue(rounds > 0);
        Thread owner = Thread.currentThread();
        var viewport = new TreeViewport(450f, 400f, 1f, 0f, 0f, 900f, 800f);
        var pace = new SlipstreamSky.Pace(0f, 0f, 20f, 40f, 7f);
        var routes = new CorridorRoutes(0.12f, 40f, 120f, grid -> {
            assertSame(owner, Thread.currentThread(), "obstacles must be captured on the game thread");
            grid.blockCircle(320f, 250f, 40f);
        });
        try (TestGame game = TestGame.openInCampaign(); TestXCore jobs = new TestXCore(game)) {
            boolean privateSeed = XCoreJobsCompat.available();
            SlipstreamRoutes direct = (view, rng) -> routes.plan(view, privateSeed ? new Random(rng.nextLong()) : rng);
            for (int round = 0; round < rounds; round++) {
                String label = "route " + round;
                Random reference = new Random(round);
                Random observed = new Random(round);
                var control = new SlipstreamSky(direct, pace, reference);
                control.render(viewport, 0f);
                control.advance(0f);

                // Occupy the eight per-mod slots before dispatch so this route must run locally.
                SlipstreamSky queued = null;
                if (jobs.active() && round == 1) {
                    for (int i = 0; i < 8; i++) {
                        queued = new SlipstreamSky(routes, pace, new Random(i));
                        queued.render(viewport, 0f);
                        queued.advance(0f);
                        assertNotNull(field(queued, "pending"), "queue slot " + i);
                    }
                }
                var sky = new SlipstreamSky(routes, pace, observed);
                sky.render(viewport, 0f);
                sky.advance(0f);
                Object pending = field(sky, "pending");
                assertEquals(jobs.active() && queued == null, pending != null, label);
                if (pending != null) {
                    var ticket = (XCoreJobsCompat.Job) field(pending, "job");
                    jobs.until(ticket::isDone);
                    assertNotNull(field(pending, "result"), label);
                    assertNull(field(sky, "event"), "callback must leave installation to the sky");
                    sky.advance(0f);
                }
                var expected = ((Slipstream) field(field(control, "event"), "stream")).route();
                var actual = ((Slipstream) field(field(sky, "event"), "stream")).route();
                assertEquals(expected.width(), actual.width(), label);
                assertEquals(expected.length(), actual.length(), label);
                for (float d : (float[]) field(expected, "distanceAtPoint")) {
                    assertEquals(expected.pointAt(d).x, actual.pointAt(d).x, label);
                    assertEquals(expected.pointAt(d).y, actual.pointAt(d).y, label);
                }
                assertEquals(reference.nextLong(), observed.nextLong(), label);
                if (queued != null) {
                    jobs.reload();
                    queued.advance(0f);
                    assertNull(field(queued, "pending"));
                    assertNull(field(queued, "event"));
                    float retry = (float) field(queued, "untilNext");
                    assertTrue(retry >= SlipstreamSky.MIN_RETRY_SECONDS && retry <= SlipstreamSky.MAX_RETRY_SECONDS);
                }
            }
        }
    }
}
