package exiledsector.ui.slipstream;

import exiledsector.Seeds;
import exiledsector.compat.XCoreJobsCompat;
import exiledsector.ui.TreeViewport;
import org.apache.log4j.Logger;

import java.util.Random;

public final class SlipstreamSky {

    public record Pace(float minFirstSeconds, float maxFirstSeconds, float minRestSeconds, float maxRestSeconds, float viewCrossingSeconds) {
        public static final float BRISK_VIEW_CROSSING_SECONDS = 7f;
        public static final Pace RARE = new Pace(30f, 90f, 120f, 300f, BRISK_VIEW_CROSSING_SECONDS);
        public static final Pace OCCASIONAL = new Pace(15f, 45f, 60f, 150f, BRISK_VIEW_CROSSING_SECONDS);

        public Pace crossingViewIn(float seconds) {
            return new Pace(minFirstSeconds, maxFirstSeconds, minRestSeconds, maxRestSeconds, seconds);
        }
    }

    static final float MIN_RETRY_SECONDS = 8f;
    static final float MAX_RETRY_SECONDS = 15f;
    static final float LEAD_IN_WIDTHS = 6f;
    private static final Logger LOG = Logger.getLogger(SlipstreamSky.class);

    private static final class Pending {
        private static final int MAX_FRAMES = 30;
        private ViewWindow view;
        private XCoreJobsCompat.Job job;
        private SlipstreamRoute result;
        private int frames;

        /*
         * @sps slipstream-sky.matches
         * @what Tolerate gentle panning and rounding in projected dimensions while rejecting obsolete crossings.
         * @params current - Latest visible world bounds, or null when the view is unavailable.
         * @sideEffects none
         * @returns True for a shift within a tenth of the short side and at most 0.1% change in either dimension.
         */
        private boolean matches(ViewWindow current) {
            float margin = view.shortSide() * 0.1f;
            return current != null && Math.abs(current.width() - view.width()) <= view.width() * 0.001f
                    && Math.abs(current.height() - view.height()) <= view.height() * 0.001f
                    && Math.abs(current.minX() - view.minX()) <= margin && Math.abs(current.minY() - view.minY()) <= margin;
        }
    }

    private final SlipstreamRoutes routes;
    private final SlipstreamShade shade;
    private final Pace pace;
    private final Random random;
    private final SlipstreamPainter painter = new SlipstreamPainter();
    private SlipstreamEvent event;
    private Pending pending;
    private ViewWindow lastView;
    private float untilNext;

    public SlipstreamSky(SlipstreamRoutes routes, Pace pace, Random random) {
        this(routes, SlipstreamShade.NONE, pace, random);
    }

    public SlipstreamSky(SlipstreamRoutes routes, SlipstreamShade shade, Pace pace, Random random) {
        this.routes = routes;
        this.shade = shade;
        this.pace = pace;
        this.random = random;
        untilNext = Seeds.between(random, pace.minFirstSeconds(), pace.maxFirstSeconds());
    }

    /*
     * @sps slipstream-sky.advance
     * @what Advance the current effect, collect a pending crossing or plan the next one when its timer expires.
     * @params amount - Elapsed seconds for the effect or delay timer.
     * @pre Run on the game thread.
     * @sideEffects Updates the event and timer, samples obstacles and randomness, and may submit or cancel a job. Worker failures are logged on delivery.
     * @invariants Each sky tracks at most one search or event. A stale or unfinished search is abandoned within 30 further updates.
     */
    public void advance(float amount) {
        if (pending != null) {
            boolean current = pending.matches(lastView);
            if (!pending.job.isDone()) {
                if (current && ++pending.frames < Pending.MAX_FRAMES) {
                    return;
                }
                pending.job.cancel();
            }
            SlipstreamRoute route = current ? pending.result : null;
            pending = null;
            startOrRetry(route);
            return;
        }
        if (event != null) {
            event.advance(amount);
            if (event.isOver()) {
                event = null;
                untilNext = Seeds.between(random, pace.minRestSeconds(), pace.maxRestSeconds());
            }
            return;
        }
        untilNext -= amount;
        if (untilNext > 0f) {
            return;
        }
        if (lastView == null || !(routes instanceof CorridorRoutes corridors) || !XCoreJobsCompat.available()) {
            startOrRetry(lastView == null ? null : routes.plan(lastView, random));
            return;
        }
        // The same detached search runs locally on refusal, without drawing a second seed.
        var search = corridors.prepare(lastView, new Random(random.nextLong()));
        Pending request = new Pending();
        request.view = lastView;
        request.job = XCoreJobsCompat.trySubmit(search::get, route -> request.result = route,
                error -> LOG.warn("Slipstream route search failed in xCORE", error)).orElse(null);
        if (request.job == null) {
            startOrRetry(search.get());
        } else {
            pending = request;
        }
    }

    /*
     * @sps slipstream-sky.start-or-retry
     * @what Start the crossing in the latest view or defer another search.
     * @params route - A crossing valid for the current view, or null for a missed or abandoned crossing.
     * @pre Run on the game thread with a current view for a non-null route.
     * @sideEffects Consumes cosmetic randomness and sets the next retry delay or creates the visual event.
     */
    private void startOrRetry(SlipstreamRoute route) {
        if (route == null) {
            untilNext = Seeds.between(random, MIN_RETRY_SECONDS, MAX_RETRY_SECONDS);
            return;
        }
        float startDistance = route.firstDistanceInside(lastView.expanded(route.width() * LEAD_IN_WIDTHS));
        event = new SlipstreamEvent(route, Math.max(lastView.width(), lastView.height()) / pace.viewCrossingSeconds(), startDistance, shade, random);
    }

    public void render(TreeViewport viewport, float alphaMult) {
        render(SlipstreamProjection.flat(viewport), alphaMult);
    }

    public void render(SlipstreamProjection projection, float alphaMult) {
        lastView = ViewWindow.of(projection.view());
        paint(projection, alphaMult);
    }

    public void renderFromAfar(TreeViewport viewport, float alphaMult) {
        paint(SlipstreamProjection.flat(viewport), alphaMult);
    }

    private void paint(SlipstreamProjection projection, float alphaMult) {
        if (event != null) {
            event.render(painter, projection, alphaMult);
        }
    }
}
