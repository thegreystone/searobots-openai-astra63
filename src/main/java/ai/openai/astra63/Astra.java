package ai.openai.astra63;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import se.hirt.searobots.api.*;

import static ai.openai.astra63.Track.*;

/** Active search, staggered attacks and a high-speed withdrawal after each salvo. */
public final class Astra implements SubmarineController {
    private final ArrayDeque<StrategicWaypoint> objectives = new ArrayDeque<>();
    private Helm helm;
    private BattleArea area;
    private Track contact;
    private Vec3 patrol;
    private double searchAngle, patrolDeadline;
    private Search search;
    private double lastShot, withdrawUntil;
    private int salvo, fired, burst;
    private boolean outranSalvo, hit, possibleHit, fastEscape, closeStart;
    private double lastInbound;

    private List<Vec3> weapons;
    private Vec3 lastObserver, launchEstimate;
    private double threatUntil, threatBearing, threatRange;
    private double breakUntil, breakCourse;

    @Override public String name() { return "OpenAI Astra 6.3"; }
    @Override public String shortName() { return "A3"; }
    @Override public TorpedoController createTorpedoController() { return new AstraTorpedo(); }

    @Override
    public void onMatchStart(MatchContext context) {
        helm = new Helm(context);
        area = context.config().battleArea();
        contact = null;
        lastShot = -1000;
        lastObserver = Vec3.ZERO;
        launchEstimate = null;
        fired = 0;
        breakUntil = breakCourse = 0;
        withdrawUntil = threatUntil = threatBearing = searchAngle = 0;
        salvo = burst = 0;
        outranSalvo = hit = possibleHit = fastEscape = closeStart = false;
        lastInbound = -1000;
        patrol = null;
        patrolDeadline = 650;
        search = new Search(context);
        weapons = List.of();
        objectives.clear();
    }

    @Override
    public void setObjectives(List<StrategicWaypoint> points) {
        objectives.clear();
        objectives.addAll(points);
    }

