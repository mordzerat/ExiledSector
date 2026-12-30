package exiledsector.ui.atlas;

import exiledsector.i18n.I18n;
import exiledsector.skills.skilleffect.render.Fade;
import exiledsector.charts.atlas.AtlasCell;
import exiledsector.charts.atlas.AtlasNoise;
import exiledsector.compat.XCoreJobsCompat;
import exiledsector.ui.TreeViewport;
import exiledsector.ui.UiFonts;
import exiledsector.ui.decoration.DepthLens;
import exiledsector.ui.util.ColorUtil;
import exiledsector.ui.util.GLDraw;
import exiledsector.ui.util.GlScope;
import exiledsector.ui.util.TextFont;
import exiledsector.ui.util.TextLabel;
import org.apache.log4j.Logger;
import org.lazywizard.lazylib.ui.LazyFont;
import org.lwjgl.opengl.GL11;

import java.awt.Color;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

final class AtlasTerritoryBorders {

    private static final Logger LOG = Logger.getLogger(AtlasTerritoryBorders.class);
    static final float INSET_CELLS = 0.02f;
    static final float BAND_CELLS = 0.3f;
    static final float BAND_RADIUS_SHARE = 0.8f;
    static final float BAND_SLOPE = 0.6f;
    static final float UNFOLD_SHRINK = 0.6f;
    static final int MAX_UNFOLD_PASSES = 30;
    static final int CHAIKIN_PASSES = 3;
    static final float ROUGH_CELLS = 0.22f;
    static final float ROUGH_SPACING_CELLS = 1.1f;
    static final float ROUGH_OCTAVE_SHARE = 0.5f;
    static final float SYSTEM_CLEARANCE_CELLS = 0.24f;
    private static final long ROUGH_X_SALT = 0x524f554758L;
    private static final long ROUGH_Y_SALT = 0x524f554759L;
    private static final long ROUGH_OCTAVE_SALT = 0x4f4354L;
    static final int MIN_LABEL_CELLS = 6;
    static final float BAND_ALPHA = 0.22f;
    static final float OUTLINE_ALPHA = 0.8f;
    static final float OUTLINE_WIDTH = 2f;
    static final float OUTLINE_WHITENESS = 0.3f;
    static final float LABEL_ALPHA = 0.55f;
    static final TextFont LABEL_FONT = UiFonts.MAP_LABEL;
    static final float LABEL_ROOM_SHARE = 1.2f;
    static final float FADE_SECONDS = 0.25f;
    private static final int[][] SIDES = {{0, -1}, {1, 0}, {0, 1}, {-1, 0}};
    private static final int[][] DIAGONALS = {{1, 1}, {1, -1}, {-1, 1}, {-1, -1}};

    record Loop(float[] outline, float[] inner, float minX, float minY, float maxX, float maxY) {

        @Override
        public boolean equals(Object other) {
            return other instanceof Loop loop && Arrays.equals(outline, loop.outline) && Arrays.equals(inner, loop.inner)
                    && Float.compare(minX, loop.minX) == 0 && Float.compare(minY, loop.minY) == 0
                    && Float.compare(maxX, loop.maxX) == 0 && Float.compare(maxY, loop.maxY) == 0;
        }

        @Override
        public int hashCode() {
            return Objects.hash(Arrays.hashCode(outline), Arrays.hashCode(inner), minX, minY, maxX, maxY);
        }

        @Override
        public String toString() {
            return "Loop[outline=" + Arrays.toString(outline) + ", inner=" + Arrays.toString(inner) + ", minX=" + minX + ", minY=" + minY
                    + ", maxX=" + maxX + ", maxY=" + maxY + "]";
        }
    }

    record Region(String groupId, List<Loop> loops, float labelX, float labelY, int cells, float minX, float minY, float maxX, float maxY) {
    }

    private record Edge(int fromX, int fromY, int toX, int toY) {
    }

    private record LoopDepths(float[] outline, float[] inner) {
    }

    // Callbacks fill this request only. They never retain the canvas or touch a closed overlay.
    private static final class Pending {
        private int frames;
        // An open Atlas can receive UI frames while campaign scripts are suspended.
        private static final int MAX_FRAMES = 30;
        private XCoreJobsCompat.Job job;
        private Supplier<List<Region>> retry;
        private List<Region> result;
        private Throwable failure;
    }

