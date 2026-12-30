package exiledsector.ui.atlas;

import exiledsector.charts.atlas.AtlasCell;
import exiledsector.compat.XCoreJobsCompat;
import exiledsector.ui.decoration.DepthLens;
import exiledsector.ui.util.GlScope;
import org.apache.log4j.Logger;
import org.lwjgl.opengl.GL11;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

final class AtlasAbyssShade {

    static final float TILE_CELLS = 0.5f;
    static final float SAMPLE_REACH_CELLS = 0.5f;
    static final int MOST_TILES_ACROSS = 96;
    static final int CACHE_LIMIT = 1 << 16;

    private static final Logger LOG = Logger.getLogger(AtlasAbyssShade.class);
    // Keep the centre and both half-cell offsets within the exact integer range of a float.
    private static final int EXACT_GRID = (int) ((1 << 24) / (TILE_CELLS * AtlasMapCanvas.CELL_PIXELS)) - 1;
    private static final int[] WEIGHTS = {1, 2, 2, 1};

    private static final class Grid {
        private XCoreJobsCompat.Job job;
        private Map<Long, Float> ready;
    }

    private final Map<Long, Float> shades = new HashMap<>();
    private final Map<Long, Float> depths = new HashMap<>();
    private final float[] placed = new float[3];
    private Set<Long> abyssal = Set.of();
    private Grid grid;

    /*
     * @sps atlas-abyss.attach
     * @what Use the current view's abyss cells for immediate sampling and offer xCORE a sparse grid calculation.
     * @params abyssCells - Detached set of packed known cells with abyss ambience.
     * @pre Call on the game thread and never mutate the supplied set after handing it over.
     * @sideEffects Cancels old work, retains the set, clears caches and may queue a job. Failures are logged.
     */
    void attach(Set<Long> abyssCells) {
        cancelPending();
        abyssal = abyssCells;
        shades.clear();
        depths.clear();
        if (abyssCells.isEmpty()) return;
        Grid request = new Grid();
        request.job = XCoreJobsCompat.trySubmit(() -> buildGrid(abyssCells), result -> request.ready = result,
                error -> LOG.warn("Could not precompute Atlas abyss shading, using direct sampling", error)).orElse(null);
        if (request.job != null) grid = request;
    }

    /*
     * @sps atlas-abyss.cancel
     * @what Detach the current grid so a late callback cannot change this view.
     * @params none
     * @pre Call on the game thread.
     * @sideEffects Requests cancellation and drops the grid, keeping direct sampling available during fade-out.
     */
    void cancelPending() {
        if (grid == null) return;
        grid.job.cancel();
        grid = null;
    }

    /*
     * @sps atlas-abyss.build-grid
     * @what Accumulate each abyss cell's contribution to the half-cell sampling grid.
     * @params abyssCells - Stable set of packed abyss coordinates.
     * @invariants A cell c receives rounded half-steps 2c-1 and 2c on either side of the origin.
     * @sideEffects none
     * @returns Nonzero shade fractions keyed by packed grid position within the exact sampling range.
     */
    private static Map<Long, Float> buildGrid(Set<Long> abyssCells) {
        Map<Long, Float> counts = new HashMap<>();
        for (long packed : abyssCells) {
            AtlasCell cell = AtlasCell.unpack(packed);
            long left = 2L * cell.gridX() - 2;
            long bottom = 2L * cell.gridY() - 2;
            // Three consecutive half-steps per axis hit this cell 1, 2, 2 and 1 times respectively.
            for (int dx = 0; dx < WEIGHTS.length; dx++) {
                if (Math.abs(left + dx) > EXACT_GRID) continue;
                for (int dy = 0; dy < WEIGHTS.length; dy++) {
                    if (Math.abs(bottom + dy) > EXACT_GRID) continue;
                    long key = ((left + dx) << 32) ^ ((bottom + dy) & 0xffffffffL);
                    counts.merge(key, (float) (WEIGHTS[dx] * WEIGHTS[dy]), Float::sum);
                }
            }
        }
        counts.replaceAll((key, count) -> count / 9f);
        return counts;
    }