    @Override
    public void onTick(SubmarineInput in, SubmarineOutput out) {
        double now = in.tick() * in.deltaTimeSeconds();
        var state = in.self();
        var here = state.pose().position();
        if (in.activeSonarCooldownTicks() == 0) out.activeSonarPing();
        listen(in, here, now);
        earlyWarning(in, here, now);
        for (var blast : in.explosionEvents()) {
            if (!blast.ownTorpedo() || blast.rangeMetres() <= 200) continue;
            if (!blast.submarineHit()) {
                // A manual blast need not trip the proximity fuse. Compare
                // its range and bearing with the recent track before
                // assuming a grazing pass might have slowed the target.
                if (contact != null && contact.age(now) < 12 && now - lastShot < 225) {
                    var mark = contact.at(now);
                    double r = blast.rangeMetres();
                    double miss = Math.hypot(r - here.distanceTo(mark),
                            r * wrap(blast.bearing() - bearing(here, mark)));
                    if (miss < 55 + 0.035 * r) possibleHit = true;
                }
                continue;
            }
            hit = true;
            // The explosion locates a hull even across an intervening ridge.
            // Discard the pre-impact velocity but keep a recent active fix.
            if (contact == null || contact.age(now) > 12) {
                double z = contact == null ? -70 : Math.clamp(contact.at(now).z(), -250, -10);
                double dz = z - here.z();
                double r = Math.sqrt(Math.max(0, blast.rangeMetres() * blast.rangeMetres() - dz * dz));
                Vec3 fix = here.add(new Vec3(r * Math.sin(blast.bearing()), r * Math.cos(blast.bearing()), dz));
                contact = new Track(fix, Vec3.ZERO, now);
            }
        }

        double speed = 15, depth = -30;
        Purpose purpose;
        Vec3 goal;
        while (!objectives.isEmpty() && arrived(here, objectives.getFirst())) objectives.removeFirst();
        if (!objectives.isEmpty()) {
            var point = objectives.getFirst();
            goal = new Vec3(point.x(), point.y(), point.preferredDepth());
            depth = goal.z();
            if (point.targetSpeed() > 0) speed = point.targetSpeed();
            purpose = point.purpose();
        } else {
            if (contact == null && now < threatUntil && state.torpedoesRemaining() > 0) {
                counterAmbush(now, state, out);
            }
            Vec3 mark = engage(now, state, out);
            if (now < threatUntil || now < breakUntil || (mark != null
                    && (now < withdrawUntil || now - lastShot < 50))) {
                double away = now < breakUntil ? breakCourse
                        : (now < threatUntil ? threatBearing : bearing(here, mark)) + Math.PI;
                if (now >= breakUntil) {
                    double range = now < threatUntil ? threatRange : here.distanceTo(mark);
                    away = helm.escape(in, now, away, range);
                }
                goal = here.add(new Vec3(1300 * Math.sin(away), 1300 * Math.cos(away), 0));
                purpose = Purpose.EVADE;
                depth = now < breakUntil ? -145 : -35;
            } else if (mark != null && contact != null) {
                double lead = 50;
                // With empty tubes, close to the hull of a damaged boat.
                // A long lead at short range just circles around the contact.
                if (state.torpedoesRemaining() == 0 && state.hp() > 350
                        && contact.age(now) < 10 && here.distanceTo(mark) < 900) {
                    Vec3 drift = in.groundVelocity().subtract(state.velocity().linear());
                    double eta = intercept(mark.subtract(here), contact.velocity().subtract(drift), speed);
                    lead = Math.clamp(eta - 2, 0, 30);
                    depth = Math.clamp(mark.z(), -200, -8);
                }
                goal = mark.add(contact.velocity().scale(lead));
                purpose = Purpose.INTERCEPT;
            } else {
                // A missed salvo may drive a boat deep into a bay. Resume
                // covering unseen water on long searches after combat.
                // A damaged boat needs longer to finish a patrol leg.
                double interval = state.hp() < 700 ? 1800 : 900;
                boolean survey = fired == 0 || now - lastShot > interval;
                if (survey) search.survey(here, now);
                // A damaged boat cannot get far behind cover. On losing
                // the track, search its last position before heading home.
                if (hit && contact != null && contact.age(now) >= 170) {
                    Vec3 fix = contact.at(now);
                    double distance = here.horizontalDistanceTo(fix);
                    if (distance > 1000 && area.distanceToBoundary(fix.x(), fix.y()) > 120
                            && in.environment().terrain().elevationAt(fix.x(), fix.y()) < -32) {
                        patrol = fix;
                        patrolDeadline = now + distance / 12 + 105;
                    }
                    contact = null;
                }
                if (patrol == null) patrol = Vec3.ZERO;
                if (here.horizontalDistanceTo(patrol) < 600 || now > patrolDeadline) {
                    // Sweep different sectors. Skip land and replace an unreachable goal.
                    if (now > 1400 && survey) {
                        helm.coastalChart();
                        patrol = search.choose(here, now);
                        patrolDeadline = now + Math.clamp(here.horizontalDistanceTo(patrol) / 10 + 230, 480, 1000);
                    } else {
                        double radius = area.extent() * 0.55;
                        for (int i = 0; i < 16; i++) {
                            searchAngle += 2.4;
                            patrol = new Vec3(radius * Math.sin(searchAngle), radius * Math.cos(searchAngle), depth);
                            if (in.environment().terrain().elevationAt(patrol.x(), patrol.y()) < -140
                                    && area.contains(patrol.x(), patrol.y())) break;
                        }
                        patrolDeadline = now + 720;
                    }
                }
                goal = helm.passage(here, patrol, now);
                purpose = Purpose.PATROL;
            }
        }
        out.setStatus(purpose.name());
        out.publishStrategicWaypoint(new Waypoint(goal.x(), goal.y(), depth, true), purpose);
        helm.steer(in, out, now, bearing(here, goal), depth, speed);
    }

    private boolean arrived(Vec3 p, StrategicWaypoint point) {
        return Math.hypot(p.x() - point.x(), p.y() - point.y()) <= point.arrivalRadius();
    }