    private Pending pending;
    private final long seed;
    private final Function<String, Color> colours;
    private final Function<String, String> names;
    private final List<TextLabel> labels = new ArrayList<>();
    private List<Region> regions = List.of();
    private List<Color> tints = List.of();
    private List<Color> outlines = List.of();
    private final Map<Loop, LoopDepths> loopDepths = new IdentityHashMap<>();
    private final float[] placed = new float[3];
    private float[] outlineScreen = new float[0];
    private float[] innerScreen = new float[0];
    private boolean shown;
    private float level;

    AtlasTerritoryBorders(long seed, Function<String, Color> colours, Function<String, String> names) {
        this.seed = seed;
        this.colours = colours;
        this.names = names;
    }

    void attach(Set<Long> known, Function<AtlasCell, String> groupAt, Predicate<AtlasCell> hasSystem) {
        attach(known, groupAt, hasSystem, Map.of());
    }

    /*
     * @sps atlas-border.attach
     * @what Replace the overlay for the current canvas, deferring geometry when xCORE accepts it.
     * @params known - Packed cells included in this overlay.
     * @params groupAt - Live faction or biome lookup, returning null for ungrouped cells.
     * @params hasSystem - Whether a cell contains a system.
     * @params joinedCorners - Packed corners where a particular group connects diagonally.
     * @pre Run on the game thread with stable canvas data.
     * @sideEffects Cancels previous work, disposes labels, clears geometry and reads the canvas. May queue a job or install borders immediately.
     */
    void attach(Set<Long> known, Function<AtlasCell, String> groupAt, Predicate<AtlasCell> hasSystem, Map<Long, String> joinedCorners) {
        cancelPending();
        for (TextLabel label : labels) {
            if (label != null) {
                label.dispose();
            }
        }
        labels.clear();
        loopDepths.clear();
        regions = List.of();
        if (known.isEmpty() || !XCoreJobsCompat.available()) {
            install(build(seed, known, groupAt, hasSystem, joinedCorners));
            return;
        }
        Supplier<List<Region>> geometry = snapshot(seed, known, groupAt, hasSystem, joinedCorners);
        Pending request = new Pending();
        request.job = XCoreJobsCompat.trySubmit(geometry::get, result -> request.result = result, error -> request.failure = error).orElse(null);
        if (request.job == null) {
            install(geometry.get());
            return;
        }
        request.retry = geometry;
        pending = request;
    }

    /*
     * @sps atlas-border.cancel
     * @what Discard a superseded request without changing the visible overlay.
     * @params none
     * @pre Run on the game thread.
     * @sideEffects Requests cancellation and drops the handle even if completion already ran.
     */
    void cancelPending() {
        if (pending != null) {
            pending.job.cancel();
            pending = null;
        }
    }

    /*
     * @sps atlas-border.install
     * @what Prepare colours and empty label slots for newly computed regions.
     * @params built - Geometry for the current attachment in draw order.
     * @pre The game thread has cleared old labels and projection depths.
     * @sideEffects Replaces geometry and tint lists, queries live colours and adds one label slot per region.
     */
    private void install(List<Region> built) {
        regions = built;
        tints = regions.stream().map(this::colour).toList();
        outlines = tints.stream().map(tint -> ColorUtil.lighten(tint, OUTLINE_WHITENESS)).toList();
        for (int index = 0; index < regions.size(); index++) {
            labels.add(null);
        }
    }

    void show(boolean visible, boolean instantly) {
        shown = visible;
        if (instantly) {
            level = visible ? 1f : 0f;
        }
    }

    /*
     * @sps atlas-border.advance
     * @what Collect the current request, falling back after 30 UI frames, and step the overlay fade.
     * @params amount - Seconds to advance the fade.
     * @pre Run on the game thread.
     * @sideEffects Cancels stalled requests, installs geometry or rebuilds it from the snapshot, logs failures and updates opacity.
     */
    void advance(float amount) {
        if (pending != null && (pending.job.isDone() || ++pending.frames >= Pending.MAX_FRAMES)) {
            Pending finished = pending;
            if (!finished.job.isDone()) finished.job.cancel();
            pending = null;
            if (finished.failure != null) {
                LOG.warn("Atlas border calculation failed in xCORE, retrying on the game thread", finished.failure);
            }
            List<Region> built = finished.result;
            if (built == null) {
                try {
                    built = finished.retry.get();
                } catch (RuntimeException error) {
                    LOG.warn("Could not rebuild Atlas borders for this view", error);
                }
            }
            if (built != null) {
                install(built);
            }
        }
        level = Fade.step(level, shown, amount / FADE_SECONDS);
    }