    /*
     * @sps atlas-abyss.render
     * @what Draw shaded quads in the visible part of an Atlas containing abyss cells.
     * @params lens - Projection for the current view.
     * @params alphaMult - Opacity multiplier, with nonpositive values skipping the pass.
     * @pre Run on the rendering thread with a valid OpenGL context.
     * @sideEffects Maintains bounded sample and depth caches, updates projection scratch space and draws through OpenGL.
     */
    void render(DepthLens lens, float alphaMult) {
        if (abyssal.isEmpty() || alphaMult <= 0f) {
            return;
        }
        float tile = TILE_CELLS * AtlasMapCanvas.CELL_PIXELS;
        int firstX = (int) Math.floor(lens.worldMinX(DepthLens.FARTHEST) / tile);
        int lastX = (int) Math.ceil(lens.worldMaxX(DepthLens.FARTHEST) / tile);
        int firstY = (int) Math.floor(lens.worldMinY(DepthLens.FARTHEST) / tile);
        int lastY = (int) Math.ceil(lens.worldMaxY(DepthLens.FARTHEST) / tile);
        int stride = Math.max(1, (int) Math.ceil(Math.max(lastX - firstX, lastY - firstY) / (float) MOST_TILES_ACROSS));
        firstX = Math.floorDiv(firstX, stride) * stride;
        firstY = Math.floorDiv(firstY, stride) * stride;
        if (shades.size() > CACHE_LIMIT) {
            shades.clear();
        }
        if (depths.size() > CACHE_LIMIT) {
            depths.clear();
        }
        boolean began = false;
        try (GlScope scope = GlScope.flat()) {
            for (int gridX = firstX; gridX < lastX; gridX += stride) {
                for (int gridY = firstY; gridY < lastY; gridY += stride) {
                    float bottomLeft = shade(gridX, gridY);
                    float bottomRight = shade(gridX + stride, gridY);
                    float topRight = shade(gridX + stride, gridY + stride);
                    float topLeft = shade(gridX, gridY + stride);
                    if (bottomLeft + bottomRight + topRight + topLeft <= 0f) {
                        continue;
                    }
                    if (!began) {
                        GL11.glBegin(GL11.GL_QUADS);
                        began = true;
                    }
                    vertex(lens, gridX, gridY, tile, bottomLeft * alphaMult);
                    vertex(lens, gridX + stride, gridY, tile, bottomRight * alphaMult);
                    vertex(lens, gridX + stride, gridY + stride, tile, topRight * alphaMult);
                    vertex(lens, gridX, gridY + stride, tile, topLeft * alphaMult);
                }
            }
            if (began) {
                GL11.glEnd();
            }
        }
    }

    /*
     * @sps atlas-abyss.shade
     * @what Look up a prepared shade or sample directly while unavailable or beyond exact half-cell precision.
     * @params gridX - Horizontal half-cell index.
     * @params gridY - Vertical half-cell index.
     * @sideEffects Caches direct samples.
     * @returns Fraction of the nine samples that land in known abyss cells.
     */
    float shade(int gridX, int gridY) {
        long key = ((long) gridX << 32) ^ (gridY & 0xffffffffL);
        if (grid != null && grid.ready != null && Math.abs((long) gridX) <= EXACT_GRID && Math.abs((long) gridY) <= EXACT_GRID) {
            Float value = grid.ready.get(key);
            return value == null ? 0f : value;
        }
        return shades.computeIfAbsent(key, ignored -> sample(gridX, gridY));
    }

    /*
     * @sps atlas-abyss.sample
     * @what Sample the original three-by-three world-space stencil against the detached abyss set.
     * @params gridX - Horizontal half-cell index.
     * @params gridY - Vertical half-cell index.
     * @sideEffects none
     * @returns Number of known abyss hits divided by nine, counting repeated cells.
     */
    private float sample(int gridX, int gridY) {
        float worldX = gridX * TILE_CELLS * AtlasMapCanvas.CELL_PIXELS;
        float worldY = gridY * TILE_CELLS * AtlasMapCanvas.CELL_PIXELS;
        float reach = SAMPLE_REACH_CELLS * AtlasMapCanvas.CELL_PIXELS;
        int dark = 0;
        for (int dx = -1; dx <= 1; dx++) {
            for (int dy = -1; dy <= 1; dy++) {
                dark += abyssal.contains(AtlasScenery.cellAt(worldX + dx * reach, worldY + dy * reach).pack()) ? 1 : 0;
            }
        }
        return dark / 9f;
    }

    private void vertex(DepthLens lens, int gridX, int gridY, float tile, float alpha) {
        float worldX = gridX * tile;
        float worldY = gridY * tile;
        long key = ((long) gridX << 32) ^ (gridY & 0xffffffffL);
        Float depth = depths.get(key);
        if (depth == null) {
            depth = lens.depthAt(worldX, worldY);
            depths.put(key, depth);
        }
        lens.place(worldX, worldY, depth, placed);
        GL11.glColor4f(0f, 0f, 0f, alpha);
        GL11.glVertex2f(placed[DepthLens.X], placed[DepthLens.Y]);
    }
}
