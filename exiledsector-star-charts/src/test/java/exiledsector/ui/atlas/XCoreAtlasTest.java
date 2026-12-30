package exiledsector.ui.atlas;

import exiledsector.charts.atlas.AtlasAmbience;
import exiledsector.charts.atlas.AtlasCell;
import exiledsector.charts.atlas.AtlasDecoration;
import exiledsector.charts.atlas.AtlasGenerator;
import exiledsector.compat.XCoreJobsCompat;
import exiledsector.testkit.TestGame;
import exiledsector.testkit.TestXCore;
import org.junit.jupiter.api.Test;

import java.awt.Color;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;

import static exiledsector.testkit.TestXCore.field;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class XCoreAtlasTest {

    private static final long SEED = 0xa71a5L;

    /*
     * @sps atlas-jobs.scenery
     * @what Compare prefetched scenery with direct sampling and placement, including the no-worker paths.
     * @params none
     * @sideEffects Opens a simulated campaign, submits scenery work when available and pumps callbacks.
     * @throws Exception - Campaign setup, plugin access, inspection or waiting for completion fails.
     * @throws AssertionError - A scenery calculation, dispatch or cache check fails.
     */
    @Test
    void sceneryPrefetchMatchesDirectSamplingAndPlacement() throws Exception {
        try (TestGame game = TestGame.openInCampaign(); TestXCore jobs = new TestXCore(game)) {
            checkAbyss(jobs);
            checkDecorations(jobs);
        }
    }

    /*
     * @sps atlas-jobs.abyss
     * @what Check a signed half-cell grid against the original nine world-space samples per vertex.
     * @params jobs - Campaign fixture controlling worker delivery.
     * @sideEffects Attaches a shade layer, pumps pending work and queries its sample cache.
     * @throws ReflectiveOperationException - Grid or job state is inaccessible.
     * @throws InterruptedException - Waiting for the worker is interrupted.
     * @throws AssertionError - A sample differs or the active worker's grid is missing or bypassed.
     */
    private static void checkAbyss(TestXCore jobs) throws ReflectiveOperationException, InterruptedException {
        var cells = Set.of(new AtlasCell(-2, 1), new AtlasCell(-1, 1), AtlasCell.ORIGIN, new AtlasCell(1, -1));
        var packed = new HashSet<Long>();
        cells.forEach(cell -> packed.add(cell.pack()));
        var shade = new AtlasAbyssShade();
        shade.attach(packed);
        if (jobs.active()) {
            Object grid = field(shade, "grid");
            var job = (XCoreJobsCompat.Job) field(grid, "job");
            jobs.until(job::isDone);
            assertNotNull(field(grid, "ready"), "worker must deliver the sparse grid");
        }
        float step = AtlasMapCanvas.CELL_PIXELS / 2f;
        for (int x = -7; x <= 5; x++) {
            for (int y = -5; y <= 5; y++) {
                int dark = 0;
                for (int dx = -1; dx <= 1; dx++) {
                    for (int dy = -1; dy <= 1; dy++) {
                        if (cells.contains(AtlasScenery.cellAt(x * step + dx * step, y * step + dy * step))) dark++;
                    }
                }
                assertEquals(dark / 9f, shade.shade(x, y), "abyss shade at " + x + "," + y);
            }
        }
        if (jobs.active()) assertEquals(Map.of(), field(shade, "shades"), "direct sampling bypassed the grid");
    }

    /*
     * @sps atlas-jobs.decorations
     * @what Compare each seeded piece, including secondary scatter and system clearance, with direct placement.
     * @params jobs - Campaign fixture controlling worker delivery.
     * @sideEffects Configures a mock canvas, populates separate placement caches and pumps the active job.
     * @throws ReflectiveOperationException - Placement or job state is inaccessible.
     * @throws InterruptedException - Waiting for the worker is interrupted.
     * @throws AssertionError - Placement differs, the worker touches live state or a required result is missing.
     */
    private static void checkDecorations(TestXCore jobs) throws ReflectiveOperationException, InterruptedException {
        var cell = new AtlasCell(-2, 1);
        var known = Set.of(cell.pack());
        var ambience = new AtlasAmbience(0f, null, Map.of("rock", 1f), 5.5f);
        var rock = new AtlasDecoration("rock", List.of("one", "two"), "", 2, 2, 0.2f, 0.3f, 2, 0.1f,
                1f, 0.02f, null, null, 1f, 0f, 0f, List.of("dust"));
        var dust = new AtlasDecoration("dust", List.of("cloud"), "", 1, 1, 0.1f, 0.2f, 3, 0.2f,
                0f, 0f, null, null, 0.5f, 0f, 0f, List.of());
        var canvas = mock(AtlasMapCanvas.class);
        var generator = mock(AtlasGenerator.class);
        var scenery = mock(AtlasScenery.class);
        when(canvas.generator()).thenReturn(generator);
        when(generator.seed()).thenReturn(SEED);
        when(canvas.scenery()).thenReturn(scenery);
        when(scenery.ambience(cell)).thenReturn(ambience);
        when(scenery.depth()).thenReturn(new AtlasDepth(SEED));
        when(scenery.decoration("rock")).thenReturn(rock);
        when(scenery.decoration("dust")).thenReturn(dust);
        for (var near : cell.around(1)) {
            when(canvas.displayX(near)).thenReturn(near.gridX() * AtlasMapCanvas.CELL_PIXELS);
            when(canvas.displayY(near)).thenReturn(near.gridY() * AtlasMapCanvas.CELL_PIXELS);
            when(canvas.systemSize(near)).thenReturn(near.equals(cell) ? 1.25f : 1f);
        }
        var direct = new AtlasDecorations();
        direct.attach(canvas, known);
        var expected = direct.piecesIn(cell);
        assertTrue(expected.stream().anyMatch(piece -> piece.decoration().equals(dust)), "secondary scatter");

        var layer = new AtlasDecorations();
        layer.attach(canvas, known);
        layer.prefetch(Map.of(cell.pack(), ambience));
        if (jobs.active()) {
            Object pending = field(layer, "pending");
            var job = (XCoreJobsCompat.Job) field(pending, "job");
            clearInvocations(canvas, generator, scenery);
            jobs.until(job::isDone);
            var placed = Map.of(cell.pack(), expected);
            assertEquals(placed, field(pending, "result"), "worker placement");
            layer.advance(0f);
            assertEquals(placed, field(layer, "pieces"), "installed before any render demand");
            verifyNoInteractions(canvas, generator, scenery);
        }
        assertEquals(expected, layer.piecesIn(cell), "visible pieces");
    }

    /*
     * @sps atlas-jobs.reattach
     * @what Compare each replacement overlay, including every loop vertex, with a synchronous build from the same Atlas cells.
     * @params none
     * @sideEffects Opens a simulated campaign, pumps frames and, when xCORE is active, submits and cancels real jobs and simulates a reload.
     * @throws Exception - The test campaign, job pump or inspection of private overlay state fails.
     * @throws AssertionError - Geometry, thread ownership, cancellation or fallback differs from the expected behavior.
     */
    @Test
    void onlyTheLatestAttachmentInstallsItsOriginalGeometry() throws Exception {
        int rounds = Integer.getInteger("xcore.test.rounds", 2);
        assertTrue(rounds > 0, "xcore.test.rounds must be positive");
        Thread owner = Thread.currentThread();
        try (TestGame game = TestGame.openInCampaign(); TestXCore jobs = new TestXCore(game)) {
            Function<String, Color> colours = id -> {
                assertSame(owner, Thread.currentThread(), "colour lookup");
                return Color.WHITE;
            };
            AtlasTerritoryBorders borders = new AtlasTerritoryBorders(SEED, colours, Function.identity());
            for (int round = 0; round < rounds; round++) {
                AtlasCell centre = new AtlasCell(round % 17 - 8, round / 17 - 7);
                var groups = new HashMap<Long, String>();
                for (AtlasCell cell : centre.around(4)) groups.put(cell.pack(), "rim");
                for (AtlasCell cell : centre.around(1)) groups.put(cell.pack(), "core");
                groups.remove(new AtlasCell(centre.gridX() + 3, centre.gridY()).pack());
                AtlasCell corner = new AtlasCell(centre.gridX() + 4, centre.gridY() + 4);
                AtlasCell tip = new AtlasCell(centre.gridX() + 5, centre.gridY() + 5);
                groups.put(tip.pack(), "rim");
                var joins = new HashMap<Long, String>();
                joins.put(AtlasTerritoryBorders.cornerBetween(corner, tip), "rim");
                var systems = new HashSet<>(Set.of(centre, corner));
                Function<AtlasCell, String> groupAt = cell -> {
                    assertSame(owner, Thread.currentThread(), "group lookup");
                    return groups.get(cell.pack());
                };
                Predicate<AtlasCell> hasSystem = cell -> {
                    assertSame(owner, Thread.currentThread(), "system lookup");
                    return systems.contains(cell);
                };
                var expected = AtlasTerritoryBorders.build(SEED, groups.keySet(), groupAt, hasSystem, joins);
                assertEquals(2, expected.size(), "rim and core");
                assertTrue(expected.stream().anyMatch(region -> region.loops().size() == 2), "rim encloses the core");

                if (jobs.active() && round == 0) {
                    // Fill the eight per-mod slots with overlays before the scheduler can dispatch work.
                    var queued = new ArrayList<AtlasTerritoryBorders>();
                    for (int i = 0; i < 8; i++) {
                        var overlay = new AtlasTerritoryBorders(SEED, colours, Function.identity());
                        overlay.attach(groups.keySet(), groupAt, hasSystem, joins);
                        assertNotNull(field(overlay, "pending"), "queue slot " + i);
                        queued.add(overlay);
                    }
                    borders.attach(groups.keySet(), groupAt, hasSystem, joins);
                    assertEquals(expected, field(borders, "regions"), "full queue must install immediately");
                    // The UI may advance without a single campaign frame or any worker dispatch.
                    var stalled = queued.remove(0);
                    var ticket = (XCoreJobsCompat.Job) field(field(stalled, "pending"), "job");
                    for (int i = 0; i < 30; i++) stalled.advance(0f);
                    assertTrue(ticket.isCancelled(), "stalled overlay must release its queue slot");
                    assertEquals(expected, field(stalled, "regions"), "stalled overlay must rebuild locally");
                    jobs.reload();
                    for (var overlay : queued) {
                        var cancelled = (XCoreJobsCompat.Job) field(field(overlay, "pending"), "job");
                        assertTrue(cancelled.isCancelled(), "reload must invalidate the request");
                        overlay.advance(0f);
                        assertEquals(expected, field(overlay, "regions"), "reload must rebuild from the snapshot");
                    }
                }

                borders.attach(Set.of(centre.pack()), cell -> "old", cell -> true);
                Object previous = field(borders, "pending");
                jobs.frame();
                borders.attach(groups.keySet(), groupAt, hasSystem, joins);
                groups.clear();
                systems.clear();
                joins.clear();
                if (jobs.active()) {
                    assertTrue(((XCoreJobsCompat.Job) field(previous, "job")).isCancelled(), "superseded request");
                    Object pending = field(borders, "pending");
                    var current = (XCoreJobsCompat.Job) field(pending, "job");
                    jobs.until(current::isDone);
                    assertNull(field(pending, "failure"), "worker failed");
                    assertNotNull(field(pending, "result"), "worker must supply geometry before advance");
                    assertEquals(List.of(), field(borders, "regions"), "callback installed a region early");
                } else {
                    assertEquals(expected, field(borders, "regions"), "synchronous attachment");
                }
                borders.advance(0f);
                assertEquals(expected, field(borders, "regions"), "replacement centred at " + centre);
            }
        }
    }
}