    void render(DepthLens lens, float alphaMult) {
        float alpha = Fade.smooth(level) * alphaMult;
        if (alpha <= 0f || regions.isEmpty()) {
            return;
        }
        TreeViewport view = lens.view();
        List<Integer> onScreenIndexes = new ArrayList<>();
        for (int index = 0; index < regions.size(); index++) {
            Region region = regions.get(index);
            if (visible(view, region.minX(), region.minY(), region.maxX(), region.maxY())) {
                onScreenIndexes.add(index);
            }
        }
        if (onScreenIndexes.isEmpty()) {
            return;
        }
        try (GlScope scope = GlScope.flat()) {
            for (int index : onScreenIndexes) {
                for (Loop loop : regions.get(index).loops()) {
                    if (visible(view, loop.minX(), loop.minY(), loop.maxX(), loop.maxY())) {
                        project(lens, loop, true);
                        drawBand(loop.outline().length, tints.get(index), BAND_ALPHA * alpha);
                    }
                }
            }
            GL11.glEnable(GL11.GL_LINE_SMOOTH);
            GL11.glLineWidth(OUTLINE_WIDTH);
            for (int index : onScreenIndexes) {
                Region region = regions.get(index);
                Color outline = outlines.get(index);
                GLDraw.color(outline, OUTLINE_ALPHA * alpha);
                for (Loop loop : region.loops()) {
                    if (visible(view, loop.minX(), loop.minY(), loop.maxX(), loop.maxY())) {
                        project(lens, loop, false);
                        GL11.glBegin(GL11.GL_LINE_LOOP);
                        for (int point = 0; point < loop.outline().length; point += 2) {
                            GL11.glVertex2f(outlineScreen[point], outlineScreen[point + 1]);
                        }
                        GL11.glEnd();
                    }
                }
            }
        }
        for (int index : onScreenIndexes) {
            drawLabel(lens, index, alpha);
        }
    }

    private void project(DepthLens lens, Loop loop, boolean withInner) {
        float[] outline = loop.outline();
        float[] inner = loop.inner();
        LoopDepths depths = loopDepths.computeIfAbsent(loop, key -> new LoopDepths(depthsOf(lens, outline), depthsOf(lens, inner)));
        if (outlineScreen.length < outline.length) {
            outlineScreen = new float[outline.length];
        }
        if (innerScreen.length < inner.length) {
            innerScreen = new float[inner.length];
        }
        projectPoints(lens, outline, depths.outline(), outlineScreen);
        if (withInner) {
            projectPoints(lens, inner, depths.inner(), innerScreen);
        }
    }

    /*
     * @sps atlas-border.depths
     * @what Sample the depth lens at each complete coordinate pair.
     * @params lens - Source of depth values for border vertices.
     * @params points - Interleaved x and y values. A trailing unpaired value is ignored.
     * @returns A new array with one depth per pair in input order.
     * @sideEffects none
     */
    private static float[] depthsOf(DepthLens lens, float[] points) {
        float[] depths = new float[points.length / 2];
        for (int point = 0; point < depths.length; point++) {
            depths[point] = lens.depthAt(points[point * 2], points[point * 2 + 1]);
        }
        return depths;
    }

    private void projectPoints(DepthLens lens, float[] points, float[] depths, float[] screen) {
        for (int point = 0; point < depths.length; point++) {
            lens.place(points[point * 2], points[point * 2 + 1], depths[point], placed);
            screen[point * 2] = placed[DepthLens.X];
            screen[point * 2 + 1] = placed[DepthLens.Y];
        }
    }

    private void drawBand(int length, Color tint, float alpha) {
        float red = tint.getRed() / 255f;
        float green = tint.getGreen() / 255f;
        float blue = tint.getBlue() / 255f;
        GL11.glBegin(GL11.GL_TRIANGLE_STRIP);
        for (int index = 0; index <= length; index += 2) {
            int at = index % length;
            GL11.glColor4f(red, green, blue, alpha);
            GL11.glVertex2f(outlineScreen[at], outlineScreen[at + 1]);
            GL11.glColor4f(red, green, blue, 0f);
            GL11.glVertex2f(innerScreen[at], innerScreen[at + 1]);
        }
        GL11.glEnd();
    }

