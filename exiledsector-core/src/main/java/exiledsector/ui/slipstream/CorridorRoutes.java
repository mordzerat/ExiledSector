package exiledsector.ui.slipstream;

import java.util.Random;
import java.util.function.Supplier;

public final class CorridorRoutes implements SlipstreamRoutes {

    @FunctionalInterface
    public interface Obstacles {
        void block(CorridorGrid grid);
    }

    private final float widthViewShare;
    private final float minWidth;
    private final float maxWidth;
    private final Obstacles obstacles;

    public CorridorRoutes(float widthViewShare, float minWidth, float maxWidth, Obstacles obstacles) {
        this.widthViewShare = widthViewShare;
        this.minWidth = minWidth;
        this.maxWidth = maxWidth;
        this.obstacles = obstacles;
    }

    public float widthFor(ViewWindow view) {
        return Math.max(minWidth, Math.min(maxWidth, view.shortSide() * widthViewShare));
    }

    /*
     * @sps corridor-routes.plan
     * @what Find a slipstream across the current view immediately.
     * @params view - Visible world bounds.
     * @params random - Source of candidate crossings and headings.
     * @pre Run where the obstacle provider can read its scene.
     * @sideEffects Reads scene obstacles and consumes random draws.
     * @returns A clear route or null if all attempts fail.
     */
    @Override
    public SlipstreamRoute plan(ViewWindow view, Random random) {
        return prepare(view, random).get();
    }

    /*
     * @sps corridor-routes.prepare
     * @what Capture scene obstacles before searching so the calculation needs no canvas or tree references.
     * @params view - Immutable world bounds of the proposed crossing.
     * @params random - Generator reserved for this search until it finishes.
     * @pre Run on the game thread. The obstacle provider must finish populating the grid before returning.
     * @sideEffects Reads the scene through the obstacle provider. Evaluating the supplier consumes random draws.
     * @returns A single-use search yielding a clear route or null when no candidate qualifies.
     */
    Supplier<SlipstreamRoute> prepare(ViewWindow view, Random random) {
        float width = widthFor(view);
        CorridorGrid grid = CorridorGrid.covering(view, width);
        obstacles.block(grid);
        return () -> CorridorSearch.route(grid, view, width, random);
    }
}
