package ai.openai.astra63;

import se.hirt.searobots.api.*;

import static ai.openai.astra63.Track.wrap;

/** Short forward simulations decide which side of a shoal or boundary to pass. */
final class Helm {
    private static final double LIMIT = 25.0 / 45;
    private final TerrainMap terrain;
    private final BattleArea area;
    private double nextPlan;
    private double escapeCourse, nextEscape;
    private double course;
    private double floor;
    private boolean brake;
    private double backUntil, reverseRudder;
    private PathPlanner chart, channel;
    private double channelUntil;
    private Vec3 destination, via;
    private double replanAt;
    private boolean coastal;

    Helm(MatchContext context) {
        terrain = context.terrain();
        area = context.config().battleArea();
    }

    // The terrain grid is larger than the arena. On long searches exclude
    // routes outside the arena and resolve channels at the edge more finely.
    void coastalChart() {
        if (coastal) return;
        coastal = true;
        chart = localChart(false);
    }

    private PathPlanner localChart(boolean shallow) {
        double margin = shallow ? 80 : 60;
        int n = 281;
        double edge = area.extent(), step = edge * 2 / (n - 1);
        double[] heights = new double[n * n];
        for (int i = 0; i < n; i++) {
            for (int j = 0; j < n; j++) {
                double x = j * step - edge, y = i * step - edge;
                heights[i * n + j] = area.distanceToBoundary(x, y) < margin ? 0 : terrain.elevationAt(x, y);
            }
        }
        var grid = new TerrainMap(heights, n, n, -edge, -edge, step);
        return shallow ? new PathPlanner(grid, -17, 300, step, 120, 3)
                : new PathPlanner(grid, -23, 230, step, 125, 3);
    }

    // Give the local turn predictor an intermediate goal when land hides the patrol point.
    Vec3 passage(Vec3 here, Vec3 goal, double now) {
        double arrival = now < channelUntil ? 140 : 380;
        if (!goal.equals(destination) || now >= replanAt || here.horizontalDistanceTo(via) < arrival) {
            destination = goal;
            via = goal;
            replanAt = now + 55;
            double length = here.horizontalDistanceTo(goal);
            for (double d = 60; d < length; d += 40) {
                double fraction = d / length;
                double x = here.x() + fraction * (goal.x() - here.x());
                double y = here.y() + fraction * (goal.y() - here.y());
                if (terrain.elevationAt(x, y) < -32) continue;
                if (chart == null) chart = new PathPlanner(terrain, -25, 400, 100, 180, 3);
                var route = chart.findPath(here.x(), here.y(), goal.x(), goal.y(), -30);
                // A deep-water route can run outside the arena. Try a
                // shallower channel at half the normal chart spacing.
                boolean blocked = route.isEmpty();
                for (var step : route) {
                    if (!area.contains(step.x(), step.y())) blocked = true;
                }
                if (blocked) {
                    if (channel == null) channel = localChart(true);
                    var alternative = channel.findPath(here.x(), here.y(), goal.x(), goal.y(), -30);
                    if (!alternative.isEmpty()) {
                        route = alternative;
                        channelUntil = now + 31;
                        replanAt = now + 30;
                    }
                }
                double ahead = now < channelUntil ? 350 : coastal ? 450 : 600;
                for (var step : route) {
                    if (here.horizontalDistanceTo(step) > ahead
                            && area.distanceToBoundary(step.x(), step.y()) > (coastal ? 50 : 250)) {
                        via = step;
                        break;
                    }
                }
                break;
            }
        }
        return via;
    }