    private void drawLabel(DepthLens lens, int index, float alpha) {
        TreeViewport view = lens.view();
        Region region = regions.get(index);
        if (region.cells() < MIN_LABEL_CELLS) {
            return;
        }
        TextLabel label = labels.get(index);
        if (label == null) {
            TextLabel created = new TextLabel(LABEL_FONT, outlines.get(index), LazyFont.TextAnchor.CENTER);
            I18n.forGameText(() -> created.set(names.apply(region.groupId())));
            labels.set(index, created);
            label = created;
        }
        float roomWidth = (region.maxX() - region.minX()) * view.zoom();
        if (label.width() * LABEL_ROOM_SHARE > roomWidth) {
            return;
        }
        lens.place(region.labelX(), region.labelY(), placed);
        label.setAlpha(LABEL_ALPHA * alpha).draw(placed[DepthLens.X], placed[DepthLens.Y]);
    }

    private Color colour(Region region) {
        Color colour = colours.apply(region.groupId());
        return colour == null ? Color.WHITE : colour;
    }

    private static boolean visible(TreeViewport view, float minX, float minY, float maxX, float maxY) {
        return view.overlaps(view.screenX(minX), view.screenY(maxY), view.screenX(maxX), view.screenY(minY));
    }

    static long cornerBetween(AtlasCell cell, AtlasCell diagonal) {
        return point(cell.gridX() + diagonal.gridX(), cell.gridY() + diagonal.gridY());
    }

    /*
     * @sps atlas-border.snapshot
     * @what Capture the data required to compute the same geometry without retaining the canvas or its lookups.
     * @params seed - Atlas seed used to roughen border outlines.
     * @params known - Packed cells to classify.
     * @params groupAt - Group ID lookup, returning null for ungrouped cells.
     * @params hasSystem - System presence lookup for grouped cells.
     * @params joinedCorners - Corner keys mapped to the group that may cross them diagonally.
     * @pre Capture on the game thread while the canvas is stable.
     * @sideEffects Reads the supplied lookups during capture only.
     * @returns A reusable calculation over private copies, safe to run on a worker.
     */
    static Supplier<List<Region>> snapshot(long seed, Set<Long> known, Function<AtlasCell, String> groupAt,
                                           Predicate<AtlasCell> hasSystem, Map<Long, String> joinedCorners) {
        Map<Long, String> groups = orderedGroups(known, groupAt);
        Set<AtlasCell> systems = new HashSet<>();
        for (long packed : groups.keySet()) {
            AtlasCell cell = AtlasCell.unpack(packed);
            if (hasSystem.test(cell)) {
                systems.add(cell);
            }
        }
        Map<Long, String> corners = Map.copyOf(joinedCorners);
        return () -> build(seed, groups, systems::contains, corners);
    }

    /*
     * @sps atlas-border.ordered-groups
     * @what Classify cells in packed order to keep region traversal deterministic.
     * @params known - Packed cell coordinates.
     * @params groupAt - Group ID lookup for each cell, with null meaning no group.
     * @sideEffects Queries groupAt once per cell.
     * @returns A read-only map of grouped cells in ascending packed order.
     */
    private static Map<Long, String> orderedGroups(Set<Long> known, Function<AtlasCell, String> groupAt) {
        Map<Long, String> groupOf = new LinkedHashMap<>();
        List<Long> ordered = new ArrayList<>(known);
        ordered.sort(Comparator.naturalOrder());
        for (long packed : ordered) {
            String groupId = groupAt.apply(AtlasCell.unpack(packed));
            if (groupId != null) {
                groupOf.put(packed, groupId);
            }
        }
        return Collections.unmodifiableMap(groupOf);
    }

    /*
     * @sps atlas-border.build-direct
     * @what Construct ordered regions synchronously from the supplied lookups.
     * @params seed - Seed for deterministic border roughness.
     * @params known - Packed cells to classify.
     * @params groupAt - Group ID lookup, returning null for ungrouped cells.
     * @params hasSystem - System presence lookup used to exclude empty patches.
     * @params joinedCorners - Corner keys mapped to groups allowed to connect diagonally.
     * @pre Use the game thread for live canvas lookups.
     * @sideEffects Invokes the supplied group and system lookups.
     * @returns Regions for connected patches containing at least one system.
     */
    static List<Region> build(long seed, Set<Long> known, Function<AtlasCell, String> groupAt, Predicate<AtlasCell> hasSystem,
                              Map<Long, String> joinedCorners) {
        return build(seed, orderedGroups(known, groupAt), hasSystem, joinedCorners);
    }

