package ai.openai.astra63;

import se.hirt.searobots.api.SonarContact;
import se.hirt.searobots.api.Vec3;

/** Fits ground motion to recent active fixes. Contract the window as the sonar range improves. */
final class Track {
    static final double COAST_SECONDS = 45;
    private record Fix(double time, Vec3 point, double sigma) {}

    private final Fix[] samples = new Fix[36];
    private int count, next;
    private Vec3 position;
    private Vec3 motion = Vec3.ZERO;
    private double epoch;

    Track(Vec3 point, Vec3 velocity, double time) {
        position = point;
        motion = velocity;
        epoch = time;
    }

    static Vec3 project(Vec3 observer, SonarContact echo) {
        double dz = Math.clamp(echo.estimatedDepth() - observer.z(), -echo.range(), echo.range());
        double horizontal = Math.sqrt(Math.max(0, echo.range() * echo.range() - dz * dz));
        return observer.add(new Vec3(horizontal * Math.sin(echo.bearing()), horizontal * Math.cos(echo.bearing()), dz));
    }

    void observe(Vec3 point, double range, double time, boolean seeker) {
        double window = seeker ? Math.clamp(2.8 + range * 0.012, 3.5, 27) : Math.clamp(range * 0.017, 16, 44);
        if (time - epoch > window) count = 0;
        double sigma = Math.max(1, range * 0.02);
        samples[next] = new Fix(time, point, sigma);
        next = (next + 1) % samples.length;
        count = Math.min(samples.length, count + 1);

        // Normal equations for a line in each dimension, with t=0 at this ping.
        double weight = 0, wt = 0, wtt = 0;
        Vec3 sum = Vec3.ZERO, trend = Vec3.ZERO;
        for (int n = 1; n <= count; n++) {
            var fix = samples[(next + samples.length - n) % samples.length];
            double dt = fix.time - time;
            if (dt < -window) break;
            double w = 1 / (sigma * sigma + fix.sigma * fix.sigma);
            weight += w;
            wt += w * dt;
            wtt += w * dt * dt;
            var offset = fix.point.subtract(point);
            sum = sum.add(offset.scale(w));
            trend = trend.add(offset.scale(w * dt));
        }
        double variance = wtt - wt * wt / weight;
        if (variance > 0.000001) {
            Vec3 slope = trend.subtract(sum.scale(wt / weight));
            // Regularize short, noisy baselines toward the last velocity estimate.
            double prior = 0.016;
            motion = slope.add(motion.scale(prior)).scale(1 / (variance + prior));
            motion = new Vec3(motion.x(), motion.y(), Math.clamp(motion.z(), -5, 5));
            if (motion.length() > 16.5) motion = motion.scale(16.5 / motion.length());
        }
        position = point.add(sum.subtract(motion.scale(wt)).scale(1 / weight));
        epoch = time;
    }

    Vec3 at(double time) {
        return position.add(motion.scale(Math.min(COAST_SECONDS, time - epoch)));
    }

    double age(double time) {
        return time - epoch;
    }

    Vec3 velocity() {
        return motion;
    }

    static double bearing(Vec3 from, Vec3 to) {
        return Math.atan2(to.x() - from.x(), to.y() - from.y());
    }

    static double wrap(double angle) {
        return Math.atan2(Math.sin(angle), Math.cos(angle));
    }

    static double intercept(Vec3 delta, Vec3 velocity, double speed) {
        double a = speed * speed - velocity.lengthSquared();
        double b = delta.dot(velocity);
        if (a < 1) return delta.length() / speed;
        return (b + Math.sqrt(b * b + a * delta.lengthSquared())) / a;
    }
}
