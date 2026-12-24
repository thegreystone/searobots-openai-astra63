package ai.openai.astra63;

import java.io.OutputStream;
import java.io.PrintStream;
import java.util.List;
import java.util.Locale;
import java.util.SplittableRandom;
import java.util.concurrent.Executors;

import se.hirt.searobots.api.*;
import se.hirt.searobots.engine.*;

/** Parallel, replay-free test bench. Only match results and physical events leave the simulation. */
public final class Trials implements SimulationListener {
    private final int slot;
    private final boolean detail;
    private final StringBuilder events = new StringBuilder();
    private int ammo = 8, otherAmmo = 8, hp = 1000, otherHp = 1000;
    private double nearest = Double.MAX_VALUE;

    private Trials(int slot, boolean detail) {
        this.slot = slot;
        this.detail = detail;
    }

    @Override
    public void onTick(long tick, List<SubmarineSnapshot> subs, List<TorpedoSnapshot> weapons) {
        var a = subs.get(slot);
        var b = subs.get(1 - slot);
        boolean event = hp != a.hp() || otherHp != b.hp() || ammo != a.torpedoesRemaining()
                || otherAmmo != b.torpedoesRemaining();
        hp = a.hp();
        otherHp = b.hp();
        ammo = a.torpedoesRemaining();
        otherAmmo = b.torpedoesRemaining();
        if (tick % 50 == 0 || event) {
            double range = a.pose().position().distanceTo(b.pose().position());
            nearest = Math.min(nearest, range);
            if (detail && (event || tick % 1500 == 0)) {
                events.append(String.format(Locale.ROOT, "%5ds %4.0fm  %s  %s", tick / 50, range, describe(a), describe(b)));
                for (var w : weapons) {
                    boolean ours = w.ownerId() == a.id();
                    var target = ours ? b : a;
                    double d = w.pose().position().distanceTo(target.pose().position());
                    events.append(String.format(Locale.ROOT, " %s%d:%4.0f", ours ? "+" : "-", w.id() - 1000, d));
                }
                events.append('\n');
            }
        }
    }

    private String describe(SubmarineSnapshot sub) {
        var p = sub.pose().position();
        return String.format(Locale.ROOT, "%4dhp %d (%5.0f,%5.0f,%4.0f) %3.0fdeg %2.0fm/s", sub.hp(),
                sub.torpedoesRemaining(), p.x(), p.y(), p.z(), Math.toDegrees(sub.pose().heading()), sub.speed());
    }

    @Override
    public void onMatchEnd() {}

    private void play(PrintStream log, String opponent, int game, long seed, int minutes) {
        var enemy = ControllerLoader.resolve(opponent);
        var world = new WorldGenerator().generate(MatchConfig.withDefaults(seed).withMatchDurationTicks(minutes * 3000));
        var sim = new SimulationLoop();
        sim.setSpeedMultiplier(1e9);
        sim.setControllerLimits(SimulationLoop.ControllerLimits.leagueDefaults());
        var rival = enemy.factory().get();
        sim.run(world, slot == 0 ? List.of(new Astra(), rival) : List.of(rival, new Astra()),
                List.of(VehicleConfig.submarine(), VehicleConfig.submarine()), this);
        var result = sim.matchOutcome();
        var us = result.controllers().get(slot);
        var them = result.controllers().get(1 - slot);
        boolean alive = us.hp() > 0 && !us.forfeited(), otherAlive = them.hp() > 0 && !them.forfeited();
        String outcome = alive == otherAlive ? "D" : alive ? "W" : "L";
        log.printf(Locale.ROOT, "%s%-7s %2d %016x %d %s %5ds hp %4d %4d shots %d %d min %4.0f cpu %4d%s%s%n",
                events, opponent, game, seed, slot, outcome, result.tick() / 50, us.hp(), them.hp(),
                us.torpedoesFired(), them.torpedoesFired(), nearest, us.cpuNanos() / 1_000_000,
                us.forfeited() ? " FORFEIT " + us.forfeitReason() : "", them.forfeited() ? " rival-forfeit" : "");
    }

    public static void main(String[] args) throws Exception {
        // Args: master seed in hex, games per opponent, threads, minutes, names, optional zero-based game to trace.
        var log = System.out;
        var originalErr = System.err;
        var random = new SplittableRandom(Long.parseUnsignedLong(args[0], 16));
        int games = Integer.parseInt(args[1]), minutes = Integer.parseInt(args[3]);
        int trace = args.length > 5 ? Integer.parseInt(args[5]) : -1;
        try (var quiet = new PrintStream(OutputStream.nullOutputStream());
                var pool = Executors.newFixedThreadPool(Integer.parseInt(args[2]))) {
            System.setOut(quiet);
            System.setErr(quiet);
            var tasks = new java.util.ArrayList<java.util.concurrent.Future<?>>();
            for (int i = 0; i < games; i++) {
                int game = i;
                long seed = random.nextLong();
                if (trace >= 0 && trace != game) continue;
                for (String opponent : args[4].split(",")) {
                    tasks.add(pool.submit(() -> new Trials(game % 2, trace >= 0).play(log, opponent, game, seed, minutes)));
                }
            }
            for (var task : tasks) task.get();
        } finally {
            System.setOut(log);
            System.setErr(originalErr);
        }
    }
}
