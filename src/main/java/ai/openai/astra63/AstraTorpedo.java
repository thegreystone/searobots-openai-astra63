package ai.openai.astra63;

import se.hirt.searobots.api.*;

import static ai.openai.astra63.Track.*;

/** Independent active seeker with a moving acquisition gate and inertia-aware fin control. */
public final class AstraTorpedo implements TorpedoController {
    private TerrainMap terrain;
    private Track target, launcher;
    private double elapsed;
    private double safePitch;
    private double nextScan;
    private double nextPlan, detour;
    private double lastRange;
    private boolean acquired, anticipateTurn;
    private Vec3 smoothedVelocity;
    private double turnRate;

    @Override
    public void onLaunch(TorpedoLaunchContext context) {
        terrain = context.terrain();
        var mission = Mission.decode(context.missionData());
        // The tube opens and ejects the weapon over roughly three seconds.
        target = new Track(mission.position(), mission.velocity(), -3);
        launcher = new Track(context.launchPosition(), Vec3.ZERO, 0);
        elapsed = nextScan = nextPlan = detour = 0;
        acquired = false;
        smoothedVelocity = null;
        turnRate = 0;
        anticipateTurn = mission.anticipateTurn();
        lastRange = Double.MAX_VALUE;
    }

    @Override
    public void onTick(TorpedoInput in, TorpedoOutput out) {
        elapsed += in.deltaTimeSeconds();
        var pose = in.self();
        var here = pose.position();
        if (in.activeSonarCooldownTicks() == 0) out.activeSonarPing();
        update(in, here);
        var mark = target.at(elapsed);
        double distance = here.distanceTo(mark);
        var drift = in.groundVelocity().subtract(in.velocity().linear());
        Vec3 v = target.velocity();
        var relative = v.subtract(drift);
        double speed = Math.max(18, in.speed());
        double lead = Math.min(75, intercept(mark.subtract(here), relative, speed));
        if (anticipateTurn && distance < 410 && target.age(elapsed) < 1.6 && v.length() > 10.5
                && Math.abs(turnRate) > 0.014 && in.fuelRemaining() > 12) {
            // The fitted velocity lags a turn by a few pings. Rotate it
            // towards the expected mean heading during the remaining run.
            double fade = Math.clamp((410 - distance) / 210, 0, 1)
                    * Math.clamp((Math.abs(turnRate) - 0.014) / 0.02, 0, 1);
            double angle = Math.clamp(turnRate * (4 + Math.min(lead, 9) * 0.25), -0.55, 0.55) * fade;
            double c = Math.cos(angle), s = Math.sin(angle);
            relative = new Vec3(c * v.x() + s * v.y(), c * v.y() - s * v.x(), v.z()).subtract(drift);
            lead = Math.min(75, intercept(mark.subtract(here), relative, speed));
        }
        Vec3 aim = mark.add(relative.scale(lead));
        double depth = Math.clamp(mark.z() + relative.z() * Math.min(lead, 8), -450, -1);
        double horizontal = here.horizontalDistanceTo(aim);
        double yawError = wrap(bearing(here, aim) - pose.heading());
        if (elapsed >= nextPlan) {
            detour = passage(in, yawError, horizontal, drift);
            nextPlan = elapsed + (detour == 0 ? 1.5 : 0.65);
        }
        yawError = wrap(yawError + detour);
        double pitch = Math.atan2(depth - here.z(), Math.max(8, horizontal));
        if (elapsed >= nextScan) {
            safePitch = clearance(pose, yawError, distance);
            nextScan = elapsed + 0.20;
        }
        pitch = Math.clamp(Math.max(pitch, safePitch), -0.92, 0.92);
        var rate = in.velocity().angular();
        // Long-range fixes wobble between pings. Avoid paying drag for fast
        // corrections when there is still plenty of time to converge.
        double cruise = Math.clamp((distance - 400) / 650, 0, 1);
        out.setRudder(steer(yawError, rate.z(), 10, cruise));
        out.setSternPlanes(steer(pitch - pose.pitch() - 0.005, rate.y(), 6, cruise));
        // Tighten a turn after a miss, then accelerate once the nose is back on target.
        // Get clear of the bow before slowing for a sharp turn.
        boolean turn = elapsed > 12 && Math.abs(yawError) > 1.25 && distance < 800 && in.speed() > 9;
        out.setThrottle(turn ? 0 : 1);
        out.publishTarget(aim.x(), aim.y(), depth);

        // A grazing pass outside the proximity fuse can still do useful damage.
        if (acquired && elapsed > 7 && target.age(elapsed) < 1.3 && distance < 53 && distance > lastRange
                && mark.subtract(here).dot(relative.subtract(in.velocity().linear())) > 0) {
            out.detonate();
        }
        lastRange = distance;
    }