    /*
     * @sps atlas-border.build-groups
     * @what Flood-fill groups, fill enclosed gaps and trace outlines for occupied patches.
     * @params seed - Seed for deterministic border roughness.
     * @params groupOf - Non-null group IDs in ascending packed cell order.
     * @params hasSystem - System presence lookup for grouped cells.
     * @params joinedCorners - Diagonal connections keyed by packed corner and owned by group ID.
     * @sideEffects Queries system presence for each grouped cell.
     * @returns Fresh region geometry in patch discovery order.
     */
    private static List<Region> build(long seed, Map<Long, String> groupOf, Predicate<AtlasCell> hasSystem, Map<Long, String> joinedCorners) {
        List<Region> built = new ArrayList<>();
        Set<Long> claimed = new HashSet<>();
        for (long packed : groupOf.keySet()) {
            if (!claimed.add(packed)) {
                continue;
            }
            String groupId = groupOf.get(packed);
            Set<Long> patch = new HashSet<>(Set.of(packed));
            ArrayDeque<AtlasCell> queue = new ArrayDeque<>(List.of(AtlasCell.unpack(packed)));
            boolean holdsSystem = false;
            while (!queue.isEmpty()) {
                AtlasCell cell = queue.poll();
                holdsSystem |= hasSystem.test(cell);
                for (int[] side : SIDES) {
                    long next = new AtlasCell(cell.gridX() + side[0], cell.gridY() + side[1]).pack();
                    if (groupId.equals(groupOf.get(next)) && claimed.add(next)) {
                        patch.add(next);
                        queue.add(AtlasCell.unpack(next));
                    }
                }
                for (int[] diagonal : DIAGONALS) {
                    AtlasCell next = new AtlasCell(cell.gridX() + diagonal[0], cell.gridY() + diagonal[1]);
                    if (groupId.equals(joinedCorners.get(cornerBetween(cell, next))) && groupId.equals(groupOf.get(next.pack())) && claimed.add(next.pack())) {
                        patch.add(next.pack());
                        queue.add(next);
                    }
                }
            }
            if (holdsSystem) {
                Set<Long> corners = new HashSet<>();
                joinedCorners.forEach((corner, cornerGroupId) -> {
                    if (groupId.equals(cornerGroupId)) {
                        corners.add(corner);
                    }
                });
                patch.addAll(enclosedGaps(patch, groupOf.keySet(), corners));
                built.add(region(seed, groupId, patch, corners));
            }
        }
        return List.copyOf(built);
    }

    static Set<Long> enclosedGaps(Set<Long> patch, Set<Long> grouped, Set<Long> joinedCorners) {
        int minX = Integer.MAX_VALUE;
        int minY = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE;
        int maxY = Integer.MIN_VALUE;
        for (long packed : patch) {
            AtlasCell cell = AtlasCell.unpack(packed);
            minX = Math.min(minX, cell.gridX());
            minY = Math.min(minY, cell.gridY());
            maxX = Math.max(maxX, cell.gridX());
            maxY = Math.max(maxY, cell.gridY());
        }
        Set<Long> gaps = new HashSet<>();
        Set<Long> seen = new HashSet<>();
        for (int x = minX + 1; x < maxX; x++) {
            for (int y = minY + 1; y < maxY; y++) {
                long start = new AtlasCell(x, y).pack();
                if (patch.contains(start) || !seen.add(start)) {
                    continue;
                }
                List<Long> component = new ArrayList<>();
                boolean open = false;
                ArrayDeque<AtlasCell> queue = new ArrayDeque<>(List.of(AtlasCell.unpack(start)));
                while (!queue.isEmpty()) {
                    AtlasCell cell = queue.poll();
                    component.add(cell.pack());
                    open |= grouped.contains(cell.pack());
                    if (cell.gridX() <= minX || cell.gridX() >= maxX || cell.gridY() <= minY || cell.gridY() >= maxY) {
                        open = true;
                        continue;
                    }
                    for (int dx = -1; dx <= 1; dx++) {
                        for (int dy = -1; dy <= 1; dy++) {
                            AtlasCell next = new AtlasCell(cell.gridX() + dx, cell.gridY() + dy);
                            boolean diagonal = dx != 0 && dy != 0;
                            if ((dx != 0 || dy != 0) && !patch.contains(next.pack()) && !(diagonal && joinedCorners.contains(cornerBetween(cell, next)))
                                    && seen.add(next.pack())) {
                                queue.add(next);
                            }
                        }
                    }
                }
                if (!open) {
                    gaps.addAll(component);
                }
            }
        }
        return gaps;
    }

