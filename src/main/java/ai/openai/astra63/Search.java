package ai.openai.astra63;

import se.hirt.searobots.api.BattleArea;
import se.hirt.searobots.api.MatchContext;
import se.hirt.searobots.api.TerrainMap;
import se.hirt.searobots.api.Vec3;

/** Remember which parts of the arena have had a clear line of sight to a ping. */
final class Search {
    private static final int GRID = 22;
    private final TerrainMap terrain;
    private final Vec3[] cells = new Vec3[(GRID + 1) * (GRID + 1)];
    private final double[] seen = new double[cells.length];
    private final double[] attempted = new double[cells.length];
    private final boolean[] accessible = new boolean[cells.length];
    private int count;
    private double nextScan;

    Search(MatchContext context) {
        terrain = context.terrain();
        BattleArea area = context.config().battleArea();
        double spacing = 2 * area.extent() / GRID;
        for (int i = 0; i <= GRID; i++) {
            for (int j = 0; j <= GRID; j++) {
                double x = spacing * (i - GRID / 2), y = spacing * (j - GRID / 2);
                double margin = area.distanceToBoundary(x, y);
                double floor = terrain.elevationAt(x, y);
                if (margin < 80 || floor > -25) continue;
                cells[count] = new Vec3(x, y, -30);
                accessible[count] = margin > 620 && floor < -100;
                seen[count] = attempted[count] = -3000;
                count++;
            }
        }
    }

    void survey(Vec3 here, double now) {
        if (now < nextScan) return;
        nextScan = now + 30;
        for (int i = 0; i < count; i++) {
            if (visible(here, cells[i])) seen[i] = now;
        }
    }

    // Choose a listening position covering the most water hidden by land
    // or out of range. Give up for a while if a route proves impassable.
    Vec3 choose(Vec3 here, double now) {
        int best = -1;
        double high = -1;
        for (int i = 0; i < count; i++) {
            if (!accessible[i] || now - attempted[i] < 1600) continue;
            var site = cells[i];
            double distance = here.horizontalDistanceTo(site);
            if (distance < 1300) continue;
            double reward = 0;
            for (int j = 0; j < count; j++) {
                if (now - seen[j] > 200 && visible(site, cells[j])) {
                    // A sheltered bay may be visible from only a handful of
                    // sites. Prioritize unexplored water as the search goes on.
                    double value = Math.min(1, (now - seen[j]) / 2400);
                    if (seen[j] < 0) value += Math.clamp((now - 2000) / 900, 0, 4);
                    reward += value;
                }
            }
            double score = reward / (4000 + distance);
            if (score > high) {
                high = score;
                best = i;
            }
        }
        if (best < 0) return Vec3.ZERO;
        for (int i = 0; i < count; i++) {
            if (cells[i].horizontalDistanceTo(cells[best]) < 1500) attempted[i] = now;
        }
        return cells[best];
    }

    private boolean visible(Vec3 from, Vec3 to) {
        double dx = to.x() - from.x(), dy = to.y() - from.y();
        double d2 = dx * dx + dy * dy;
        if (d2 > 3200 * 3200) return false;
        int steps = 1 + (int) (Math.sqrt(d2) / 100);
        for (int k = 1; k < steps; k++) {
            double u = (double) k / steps;
            if (terrain.elevationAt(from.x() + dx * u, from.y() + dy * u) > -40) return false;
        }
        return true;
    }
}