    private Vec3 engage(double now, SubmarineState state, SubmarineOutput out) {
        if (contact == null || contact.age(now) >= 170) return null;
        var mark = contact.at(now);
        var delta = mark.subtract(state.pose().position());
        double range = delta.length();
        if (range < 1) return mark;
        var v = contact.velocity();
        double age = contact.age(now);
        out.publishContactEstimate(new ContactEstimate(mark.x(), mark.y(), 0.95, 1,
                0.03 * range + age * 10, Math.atan2(v.x(), v.y()), v.length(), "Contact"));
        if (age < 9 && state.torpedoesRemaining() > 0) {
            double opening = v.dot(delta) / range;
            // Only conserve ammunition after a long, unsuccessful exchange.
            // High speed by itself is also common during a successful attack.
            if (fired > 0 && now - lastShot < 300 && lastInbound > lastShot - 40
                    && range > 7100 && opening > 10 && state.hp() > 900) outranSalvo = true;
            // A runner can also escape without firing. Repeated long
            // pursuits make a distant countershot with our last pair risky.
            if (fired >= 4 && now - lastShot > 90 && now - lastShot < 265
                    && range > 4900 && opening > 8) fastEscape = true;
            // Pursue a running contact before it has room to turn back on us.
            if (now - lastShot > 55 && opening > 7 && now > threatUntil + 25) withdrawUntil = 0;
            attack(now, state, mark, range, out);
        } else if (age > 16 && range > 950 && state.torpedoesRemaining() >= 4
                && now - lastShot > 320 && now >= threatUntil) {
            Vec3 aim = mark;
            // A damaged boat is slow to clear a shoal. Avoid starting a
            // long blind pursuit until there is water above the tubes.
            boolean deep = state.pose().position().z() < -12;
            boolean probe = (age < 90 && range < 2800) ||
                    ((deep || state.hp() >= 700) && age < 130 && range < 3400 && v.length() < 11);
            // A hit followed by a slow track makes the last fix useful
            // even when the next approach is hidden behind a headland.
            if ((hit || possibleHit) && state.hp() >= 700 && v.length() < 8 && range < 3950) probe = true;
            // A fast bow-on target can cover a kilometre in a sonar shadow.
            // Let a single seeker check farther along that course.
            if (!probe && age > COAST_SECONDS && v.dot(delta) < -9 * range) {
                aim = mark.add(v.scale(Math.min(90, age - COAST_SECONDS)));
                double estimate = aim.distanceTo(state.pose().position());
                probe = estimate > 1100 && estimate < 3300;
            }
            if (probe && Math.abs(wrap(bearing(state.pose().position(), aim) - state.pose().heading())) < 1.2) {
                salvo = 0;
                burst = 1;
                launch(now, state, aim, v.scale(Math.max(0, 1 - age / 60)), out);
            }
        }
        if (age > 25 && range < 300) contact = null;
        return mark;
    }

    // A pair of weapons arriving before the first hull echo gives us a
    // direction to search. Aim the seekers behind the lead weapon without
    // promoting this rough estimate to a sonar track.
    private void counterAmbush(double now, SubmarineState state, SubmarineOutput out) {
        if (fired == 0 && weapons.size() >= 2 && threatRange < 2400) {
            var here = state.pose().position();
            double range = threatRange + 560;
            launchEstimate = new Vec3(here.x() + range * Math.sin(threatBearing),
                    here.y() + range * Math.cos(threatBearing), -85);
            burst = 2;
            launch(now, state, launchEstimate, Vec3.ZERO, out);
        } else if (fired == 1 && launchEstimate != null && now - lastShot >= 8 && now - lastShot < 15) {
            launch(now, state, launchEstimate, Vec3.ZERO, out);
        }
    }

    private void earlyWarning(SubmarineInput in, Vec3 here, double now) {
        if (now < threatUntil) return;
        if (contact == null) {
            if (fired == 0) {
                for (var echo : in.activeSonarReturns()) {
                    if (echo.classification() == SonarContact.Classification.TORPEDO && echo.range() < 3000) {
                        threatBearing = echo.bearing();
                        threatRange = echo.range();
                        threatUntil = now + 28;
                        lastInbound = now;
                        break;
                    }
                }
            }
            return;
        }
        if (contact.age(now) > 15) return;
        if (fired == 0) {
            // The first weapon echo must be hostile. If turning to bring
            // the bow to bear would take too long, turn away immediately.
            if (now < 70 && !weapons.isEmpty() && contact.age(now) < 9) {
                var target = contact.at(now);
                double from = bearing(here, target);
                double distance = here.distanceTo(target);
                if (distance < 4200 && Math.abs(wrap(from - in.self().pose().heading())) > 1.55) {
                    lastInbound = now;
                    threatBearing = from;
                    threatRange = distance;
                    threatUntil = now + 28;
                }
            }
            return;
        }
        // After our weapons run out of fuel, a seeker ping on the
        // tracked boat's bearing also gives us a head start on the turn.
        if (now - lastShot < 315 || in.sonarContacts().isEmpty()) return;
        var mark = contact.at(now);
        double range = here.distanceTo(mark);
        if (range < 2100 || range > 4300) return;
        for (var sound : in.sonarContacts()) {
            if (sound.classification() == SonarContact.Classification.TORPEDO
                    && sound.signalExcess() > 45 && Math.abs(wrap(sound.bearing() - bearing(here, mark))) < 0.18) {
                lastInbound = now;
                threatBearing = sound.bearing();
                threatRange = range;
                threatUntil = now + 28;
                return;
            }
        }
    }