    private static Region region(long seed, String groupId, Set<Long> patch, Set<Long> joinedCorners) {
        List<Loop> loops = new ArrayList<>();
        float minX = Float.MAX_VALUE;
        float minY = Float.MAX_VALUE;
        float maxX = -Float.MAX_VALUE;
        float maxY = -Float.MAX_VALUE;
        for (List<float[]> corners : trace(patch, joinedCorners)) {
            Loop loop = loop(roughen(seed, smooth(corners)));
            loops.add(loop);
            minX = Math.min(minX, loop.minX());
            minY = Math.min(minY, loop.minY());
            maxX = Math.max(maxX, loop.maxX());
            maxY = Math.max(maxY, loop.maxY());
        }
        AtlasCell labelCell = deepest(patch);
        return new Region(groupId, List.copyOf(loops), labelCell.gridX() * AtlasMapCanvas.CELL_PIXELS, labelCell.gridY() * AtlasMapCanvas.CELL_PIXELS,
                patch.size(), minX, minY, maxX, maxY);
    }

    static List<List<float[]>> trace(Set<Long> patch, Set<Long> joinedCorners) {
        Map<Long, List<Edge>> outgoing = new HashMap<>();
        List<Edge> edges = new ArrayList<>();
        List<Long> ordered = new ArrayList<>(patch);
        ordered.sort(Comparator.naturalOrder());
        for (long packed : ordered) {
            AtlasCell cell = AtlasCell.unpack(packed);
            int left = cell.gridX() * 2 - 1;
            int right = cell.gridX() * 2 + 1;
            int bottom = cell.gridY() * 2 - 1;
            int top = cell.gridY() * 2 + 1;
            int[][] corners = {{left, bottom}, {right, bottom}, {right, top}, {left, top}};
            for (int side = 0; side < SIDES.length; side++) {
                if (!patch.contains(new AtlasCell(cell.gridX() + SIDES[side][0], cell.gridY() + SIDES[side][1]).pack())) {
                    int[] from = corners[side];
                    int[] to = corners[(side + 1) % corners.length];
                    Edge edge = new Edge(from[0], from[1], to[0], to[1]);
                    edges.add(edge);
                    outgoing.computeIfAbsent(point(from[0], from[1]), key -> new ArrayList<>()).add(edge);
                }
            }
        }
        Set<Edge> used = new HashSet<>();
        List<List<float[]>> loops = new ArrayList<>();
        for (Edge start : edges) {
            if (!used.add(start)) {
                continue;
            }
            List<float[]> corners = new ArrayList<>();
            Edge current = start;
            corners.add(new float[] {start.fromX() / 2f, start.fromY() / 2f});
            while (true) {
                long corner = point(current.toX(), current.toY());
                boolean joined = joinedCorners.contains(corner);
                if (!joined && current.toX() == start.fromX() && current.toY() == start.fromY()) {
                    break;
                }
                Edge next = null;
                int turnSign = joined ? -1 : 1;
                int bestTurn = Integer.MIN_VALUE;
                for (Edge candidate : outgoing.getOrDefault(corner, List.of())) {
                    int turn = turnSign * ((current.toX() - current.fromX()) * (candidate.toY() - candidate.fromY())
                            - (current.toY() - current.fromY()) * (candidate.toX() - candidate.fromX()));
                    if (!used.contains(candidate) && turn > bestTurn) {
                        bestTurn = turn;
                        next = candidate;
                    }
                }
                if (next == null) {
                    break;
                }
                corners.add(new float[] {current.toX() / 2f, current.toY() / 2f});
                used.add(next);
                current = next;
            }
            loops.add(corners);
        }
        return loops;
    }