    // A sprint straight away can leave no room near a headland or the
    // arena edge. Compare both turns and score the run beyond the turn
    // using the distance a pursuing weapon would have to cover.
    double escape(SubmarineInput in, double now, double away, double range) {
        channelUntil = 0;
        if (now < nextEscape) return escapeCourse;
        var state = in.self();
        var pose = state.pose();
        Vec3 p = pose.position(), drift = in.groundVelocity().subtract(state.velocity().linear());
        double sx = Math.sin(away), sy = Math.cos(away);
        double horizon = Math.clamp(range / 9, 60, 210);
        double best = Double.NEGATIVE_INFINITY, result = away;
        for (int i = -11; i <= 11; i++) {
            double candidate = away + i * Math.PI / 24;
            double x = p.x(), y = p.y(), h = pose.heading();
            double rate = state.velocity().angular().z();
            double score = -4 * Math.abs(i);
            if (nextEscape > now - 6) score -= 70 * Math.abs(wrap(candidate - escapeCourse));
            double speed = Math.max(1, state.surgeSpeed());
            for (int t = 3; t <= horizon; t += 3) {
                speed += (15 - speed) * 0.18;
                double v2 = speed * speed;
                double steady = rudder(wrap(candidate - h), rate) * 0.00809 * v2 / (1 + 0.05 * v2);
                rate += 0.095 * (steady - rate);
                h += 3 * rate;
                double dx = Math.sin(h), dy = Math.cos(h);
                x += 3 * (speed * dx + drift.x());
                y += 3 * (speed * dy + drift.y());
                double f = terrain.elevationAt(x + dx * 36, y + dy * 36);
                double margin = area.distanceToBoundary(x, y);
                if (f > -20 || margin < 130) {
                    score -= 120 + (horizon - t) * 2;
                    break;
                }
                if (margin < 500) score -= 6;
                if (f > -60) score -= 5;
            }
            score += Math.hypot(x - p.x() + sx * range, y - p.y() + sy * range);
            if (score > best) {
                best = score;
                result = candidate;
            }
        }
        // Commit the direction of a near reversal for several seconds.
        double error = wrap(result - pose.heading());
        escapeCourse = pose.heading() + Math.clamp(error, -2.45, 2.45);
        // Near a channel, changing the turn direction mid-manoeuvre
        // can cost all the room we had to reverse course.
        nextEscape = now + (coastal && Math.abs(error) > 2 ? 32 : 5);
        return escapeCourse;
    }

    void steer(SubmarineInput in, SubmarineOutput out, double now, double requested, double depth, double speed) {
        var state = in.self();
        var pose = state.pose();
        var rate = state.velocity().angular();
        var p = pose.position();
        // Finish crossing at reduced speed even on a distant echo.
        // An escape takes priority over the patrol course.
        boolean tight = now < channelUntil && depth >= -35;
        if (tight && p.z() > -55) speed = Math.min(speed, 9);
        if (now >= nextPlan) {
            plan(state, requested, in.groundVelocity().subtract(state.velocity().linear()), now, tight);
            nextPlan = now + 1;
            // At a standstill the rudder has no authority. Back through the water
            // we just cleared, reversing rudder sense to swing the bow off the hazard.
            if (brake && Math.abs(state.surgeSpeed()) < 2 && now >= backUntil) {
                backUntil = now + 51;
                reverseRudder = -Math.copySign(LIMIT, wrap(requested - pose.heading()));
            }
        }
        double z = Math.max(depth, Math.min(-3, floor + 28));
        double dz = z - p.z();
        double climb = state.velocity().linear().z();
        double pitch = Math.clamp(dz * 0.006, -0.18, 0.18);
        out.setSternPlanes(Math.clamp(10 * (pitch - pose.pitch()) - 95 * rate.y() + 2 * pitch, -LIMIT, LIMIT));
        out.setBallast(Math.clamp(0.5 + 0.027 * dz - 0.23 * climb, 0, 1));
        // The planner checks the bow when braking, but the boat can keep
        // moving astern for up to 51 seconds. Check that direction too.
        boolean backing = now < backUntil;
        boolean recover = false;
        if (brake || backing) {
            double margin = area.distanceToBoundary(p.x(), p.y());
            if (margin < 125) {
                double aft = area.distanceToBoundary(p.x() - 110 * Math.sin(pose.heading()),
                        p.y() - 110 * Math.cos(pose.heading()));
                if (aft < Math.min(30, margin)) {
                    backUntil = now;
                    backing = false;
                    recover = true;
                }
            }
        }
        out.setRudder(backing ? reverseRudder : rudder(wrap(course - pose.heading()), rate.z()));
        double throttle = speed * speed / 225 + 0.21 * (speed - state.surgeSpeed());
        if (brake || backing) throttle = -1;
        if (recover) throttle = 0.4 * (5 - state.surgeSpeed());
        out.setThrottle(Math.clamp(throttle, -1, 1));
        out.publishWaypoint(new Waypoint(p.x() + 400 * Math.sin(course), p.y() + 400 * Math.cos(course), z, true));
    }

    private static double rudder(double error, double yaw) {
        double stop = 30 * (Math.abs(yaw) - 0.08 * Math.log1p(Math.abs(yaw) / 0.08));
        return Math.clamp(2.2 * (error - Math.copySign(stop, yaw)) - 9 * yaw, -LIMIT, LIMIT);
    }

    // A single high vertex in the bilinear height map can lie between
    // samples even on a short step. Check the strip swept by the bow.
    private boolean rock(double x, double y, double dx, double dy) {
        double step = terrain.getCellSize();
        int col = (int) Math.round((x - terrain.getOriginX()) / step);
        int row = (int) Math.round((y - terrain.getOriginY()) / step);
        int radius = Math.min(8, (int) Math.ceil(25 / step));
        for (int i = row - radius; i <= row + radius; i++) {
            for (int j = col - radius; j <= col + radius; j++) {
                if (terrain.elevationAtGrid(j, i) <= -13) continue;
                double sx = terrain.getOriginX() + step * j - x;
                double sy = terrain.getOriginY() + step * i - y;
                if (Math.abs(sx * dy - sy * dx) < 15 && Math.abs(sx * dx + sy * dy) < 18) return true;
            }
        }
        return false;
    }