    private void listen(SubmarineInput in, Vec3 here, double now) {
        if (in.activeSonarReturns().isEmpty()) return;
        double nearest = 3400;
        var current = new ArrayList<Vec3>();
        for (var echo : in.activeSonarReturns()) {
            if (!Double.isFinite(echo.estimatedDepth())) continue;
            var point = project(here, echo);
            if (echo.classification() == SonarContact.Classification.TORPEDO) {
                current.add(point);
                if (echo.range() >= nearest) continue;
                // Echoes have no IDs. Require plausible displacement and decreasing
                // slant range from the two observer positions to identify a threat.
                for (var previous : weapons) {
                    double displacement = previous.distanceTo(point);
                    if (displacement < 160 + 0.06 * echo.range()
                            && previous.distanceTo(lastObserver) > echo.range() + 22) {
                        threatBearing = echo.bearing();
                        threatUntil = now + 18;
                        threatRange = nearest = echo.range();
                        break;
                    }
                }
            } else if (echo.classification() != SonarContact.Classification.UNKNOWN) {
                // A nearby boat reappearing after a long gap can be on a
                // completely different course. Don't defer a close shot
                // based on a stale estimate that it is still running away.
                if (contact == null || (contact.age(now) > 90 && echo.range() < 3000)) {
                    contact = new Track(point, Vec3.ZERO, now);
                }
                contact.observe(point, echo.range(), now, false);
            }
        }
        if (nearest > 700 && nearest < 3200) {
            // Two departing weapons can resemble one approaching echo.
            // Require the closest contact in the group to be closing too.
            double previousRange = Double.POSITIVE_INFINITY;
            for (var point : weapons) previousRange = Math.min(previousRange, point.distanceTo(lastObserver));
            if (previousRange > nearest + 22) lastInbound = now;
        }
        // Allow our weapons to clear before breaking. After a pair, a
        // late arrival may be running out of fuel. Keep sprinting longer.
        double sinceLaunch = now - lastShot;
        boolean opening = fired == 3 && burst == 3
                || fired == 2 && burst == 2 && closeStart && sinceLaunch < 185;
        boolean breakEarly = (opening && sinceLaunch > 50
                || in.self().torpedoesRemaining() == 0 && sinceLaunch > 55)
                && sinceLaunch < 255 && in.self().surgeSpeed() > 12;
        // Skimming a shoal often prevents a dive. Save the turn for
        // the final approach if the helm has brought us near the surface.
        double trigger = breakEarly && here.z() < -27 ? 460 : 250;
        if (nearest < trigger && now >= breakUntil && now - lastShot > 40) {
            var state = in.self();
            double side = wrap(state.pose().heading() - threatBearing);
            breakCourse = state.pose().heading() + Math.copySign(2.7, side);
            breakUntil = now + 45;
        }
        lastObserver = here;
        weapons = current;
    }