    private void update(TorpedoInput in, Vec3 here) {
        if (in.activeSonarReturns().isEmpty()) return;
        var predicted = target.at(elapsed);
        var friendly = launcher.at(elapsed);
        double best = 1, nearest = 1, range = 0;
        Vec3 fix = null, home = null;
        for (var echo : in.activeSonarReturns()) {
            if (!Double.isFinite(echo.estimatedDepth())
                    || echo.classification() == SonarContact.Classification.TORPEDO) continue;
            var point = project(here, echo);
            // Keep tracking the launcher even when the target disappears behind
            // land. Its echo can fall well inside a stale target's search gate.
            double tolerance = 55 + 0.12 * echo.range();
            double error = predicted.distanceTo(point) / (tolerance + 23 * target.age(elapsed));
            double own = friendly.distanceTo(point) / (tolerance + 23 * launcher.age(elapsed));
            if (own < error && own < 1) {
                if (own < nearest) {
                    nearest = own;
                    home = point;
                }
            } else if (error < best) {
                best = error;
                fix = point;
                range = echo.range();
            }
        }
        if (home != null) launcher.observe(home, here.distanceTo(home), elapsed, true);
        if (fix != null) {
            boolean fresh = acquired && target.age(elapsed) < 1.6;
            target.observe(fix, range, elapsed, true);
            if (anticipateTurn) estimateTurn(target.velocity(), fresh);
            acquired = true;
        }
    }

    // With a one-second ping interval the smoothed velocity lags the
    // current one by about eight seconds. Use their cross product to
    // estimate signed yaw rate, restarting whenever the echoes lapse.
    private void estimateTurn(Vec3 v, boolean fresh) {
        if (!fresh) {
            smoothedVelocity = v;
            turnRate = 0;
            return;
        }
        double rate = (v.x() * smoothedVelocity.y() - v.y() * smoothedVelocity.x())
                / (8 * Math.max(80, v.x() * v.x() + v.y() * v.y()));
        turnRate += 0.4 * (Math.clamp(rate, -0.08, 0.08) - turnRate);
        smoothedVelocity = smoothedVelocity.add(v.subtract(smoothedVelocity).scale(0.125));
    }

    // Follow the predicted turn rather than a straight ray. An island
    // cannot be cleared by the planes, so test alternate horizontal routes
    // in order of increasing deflection, preferring the side already taken.
    private double passage(TorpedoInput in, double turn, double distance, Vec3 drift) {
        if (distance < 170) return 0;
        double horizon = Math.min(1500, distance);
        double best = Double.POSITIVE_INFINITY, offset = 0;
        Pose pose = in.self();
        for (int i = 0; i <= 20; i++) {
            double shift = ((i + 1) / 2) * (i % 2 == 1 ? 0.18 : -0.18);
            double cost = Math.abs(shift) + 0.42 * Math.abs(shift - detour);
            if (cost >= best) continue;
            double x = pose.position().x(), y = pose.position().y();
            double h = pose.heading(), rate = in.velocity().angular().z();
            double course = h + turn + shift;
            for (double d = 0; d < horizon; d += 44) {
                double command = steer(wrap(course - h), rate, 10, 1);
                double next = rate + 0.181 * (0.188 * command - rate);
                h += (next + rate) * 0.5;
                double dx = Math.sin(h), dy = Math.cos(h);
                h += (next + rate) * 0.5;
                rate = next;
                x += 44 * dx + 2 * drift.x();
                y += 44 * dy + 2 * drift.y();
                double width = 8 + 0.038 * d;
                double floor = Math.max(terrain.elevationAt(x, y),
                        Math.max(terrain.elevationAt(x + dy * width, y - dx * width),
                                terrain.elevationAt(x - dy * width, y + dx * width)));
                if (floor > -6) {
                    cost += 10 + (horizon - d) / 40;
                    break;
                }
            }
            if (cost < best) {
                best = cost;
                offset = shift;
                if (i == 0 && best < 1) break;
            }
        }
        return offset;
    }

    private double clearance(Pose pose, double turn, double distance) {
        Vec3 p = pose.position();
        double lower = -1;
        for (double d = 15; d < Math.min(550, distance); d += 15) {
            double h = pose.heading() + Math.clamp(turn * 0.55, -d / 600, d / 600);
            double floor = terrain.elevationAt(p.x() + d * Math.sin(h), p.y() + d * Math.cos(h));
            double z = Math.min(-1, floor + 8);
            lower = Math.max(lower, Math.atan2(z - p.z(), Math.max(30, d - 65)));
        }
        return lower;
    }

    private static double steer(double error, double rate, double tau, double cruise) {
        double fast = fin(error, rate, tau);
        double gentle = Math.clamp(1.1 * error - 5 * rate, -0.66, 0.66);
        double blend = cruise * Math.clamp(1.5 - 2.5 * Math.abs(error), 0, 1);
        return fast + blend * (gentle - fast);
    }

    // Under full counter-rudder the angular rate decays exponentially toward -peak.
    // Brake by the integrated rotation up to the zero crossing, plus actuator lag.
    static double fin(double error, double rate, double tau) {
        double peak = 0.124;
        double speed = Math.abs(rate);
        double stop = tau * (speed - peak * Math.log1p(speed / peak)) + 0.65 * speed;
        double residual = error - Math.copySign(stop, rate);
        return Math.clamp(6.0 * residual - 3.0 * rate, -0.66, 0.66);
    }
}
