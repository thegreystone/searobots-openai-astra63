package ai.openai.astra63;

import se.hirt.searobots.api.*;

import static ai.openai.astra63.Track.*;

/** Independent active seeker with a moving acquisition gate and inertia-aware fin control. */
public final class AstraTorpedo implements TorpedoController {
    private TerrainMap terrain;
    private Track target;
    private double elapsed;
    private double safePitch;
    private double nextScan;
    private double lastRange;
    private boolean acquired;

    @Override
    public void onLaunch(TorpedoLaunchContext context) {
        terrain = context.terrain();
        var mission = Mission.decode(context.missionData());
        // The tube opens and ejects the weapon over roughly three seconds.
        target = new Track(mission.position(), mission.velocity(), -3);
        elapsed = nextScan = 0;
        acquired = false;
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
        var relative = target.velocity().subtract(drift);
        double speed = Math.max(18, in.speed());
        double lead = Math.min(75, intercept(mark.subtract(here), relative, speed));
        Vec3 aim = mark.add(relative.scale(lead));
        double depth = Math.clamp(mark.z() + relative.z() * Math.min(lead, 8), -450, -1);
        double horizontal = here.horizontalDistanceTo(aim);
        double yawError = wrap(bearing(here, aim) - pose.heading());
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
        boolean turn = Math.abs(yawError) > 1.25 && distance < 800 && in.speed() > 9;
        out.setThrottle(turn ? 0 : 1);
        out.publishTarget(aim.x(), aim.y(), depth);

        // A grazing pass outside the proximity fuse can still do useful damage.
        if (acquired && elapsed > 7 && target.age(elapsed) < 1.3 && distance < 33 && distance > lastRange) {
            out.detonate();
        }
        lastRange = distance;
    }

    private void update(TorpedoInput in, Vec3 here) {
        var predicted = target.at(elapsed);
        double best = Double.MAX_VALUE;
        SonarContact chosen = null;
        Vec3 fix = null;
        for (var echo : in.activeSonarReturns()) {
            if (!Double.isFinite(echo.estimatedDepth())) continue;
            var point = project(here, echo);
            double error = predicted.distanceTo(point);
            // The launcher's echo is usually much closer than the intended target.
            // Compare against predicted position, widening the gate during sonar gaps.
            double gate = 55 + 0.12 * echo.range() + 23 * target.age(elapsed);
            if (error < gate && error < best) {
                best = error;
                chosen = echo;
                fix = point;
            }
        }
        if (chosen != null) {
            target.observe(fix, chosen.range(), elapsed, true);
            acquired = true;
        }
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