    static List<float[]> smooth(List<float[]> corners) {
        List<float[]> points = new ArrayList<>(corners.size());
        for (int index = 0; index < corners.size(); index++) {
            float[] from = corners.get(index);
            float[] to = corners.get((index + 1) % corners.size());
            points.add(new float[] {(from[0] + to[0]) / 2f, (from[1] + to[1]) / 2f});
        }
        for (int pass = 0; pass < CHAIKIN_PASSES; pass++) {
            List<float[]> rounded = new ArrayList<>(points.size() * 2);
            for (int index = 0; index < points.size(); index++) {
                float[] from = points.get(index);
                float[] to = points.get((index + 1) % points.size());
                rounded.add(new float[] {from[0] * 0.75f + to[0] * 0.25f, from[1] * 0.75f + to[1] * 0.25f});
                rounded.add(new float[] {from[0] * 0.25f + to[0] * 0.75f, from[1] * 0.25f + to[1] * 0.75f});
            }
            points = rounded;
        }
        return points;
    }

    static List<float[]> roughen(long seed, List<float[]> points) {
        List<float[]> roughened = new ArrayList<>(points.size());
        for (float[] point : points) {
            float noiseX = point[0] / ROUGH_SPACING_CELLS;
            float noiseY = point[1] / ROUGH_SPACING_CELLS;
            float shiftX = ROUGH_CELLS * roughness(seed, ROUGH_X_SALT, noiseX, noiseY);
            float shiftY = ROUGH_CELLS * roughness(seed, ROUGH_Y_SALT, noiseX, noiseY);
            float room = (float) Math.hypot(point[0] - Math.round(point[0]), point[1] - Math.round(point[1])) - INSET_CELLS - SYSTEM_CLEARANCE_CELLS;
            float shift = (float) Math.hypot(shiftX, shiftY);
            float kept = shift <= 0f ? 0f : Fade.unit(room / shift);
            roughened.add(new float[] {point[0] + shiftX * kept, point[1] + shiftY * kept});
        }
        return roughened;
    }

    private static float roughness(long seed, long salt, float x, float y) {
        return AtlasNoise.twoOctave(seed, salt, ROUGH_OCTAVE_SALT, ROUGH_OCTAVE_SHARE, x, y) * 2f - 1f;
    }

    private static Loop loop(List<float[]> points) {
        int count = points.size();
        float[] normals = new float[count * 2];
        float[] outline = new float[count * 2];
        float minX = Float.MAX_VALUE;
        float minY = Float.MAX_VALUE;
        float maxX = -Float.MAX_VALUE;
        float maxY = -Float.MAX_VALUE;
        for (int index = 0; index < count; index++) {
            float[] previous = points.get((index + count - 1) % count);
            float[] here = points.get(index);
            float[] next = points.get((index + 1) % count);
            float normalX = -(here[1] - previous[1]) / length(here, previous) - (next[1] - here[1]) / length(next, here);
            float normalY = (here[0] - previous[0]) / length(here, previous) + (next[0] - here[0]) / length(next, here);
            float normalLength = (float) Math.hypot(normalX, normalY);
            normals[index * 2] = normalLength <= 0f ? 0f : normalX / normalLength;
            normals[index * 2 + 1] = normalLength <= 0f ? 0f : normalY / normalLength;
            float x = (here[0] + normals[index * 2] * INSET_CELLS) * AtlasMapCanvas.CELL_PIXELS;
            float y = (here[1] + normals[index * 2 + 1] * INSET_CELLS) * AtlasMapCanvas.CELL_PIXELS;
            outline[index * 2] = x;
            outline[index * 2 + 1] = y;
            minX = Math.min(minX, x);
            minY = Math.min(minY, y);
            maxX = Math.max(maxX, x);
            maxY = Math.max(maxY, y);
        }
        float[] depths = bandDepths(points, outline);
        float[] inner = new float[count * 2];
        for (int attempt = 0; ; attempt++) {
            for (int index = 0; index < count; index++) {
                float depth = depths[index] * AtlasMapCanvas.CELL_PIXELS;
                inner[index * 2] = outline[index * 2] + normals[index * 2] * depth;
                inner[index * 2 + 1] = outline[index * 2 + 1] + normals[index * 2 + 1] * depth;
            }
            if (!unfold(outline, inner, depths) || attempt >= MAX_UNFOLD_PASSES) {
                break;
            }
        }
        return new Loop(outline, inner, minX, minY, maxX, maxY);
    }