    private void plan(SubmarineState state, double requested, Vec3 current, double now, boolean tight) {
        var pose = state.pose();
        var p = pose.position();
        // Include water under the stern and the immediate turning envelope. Hold off on
        // diving again until the whole boat has cleared a ridge.
        double nearby = -1000;
        double hx = Math.sin(pose.heading()), hy = Math.cos(pose.heading());
        for (int d = -55; d < 300; d += 15) {
            for (int side = -75; side <= 75; side += 15) {
                nearby = Math.max(nearby, terrain.elevationAt(p.x() + hx * d + hy * side, p.y() + hy * d - hx * side));
            }
        }
        double health = state.hp() / 1000.0;
        double authority = 0.4 + 0.6 * health * health;
        double best = Double.POSITIVE_INFINITY;
        double previousCourse = course;
        double desiredTurn = wrap(requested - pose.heading());
        boolean reverseCourse = coastal && now < nextEscape && Math.abs(desiredTurn) > 1.5;
        boolean ascending = now < 65 && p.z() < -45;
        // A deep start needs time to accelerate before the planes can
        // raise the boat. Rate is about 3.8 m/s once at full speed.
        double delay = Math.max(0, 18 - now);
        double cruise = tight && p.z() > -55 ? 9 : 14.95;
        int horizon = tight ? 44 : reverseCourse ? 56 : 84;
        // Test headings in 15-degree increments, advancing each by two seconds per step.
        // A hard obstacle outweighs any preference for heading or smoothness.
        for (int i = -12; i <= 12; i++) {
            double candidate = requested + i * Math.PI / 12;
            double cost = 0.5 * Math.abs(i) + 0.7 * Math.abs(wrap(candidate - previousCourse));
            double x = p.x(), y = p.y(), heading = pose.heading();
            if (reverseCourse && desiredTurn * wrap(candidate - heading) < 0) cost += 15;
            double rate = state.velocity().angular().z(), speed = Math.max(0, state.surgeSpeed());
            double high = nearby;
            boolean unsafe = false;
            for (int s = 2; s <= horizon; s += 2) {
                speed += (cruise - speed) * 0.114;
                double v2 = speed * speed;
                double command = rudder(wrap(candidate - heading), rate);
                // Approximate the vehicle's steady yaw rate and 30 s response time.
                double steady = command * 0.00809 * v2 / (1 + 0.05 * v2) * authority;
                rate += 0.0645 * (steady - rate);
                heading += 2 * rate;
                double dx = Math.sin(heading), dy = Math.cos(heading);
                x += 2 * (speed * dx + current.x());
                y += 2 * (speed * dy + current.y());
                double bowX = x + 36 * dx, bowY = y + 36 * dy;
                double width = tight ? 11 + s * 0.2 : 14 + s * 0.7;
                double f = Math.max(terrain.elevationAt(bowX, bowY),
                        Math.max(terrain.elevationAt(bowX - dy * width, bowY + dx * width),
                                terrain.elevationAt(bowX + dy * width, bowY - dx * width)));
                if (s <= 25 && f > -75) {
                    // Resolve narrow rocks between adjacent samples only
                    // within the region where braking is still an option.
                    for (double side = -width; side <= width; side += 9) {
                        double sx = bowX + dy * side, sy = bowY - dx * side;
                        f = Math.max(f, terrain.elevationAt(sx, sy));
                        f = Math.max(f, terrain.elevationAt(sx - speed * dx, sy - speed * dy));
                    }
                }
                double margin = area.distanceToBoundary(x, y);
                if (s <= 46) high = Math.max(high, f);
                double maxFloor = tight && !ascending ? -13 : -16;
                if (ascending) maxFloor = Math.min(maxFloor, p.z() + 3.8 * Math.max(0, s - delay) - 13);
                boolean blocked = f > maxFloor || margin < (coastal ? 52 : 90)
                        || (s <= 25 && rock(bowX, bowY, dx, dy));
                if (s <= 30 && blocked) unsafe = true;
                if (blocked) {
                    cost += (90 - s) * 100;
                    break;
                }
                if (margin < 550) cost += (550 - margin) / 1100;
                if (f > -70) cost += (f + 70) / 150;
                cost += 0.055 * Math.abs(wrap(heading - requested));
                if (cost >= best) break;
            }
            if (cost < best) {
                best = cost;
                course = candidate;
                floor = high;
                brake = unsafe;
            }
        }
    }
}