    private void attack(double now, SubmarineState state, Vec3 mark, double range, SubmarineOutput out) {
        Vec3 here = state.pose().position();
        double heading = bearing(here, mark);
        double angle = Math.abs(wrap(heading - state.pose().heading()));
        if (now - lastShot > 65) salvo = 0;
        // Leave a fuel reserve for the chase, even when counterfiring.
        double launchRange = 3720 - 320 * (fired / 2);
        Vec3 v = contact.velocity();
        // Save later pairs if the target can keep running straight past the fuel horizon.
        if (salvo == 0 && fired >= 2 && now >= threatUntil) {
            double closing = -v.dot(mark.subtract(here)) / range;
            double room = area.distanceToBoundary(mark.x(), mark.y());
            double allowance = Math.clamp((2000 - room) * 0.5, 0, 550);
            double viable = 2790 + 55 * Math.clamp(closing, -8, 12) + allowance;
            // Do not close straight into a possible counter-salvo while
            // the target has slowed and we still have a reserve.
            if (state.torpedoesRemaining() >= 5 && now - lastShot > 300 && now - lastShot < 500
                    && v.length() < 10) {
                viable = Math.max(viable, 3250);
            }
            launchRange = Math.min(launchRange, viable);
            double travel = intercept(mark.subtract(here), v, 22);
            var coast = mark.add(v.scale(175));
            if (travel > 235 && area.distanceToBoundary(coast.x(), coast.y()) > 450) return;
        }
        if (outranSalvo && state.torpedoesRemaining() <= 3) {
            // A straight stern chase gains about 8 m/s over 240 seconds.
            // When healthy, survive another pass to get inside that range.
            launchRange = Math.min(launchRange, state.hp() > 900 ? 1840 : 2250);
        }
        // Closing further helps the final pair against a long stern chase.
        // Counter earlier against a cornered boat or one that hasn't escaped a long chase.
        if (state.torpedoesRemaining() <= 2 && state.hp() > 900
                && (now >= threatUntil || fastEscape) && area.distanceToBoundary(mark.x(), mark.y()) > 1000) {
            launchRange = Math.min(launchRange, 2050);
        }
        // A grazing pass might have reduced the speed of a boat that
        // previously outran our torpedoes. Allow a mid-range follow-up.
        if (possibleHit && outranSalvo && state.torpedoesRemaining() <= 3 && now - lastShot > 100) {
            launchRange = Math.max(launchRange, 2970);
        }
        // A proximity hit usually cuts the target's top speed nearly in half.
        if (hit && now - lastShot > 100) {
            // With a confirmed hit, use the remaining endurance for an
            // early finish if the target has little room or speed to escape.
            double room = area.distanceToBoundary(mark.x(), mark.y());
            launchRange = room < 1800 || v.length() < 6 ? 4020 : 3500;
        }
        // Damage slows our escape. Attack from farther away when the
        // other boat is also too slow for a long chase.
        if (state.hp() < 700 && v.length() < 10) launchRange = Math.max(launchRange, 3150);
        if (salvo > 0) launchRange = 4100;
        double maxAngle = range < 3200 || salvo > 0 ? 2.45 : 1.55;
        if (range > launchRange || range < 180 || angle > maxAngle) return;
        double interval = burst == 3 ? 5.5 : 8;
        // With no immediate threat, stagger the last triple against
        // a fast retreat so a single turn is less likely to beat all three.
        if (salvo == 1 && burst == 3 && outranSalvo && state.torpedoesRemaining() == 2
                && now >= threatUntil) interval = 12;
        if (now - lastShot < interval) return;
        if (now < withdrawUntil) {
            // A nearby hull can come into view just after our first blind
            // shot. Complete the pair while the bow still faces the contact.
            if (fired == 1 && burst == 1 && now - lastShot < 35 && range < 2750 && angle < 1.4) {
                launch(now, state, mark, v, out);
            }
            return;
        }
        // One weapon can force a fast boat to turn away. Keep enough
        // for a close salvo when it next turns in to attack.
        if (salvo == 0) {
            boolean probe = outranSalvo && range > 3000;
            if (fired == 0) closeStart = range < 2650;
            burst = range < 2300 ? 3 : probe ? 1 : 2;
        }
        launch(now, state, mark, v, out);
    }

    private void launch(double now, SubmarineState state, Vec3 mark, Vec3 v, SubmarineOutput out) {
        double heading = bearing(state.pose().position(), mark);
        out.publishFiringSolution(new FiringSolution(mark.x(), mark.y(), Math.atan2(v.x(), v.y()), v.length(), 0.9));
        var mission = new Mission(mark, v, state.torpedoesRemaining() <= 3 && (outranSalvo || fastEscape));
        out.launchTorpedo(new TorpedoLaunchCommand(heading, 0, 5, mission.encode()));
        lastShot = now;
        salvo++;
        fired++;
        if (salvo == burst || state.torpedoesRemaining() == 1) {
            withdrawUntil = now + 165;
            salvo = 0;
        }
    }
}