    private static float[] bandDepths(List<float[]> points, float[] outline) {
        int count = points.size();
        float[] depths = new float[count];
        for (int index = 0; index < count; index++) {
            float[] previous = points.get((index + count - 1) % count);
            float[] here = points.get(index);
            float[] next = points.get((index + 1) % count);
            float turn = (here[0] - previous[0]) * (next[1] - here[1]) - (here[1] - previous[1]) * (next[0] - here[0]);
            float radius = turn <= 0f ? Float.MAX_VALUE : length(here, previous) * length(next, here) * length(next, previous) / (2f * turn);
            depths[index] = Math.min(BAND_CELLS, BAND_RADIUS_SHARE * radius);
        }
        for (int lap = 0; lap < 2; lap++) {
            for (int step = 1; step <= count; step++) {
                int forward = step % count;
                int forwardPrevious = step - 1;
                depths[forward] = Math.min(depths[forward], depths[forwardPrevious] + BAND_SLOPE * segmentCells(outline, forwardPrevious, forward));
                int backward = count - step;
                int backwardPrevious = (backward + 1) % count;
                depths[backward] = Math.min(depths[backward], depths[backwardPrevious] + BAND_SLOPE * segmentCells(outline, backward, backwardPrevious));
            }
        }
        return depths;
    }

    private static boolean unfold(float[] outline, float[] inner, float[] depths) {
        int count = depths.length;
        boolean folded = false;
        for (int index = 0; index < count; index++) {
            int next = (index + 1) % count;
            if (folds(outline, inner, index, next)) {
                depths[index] *= UNFOLD_SHRINK;
                depths[next] *= UNFOLD_SHRINK;
                folded = true;
            }
        }
        return folded;
    }

    private static boolean folds(float[] outline, float[] inner, int index, int next) {
        float[] quadX = {outline[index * 2], outline[next * 2], inner[next * 2], inner[index * 2]};
        float[] quadY = {outline[index * 2 + 1], outline[next * 2 + 1], inner[next * 2 + 1], inner[index * 2 + 1]};
        for (int corner = 0; corner < quadX.length; corner++) {
            int b = (corner + 1) % quadX.length;
            int c = (corner + 2) % quadX.length;
            double turn = (quadX[b] - quadX[corner]) * (double) (quadY[c] - quadY[b]) - (quadY[b] - quadY[corner]) * (double) (quadX[c] - quadX[b]);
            if (turn < 0.0) {
                return true;
            }
        }
        return false;
    }

    private static float segmentCells(float[] outline, int from, int to) {
        return (float) Math.hypot(outline[to * 2] - outline[from * 2], outline[to * 2 + 1] - outline[from * 2 + 1]) / AtlasMapCanvas.CELL_PIXELS;
    }

    private static AtlasCell deepest(Set<Long> patch) {
        Map<Long, Integer> depth = new HashMap<>();
        ArrayDeque<AtlasCell> queue = new ArrayDeque<>();
        float sumX = 0f;
        float sumY = 0f;
        List<Long> ordered = new ArrayList<>(patch);
        ordered.sort(Comparator.naturalOrder());
        for (long packed : ordered) {
            AtlasCell cell = AtlasCell.unpack(packed);
            sumX += cell.gridX();
            sumY += cell.gridY();
            for (int[] side : SIDES) {
                if (!patch.contains(new AtlasCell(cell.gridX() + side[0], cell.gridY() + side[1]).pack())) {
                    depth.put(packed, 0);
                    queue.add(cell);
                    break;
                }
            }
        }
        while (!queue.isEmpty()) {
            AtlasCell cell = queue.poll();
            int here = depth.get(cell.pack());
            for (int[] side : SIDES) {
                long next = new AtlasCell(cell.gridX() + side[0], cell.gridY() + side[1]).pack();
                if (patch.contains(next) && !depth.containsKey(next)) {
                    depth.put(next, here + 1);
                    queue.add(AtlasCell.unpack(next));
                }
            }
        }
        float centreX = sumX / patch.size();
        float centreY = sumY / patch.size();
        AtlasCell best = null;
        int bestDepth = -1;
        double bestDistance = Double.MAX_VALUE;
        for (long packed : ordered) {
            AtlasCell cell = AtlasCell.unpack(packed);
            int cellDepth = depth.getOrDefault(packed, 0);
            double distance = Math.hypot(cell.gridX() - centreX, cell.gridY() - centreY);
            if (cellDepth > bestDepth || cellDepth == bestDepth && distance < bestDistance) {
                best = cell;
                bestDepth = cellDepth;
                bestDistance = distance;
            }
        }
        return best;
    }

    private static float length(float[] from, float[] to) {
        return Math.max(1e-6f, (float) Math.hypot(from[0] - to[0], from[1] - to[1]));
    }

    private static long point(int x, int y) {
        return new AtlasCell(x, y).pack();
    }
}
