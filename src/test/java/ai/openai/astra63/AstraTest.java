package ai.openai.astra63;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.ServiceLoader;
import org.junit.jupiter.api.Test;
import se.hirt.searobots.api.*;
import se.hirt.searobots.engine.LeaguePreflight;

import static org.junit.jupiter.api.Assertions.*;

class AstraTest {
    private static final TerrainMap SEA = new TerrainMap(new double[]{-500, -500, -500, -500},
            2, 2, -7000, -7000, 14000);
    private static final MatchContext WORLD = new MatchContext(MatchConfig.withDefaults(7), SEA,
            List.of(), new CurrentField(List.of()));

    @Test
    void compilesAgainstApiAlone() throws IOException {
        var report = LeaguePreflight.check(Path.of("src/main/java"), Astra.class.getName(), false);
        assertTrue(report.passed(), report.errors().toString());
    }

    @Test
    void serviceRegistrationAndIndependentSeekers() {
        assertTrue(ServiceLoader.load(SubmarineController.class).stream().anyMatch(p -> p.type() == Astra.class));
        var sub = new Astra();
        assertEquals("A3", sub.shortName());
        assertInstanceOf(AstraTorpedo.class, sub.createTorpedoController());
        assertNotSame(sub.createTorpedoController(), sub.createTorpedoController());
    }

    @Test
    void slantRangeIsNotHorizontalRange() {
        var fix = Track.project(new Vec3(12, 9, -100), echo(Math.PI / 2, 100, -160));
        assertEquals(92, fix.x(), 1e-8);
        assertEquals(9, fix.y(), 1e-8);
        assertEquals(-160, fix.z());
        assertTrue(Double.isFinite(Track.project(Vec3.ZERO, echo(0, 30, -40)).length()));
    }

    @Test
    void recoversGroundMotionAndLimitsCoasting() {
        var track = new Track(Vec3.ZERO, Vec3.ZERO, 0);
        for (int i = 0; i < 80; i++) {
            track.observe(new Vec3(5 * i, -9 * i, -100), 500, i, true);
        }
        assertEquals(5, track.velocity().x(), 0.001);
        assertEquals(-9, track.velocity().y(), 0.001);
        assertEquals(400, track.at(80).x(), 0.001);
        assertEquals(track.at(124), track.at(1000));
    }

    @Test
    void solvesCrossingInterceptAndBrakesBeforeOvershoot() {
        assertEquals(10, Track.intercept(new Vec3(0, 200, 0), new Vec3(15, 0, 0), 25), 1e-9);
        assertEquals(0.1, Track.wrap(0.1 - 2 * Math.PI), 1e-9);
        assertTrue(AstraTorpedo.fin(0.08, 0.1, 10) < 0);
        assertTrue(AstraTorpedo.fin(0.08, 0, 10) > 0);
    }

    @Test
    void firesOnlyOnVesselEchoAndResetsBetweenMatches() {
        var sub = new Astra();
        var output = new Orders();
        sub.onMatchStart(WORLD);
        var torpedo = new SonarContact(0, 60, 2000, true, 20, 0.01, 40, 0, 1,
                Double.NaN, -80, SonarContact.Classification.TORPEDO);
        sub.onTick(new Sounding(0, List.of(torpedo)), output);
        assertNull(output.shot);
        var contact = new Sounding(1, List.of(echo(0, 2000, -80)));
        sub.onTick(contact, output);
        assertNotNull(output.shot);
        var mission = Mission.decode(output.shot.missionData());
        assertEquals(new Vec3(0, 2000, -80), mission.position());
        output.shot = null;
        sub.onTick(new Sounding(2, List.of()), output);
        assertNull(output.shot);
        sub.onMatchStart(WORLD);
        sub.onTick(contact, output);
        assertNotNull(output.shot);
    }

    @Test
    void sendsOneSeekerBeforeCrossingARecentSonarShadow() {
        var sub = new Astra();
        sub.onMatchStart(WORLD);
        var orders = new Orders();
        sub.onTick(new Sounding(0, List.of(echo(0, 3800, -80))), orders);
        sub.onTick(new Sounding(5200, List.of(), 8, -80, List.of(), 360), orders);
        assertNull(orders.shot);
        sub.onTick(new Sounding(5500, List.of(), 8, -80, List.of(), 460), orders);
        assertEquals(Purpose.EVADE, orders.purpose);
        assertEquals(new Vec3(0, 3800, -80), Mission.decode(orders.shot.missionData()).position());
        sub.onTick(new Sounding(6000, List.of(), 7, -80, List.of(), 610), orders);
        assertEquals(1, orders.shots);

        sub.onMatchStart(WORLD);
        sub.onTick(new Sounding(0, List.of(echo(0, 3800, -80))), orders);
        sub.onTick(new Sounding(7000, List.of(), 8, -80, List.of(), 1500), orders);
        assertEquals(1, orders.shots);
    }

    @Test
    void limitsLongBlindShotsOnADamagedBoatOverAShoal() {
        record Scenario(int depth, int hp, boolean probe) {}
        for (var s : List.of(new Scenario(-6, 350, false), new Scenario(-6, 950, true),
                new Scenario(-30, 350, true))) {
            var sub = new Astra();
            var orders = new Orders();
            sub.onMatchStart(WORLD);
            sub.onTick(new Sounding(0, List.of(echo(0, 3800, -80))), orders);
            sub.onTick(new Sounding(3000, List.of(), 8, s.depth(), List.of(), 700, List.of(), s.hp()), orders);
            assertEquals(s.probe() ? 1 : 0, orders.shots);
            sub.onTick(new Sounding(4400, List.of(), 8, s.depth(), List.of(), 1050, List.of(), s.hp()), orders);
            assertEquals(1, orders.shots);
        }
    }

    @Test
    void checksTheLastPositionOfAFastBoatOnlyFromCloseRange() {
        var sub = new Astra();
        var orders = new Orders();
        sub.onMatchStart(WORLD);
        for (int i = 0; i <= 12; i++) {
            sub.onTick(new Sounding(250 * i, List.of(echo(0, 3900 + 75 * i, -80))), orders);
        }
        sub.onTick(new Sounding(6000, List.of(), 8, -80, List.of(), 2350), orders);
        assertNull(orders.shot);
        sub.onTick(new Sounding(6500, List.of(), 8, -80, List.of(), 2900), orders);
        assertEquals(1, orders.shots);
    }

    @Test
    void checksForAHeadOnContactBeyondTheNormalProjectionWindow() {
        var sub = new Astra();
        var orders = new Orders();
        sub.onMatchStart(WORLD);
        for (int i = 0; i <= 12; i++) {
            sub.onTick(new Sounding(250 * i, List.of(echo(0, 7300 - 75 * i, -80))), orders);
        }
        assertNull(orders.shot);
        sub.onTick(new Sounding(9000, List.of(), 8, -80, List.of(), 1500), orders);
        assertEquals(1, orders.shots);
        var aim = Mission.decode(orders.shot.missionData());
        assertEquals(4600, aim.position().y(), 70);
        assertEquals(0, aim.velocity().length());
    }

    @Test
    void canCompleteTheOpeningPairAfterQuickConfirmation() {
        for (int range : List.of(2600, 3100)) {
            var sub = new Astra();
            var orders = new Orders();
            sub.onMatchStart(WORLD);
            sub.onTick(new Sounding(0, List.of(echo(0, 3800, -80))), orders);
            sub.onTick(new Sounding(5500, List.of(), 8, -80, List.of(), 460), orders);
            assertEquals(1, orders.shots);
            for (int i = 1; i <= 3; i++) {
                sub.onTick(new Sounding(5500 + 500 * i, List.of(echo(0, range, -80)),
                        8 - orders.shots, -80, List.of(), 460 + 150 * i), orders);
            }
            assertEquals(range == 2600 ? 2 : 1, orders.shots);
            assertEquals(Purpose.EVADE, orders.purpose);
        }
    }

    @Test
    void discardsOldMotionForCloseReacquisition() {
        var sub = new Astra();
        sub.onMatchStart(WORLD);
        var orders = new Orders();
        sub.onTick(new Sounding(0, List.of(echo(0, 3600, -80))), orders);
        sub.onTick(new Sounding(401, List.of(), 7), orders);
        for (int i = 0; i <= 12; i++) {
            sub.onTick(new Sounding(9000 + i * 250, List.of(echo(0, 5500 + i * 75, -80)), 6), orders);
        }
        assertEquals(2, orders.shots);
        sub.onTick(new Sounding(24500, List.of(echo(0, 2450, -80)), 6), orders);
        assertEquals(3, orders.shots);
        assertEquals(Vec3.ZERO, Mission.decode(orders.shot.missionData()).velocity());
    }

    @Test
    void aConfirmedBlastCanReplaceAStaleFixButNotAFreshOne() {
        for (boolean fresh : List.of(false, true)) {
            var sub = new Astra();
            var orders = new Orders();
            sub.onMatchStart(WORLD);
            sub.onTick(new Sounding(0, List.of(echo(0, 3600, -80))), orders);
            sub.onTick(new Sounding(401, List.of(), 7), orders);
            if (fresh) sub.onTick(new Sounding(9750, List.of(echo(0, 4200, -80)), 6), orders);
            var blast = new ExplosionEvent(0.25, 2900, true, 10, true);
            sub.onTick(new Sounding(10000, List.of(), 6, -80, List.of(), 0, List.of(blast)), orders);
            assertEquals(fresh ? 2 : 3, orders.shots);
            if (!fresh) {
                var fix = Mission.decode(orders.shot.missionData());
                assertEquals(2900 * Math.sin(0.25), fix.position().x(), 0.01);
                assertEquals(2900 * Math.cos(0.25), fix.position().y(), 0.01);
                assertEquals(Vec3.ZERO, fix.velocity());
            }
        }
    }

    @Test
    void allowsLongerFollowUpOnlyOnConfirmedTargetHit() {
        var sub = new Astra();
        for (var blast : List.of(
                new ExplosionEvent(0, 2400, true, 10, true),
                new ExplosionEvent(0, 2400, false, 11, true),
                new ExplosionEvent(0, 2400, true, 12, false),
                new ExplosionEvent(0, 35, true, 13, true))) {
            sub.onMatchStart(WORLD);
            var orders = new Orders();
            sub.onTick(new Sounding(0, List.of(echo(0, 3600, -80))), orders);
            sub.onTick(new Sounding(401, List.of(), 7), orders);
            assertEquals(2, orders.shots);
            sub.onTick(new Sounding(8500, List.of(), 6, -80, List.of(), 0, List.of(blast)), orders);
            sub.onTick(new Sounding(18000, List.of(echo(0, 3450, -80)), 6), orders);
            assertEquals(blast.torpedoId() == 10 ? 3 : 2, orders.shots);
        }
    }

    @Test
    void slowContactAfterAConfirmedHitPermitsAnExtendedFollowUp() {
        var sub = new Astra();
        var orders = new Orders();
        sub.onMatchStart(WORLD);
        sub.onTick(new Sounding(0, List.of(echo(0, 3600, -80))), orders);
        sub.onTick(new Sounding(401, List.of(), 7), orders);
        var blast = new ExplosionEvent(0, 4600, true, 10, true);
        sub.onTick(new Sounding(10000, List.of(), 6, -80, List.of(), 0, List.of(blast)), orders);
        assertEquals(2, orders.shots);
        sub.onTick(new Sounding(20000, List.of(echo(0, 3900, -80)), 6), orders);
        assertEquals(3, orders.shots);
    }

    @Test
    void startsTheDiveEarlierAtSpeedAfterACloseOpeningSalvo() {
        record Pursuit(long tick, double range, double speed, double depth, int ammo) implements SubmarineInput {
            @Override public double deltaTimeSeconds() { return 0.02; }
            @Override public SubmarineState self() {
                var velocity = new Velocity(new Vec3(0, speed, 0), Vec3.ZERO);
                return new SubmarineState(Pose.at(0, 0, depth, 0), velocity, 1000, ammo);
            }
            @Override public EnvironmentSnapshot environment() {
                return new EnvironmentSnapshot(SEA, List.of(), WORLD.currentField());
            }
            @Override public List<SonarContact> activeSonarReturns() {
                return List.of(new SonarContact(Math.PI, 60, range, true, 23, 0.01, 8, 0, 1,
                        Double.NaN, depth, SonarContact.Classification.TORPEDO));
            }
        }
        record Scenario(int range, int speed, int depth, int delay, boolean early) {}
        for (var s : List.of(new Scenario(2100, 15, -35, 80, true),
                new Scenario(2430, 15, -35, 80, true), new Scenario(2950, 15, -35, 80, false),
                new Scenario(2100, 9, -35, 80, false), new Scenario(2100, 15, -10, 80, false),
                new Scenario(2430, 15, -35, 220, false), new Scenario(2100, 15, -35, 220, true))) {
            var sub = new Astra();
            var orders = new Orders();
            sub.onMatchStart(WORLD);
            int shots = s.range() < 2300 ? 3 : 2;
            for (int i = 0; i < shots; i++) {
                sub.onTick(new Sounding(400 * i, List.of(echo(0, s.range(), -80)), 8 - i), orders);
            }
            assertEquals(shots, orders.shots);
            int tick = s.delay() * 50;
            sub.onTick(new Pursuit(tick, 490, s.speed(), s.depth(), 8 - shots), orders);
            sub.onTick(new Pursuit(tick + 250, 430, s.speed(), s.depth(), 8 - shots), orders);
            assertEquals(Purpose.EVADE, orders.purpose);
            assertEquals(s.early() ? -145 : -35, orders.goal.z());
        }

        var sub = new Astra();
        var orders = new Orders();
        sub.onMatchStart(WORLD);
        for (int i = 0; i < 4; i++) {
            int tick = i * 15000;
            int left = 8 - 2 * i;
            var hull = List.of(echo(0, left == 2 ? 1800 : 2400, -80));
            sub.onTick(new Sounding(tick, hull, left), orders);
            sub.onTick(new Sounding(tick + 400, hull, left - 1), orders);
            assertEquals(8 - left + 2, orders.shots);
            sub.onTick(new Pursuit(tick + 4000, 490, 15, -35, left - 2), orders);
            sub.onTick(new Pursuit(tick + 4250, 430, 15, -35, left - 2), orders);
            assertEquals(i == 0 || i == 3 ? -145 : -35, orders.goal.z());
        }
    }

    @Test
    void reservesTheFinalPairInOpenWaterButCanStillCounterfire() {
        var sub = new Astra();
        sub.onMatchStart(WORLD);
        var orders = new Orders();
        var target = echo(0, 2600, -80);
        sub.onTick(new Sounding(0, List.of(target), 2), orders);
        assertNull(orders.shot);
        // A boat pinned against the edge cannot run straight for long.
        sub.onMatchStart(WORLD);
        sub.onTick(new Sounding(0, List.of(target), 2, -80, List.of(), 3700), orders);
        assertEquals(1, orders.shots);

        sub.onMatchStart(WORLD);
        for (int i = 0; i < 2; i++) {
            var torpedo = new SonarContact(0, 60, 2500 - i * 100, true, 23, 0.01, 50, 0, 1,
                    Double.NaN, -80, SonarContact.Classification.TORPEDO);
            sub.onTick(new Sounding(250 * i, List.of(target, torpedo), 2), orders);
            assertEquals(1 + i, orders.shots);
        }
    }

    @Test
    void savesLastPairWhenAFastRunnerFiresFromBeyondReach() {
        var sub = new Astra();
        var orders = new Orders();
        longExchange(sub, orders, false);
        approach(sub, orders, 1);
        assertEquals(4, orders.shots);
        for (int i = 0; i <= 10; i++) {
            sub.onTick(new Sounding(31000 + i * 250, List.of(echo(0, 5000 + i * 75, -80)), 4), orders);
        }
        approach(sub, orders, 2);
        assertEquals(6, orders.shots);
        for (int i = 0; i < 2; i++) {
            var weapon = new SonarContact(0, 60, 2400 - i * 115, true, 23, 0.01, 45, 0, 1,
                    Double.NaN, -80, SonarContact.Classification.TORPEDO);
            sub.onTick(new Sounding(60000 + i * 250, List.of(echo(0, 2600, -80), weapon), 2), orders);
        }
        assertEquals(6, orders.shots);
        assertEquals(Purpose.EVADE, orders.purpose);
        sub.onTick(new Sounding(62500, List.of(echo(0, 1950, -80)), 2), orders);
        assertEquals(7, orders.shots);
    }

    @Test
    void conservesOnlyAfterBothBoatsEscapeASalvo() {
        assertEquals(1, shotsOnSecondApproach(true));
        assertEquals(2, shotsOnSecondApproach(false));
    }

    @Test
    void savesTheFinalThreeForAShortChaseAfterRepeatedEscapes() {
        var sub = new Astra();
        var orders = new Orders();
        longExchange(sub, orders, true);
        for (int pass = 1; pass <= 3; pass++) {
            approach(sub, orders, pass);
            assertEquals(2 + pass, orders.shots);
        }
        assertFalse(Mission.decode(orders.shot.missionData()).anticipateTurn());
        sub.onTick(new Sounding(80000, List.of(echo(0, 2090, -80)), 3), orders);
        assertEquals(5, orders.shots);
        sub.onTick(new Sounding(81100, List.of(echo(0, 1760, -80)), 3), orders);
        assertEquals(6, orders.shots);
        assertTrue(Mission.decode(orders.shot.missionData()).anticipateTurn());
    }

    @Test
    void staggersTheFinalTripleOnlyWhenThereIsNoReturnFire() {
        for (boolean incoming : List.of(true, false)) {
            var sub = new Astra();
            var orders = new Orders();
            longExchange(sub, orders, true);
            for (int pass = 1; pass <= 3; pass++) approach(sub, orders, pass);
            assertEquals(5, orders.shots);
            if (incoming) {
                for (int i = 0; i < 2; i++) {
                    var torpedo = new SonarContact(0, 60, 1400 - 100 * i, true, 23, 0.01, 20, 0, 1,
                            Double.NaN, -80, SonarContact.Classification.TORPEDO);
                    sub.onTick(new Sounding(79500 + 250 * i, List.of(torpedo), 3), orders);
                }
            }
            for (int i = 0; i <= 3; i++) {
                sub.onTick(new Sounding(80000 + i * 300, List.of(echo(0, 1720, -80)), 8 - orders.shots), orders);
                if (i == 1) assertEquals(incoming ? 7 : 6, orders.shots);
            }
            assertEquals(8, orders.shots);
        }
    }

    @Test
    void reservesTheFinalSalvoUnlessOurBlastWasNearTheContact() {
        for (int miss : List.of(75, 600)) {
            var sub = new Astra();
            var orders = new Orders();
            longExchange(sub, orders, true);
            for (int pass = 1; pass <= 3; pass++) approach(sub, orders, pass);
            assertEquals(5, orders.shots);
            var event = new ExplosionEvent(0, 5500 + miss, true, 8, false);
            sub.onTick(new Sounding(71000, List.of(echo(0, 5500, -80)), 3, -80,
                    List.of(), 0, List.of(event)), orders);
            // Enough evidence for a closer follow-up, never a confirmed hit at 3.5 km.
            sub.onTick(new Sounding(80000, List.of(echo(0, 3300, -80)), 3), orders);
            assertEquals(5, orders.shots);
            sub.onTick(new Sounding(82000, List.of(echo(0, 2900, -80)), 3), orders);
            assertEquals(miss == 75 ? 6 : 5, orders.shots);
        }
    }

    @Test
    void sendsOneLongRangeSeekerOnALostSlowTrackOnlyWithEvidenceOfDamage() {
        record Case(boolean confirmed, int miss, int hp, boolean send) {}
        for (var c : List.of(new Case(true, 0, 1000, true), new Case(false, 65, 1000, true),
                new Case(false, 650, 1000, false), new Case(true, 0, 400, false))) {
            var sub = new Astra();
            var orders = new Orders();
            sub.onMatchStart(WORLD);
            sub.onTick(new Sounding(0, List.of(echo(0, 3500, -80))), orders);
            sub.onTick(new Sounding(400, List.of(), 7), orders);
            var blast = new ExplosionEvent(0, 4800 + c.miss(), true, 8, c.confirmed());
            var hull = List.of(echo(0, 4800, -80));
            sub.onTick(new Sounding(5000, hull, 6, -80, List.of(), 0, List.of(blast)), orders);
            sub.onTick(new Sounding(11000, hull, 6), orders);
            assertEquals(2, orders.shots);
            sub.onTick(new Sounding(18500, List.of(), 6, -80, List.of(), 950, List.of(), c.hp()), orders);
            sub.onTick(new Sounding(19000, List.of(), 5, -80, List.of(), 1100, List.of(), c.hp()), orders);
            assertEquals(c.send() ? 3 : 2, orders.shots);
        }
    }

    @Test
    void aSlowTargetOnTheNextPassAllowsAnEarlierPair() {
        for (int seconds : List.of(240, 365, 600)) {
            var sub = new Astra();
            var orders = new Orders();
            sub.onMatchStart(WORLD);
            sub.onTick(new Sounding(0, List.of(echo(0, 3600, -80))), orders);
            sub.onTick(new Sounding(401, List.of(), 7), orders);
            assertEquals(2, orders.shots);
            sub.onTick(new Sounding(seconds * 50, List.of(echo(0, 3150, -80)), 6), orders);
            assertEquals(seconds == 365 ? 3 : 2, orders.shots);
        }
    }

    @Test
    void damagedBoatTakesAnEarlierShotOnlyAgainstASlowTarget() {
        var sub = new Astra();
        var orders = new Orders();
        longExchange(sub, orders, true);
        for (int pass = 1; pass <= 3; pass++) approach(sub, orders, pass);
        assertEquals(5, orders.shots);
        // Still tracking the fast approach at 2,600 metres.
        sub.onTick(new Sounding(66001, List.of(), 3, -80, List.of(), 0, List.of(), 359), orders);
        assertEquals(5, orders.shots);
        var slow = List.of(echo(0, 2950, -80));
        sub.onTick(new Sounding(80000, slow, 3, -80, List.of(), 0, List.of(), 359), orders);
        assertEquals(6, orders.shots);
    }

    private int shotsOnSecondApproach(boolean returnFire) {
        var sub = new Astra();
        var orders = new Orders();
        longExchange(sub, orders, returnFire);
        approach(sub, orders, 1);
        return orders.shots - 2;
    }

    private void longExchange(Astra sub, Orders orders, boolean returnFire) {
        sub.onMatchStart(WORLD);
        sub.onTick(new Sounding(0, List.of(echo(0, 3600, -80))), orders);
        sub.onTick(new Sounding(401, List.of(), 7), orders);
        assertEquals(2, orders.shots);
        if (returnFire) {
            for (int i = 0; i < 2; i++) {
                var weapon = new SonarContact(0, 60, 2400 - i * 115, true, 23, 0.01, 45, 0, 1,
                        Double.NaN, -80, SonarContact.Classification.TORPEDO);
                sub.onTick(new Sounding(2000 + i * 250, List.of(weapon), 6), orders);
            }
        }
        for (int i = 0; i <= 12; i++) {
            sub.onTick(new Sounding(9000 + i * 250, List.of(echo(0, 7150 + i * 75, -80)), 6), orders);
        }
        assertEquals(2, orders.shots);
    }

    private void approach(Astra sub, Orders orders, int pass) {
        for (int i = 0; i <= 24; i++) {
            sub.onTick(new Sounding(20000 * pass + i * 250, List.of(echo(0, 4400 - i * 75, -80)),
                    8 - orders.shots), orders);
        }
    }

    @Test
    void countersAPairOfIncomingWeaponsEvenIfTheLauncherIsHidden() {
        var sub = new Astra();
        var orders = new Orders();
        sub.onMatchStart(WORLD);
        var first = new SonarContact(0, 60, 2000, true, 23, 0.01, 30, 0, 1,
                Double.NaN, -80, SonarContact.Classification.TORPEDO);
        var second = new SonarContact(0.02, 60, 2100, true, 23, 0.01, 30, 0, 1,
                Double.NaN, -80, SonarContact.Classification.TORPEDO);
        sub.onTick(new Sounding(300, List.of(first)), orders);
        assertEquals(Purpose.EVADE, orders.purpose);
        assertEquals(0, orders.shots);
        sub.onTick(new Sounding(550, List.of(first, second)), orders);
        assertEquals(1, orders.shots);
        String aim = orders.shot.missionData();
        assertEquals(2560, Mission.decode(aim).position().y());
        sub.onTick(new Sounding(950, List.of(), 7), orders);
        assertEquals(2, orders.shots);
        assertEquals(aim, orders.shot.missionData());
        sub.onTick(new Sounding(1400, List.of(first, second), 6), orders);
        assertEquals(2, orders.shots);
    }

    @Test
    void evadesAFirstWeaponEchoWhileTheTargetIsAbaftTheBeam() {
        var hull = echo(2.1, 3650, -80);
        var weapon = new SonarContact(2.05, 60, 3500, true, 23, 0.01, 60, 0, 1,
                Double.NaN, -80, SonarContact.Classification.TORPEDO);
        var sub = new Astra();
        var orders = new Orders();
        sub.onMatchStart(WORLD);
        sub.onTick(new Sounding(0, List.of(hull)), orders);
        assertEquals(Purpose.INTERCEPT, orders.purpose);
        sub.onTick(new Sounding(250, List.of(hull, weapon)), orders);
        assertEquals(Purpose.EVADE, orders.purpose);
        assertNull(orders.shot);

        sub.onMatchStart(WORLD);
        sub.onTick(new Sounding(250, List.of(echo(0, 3900, -80), weapon)), orders);
        assertEquals(Purpose.INTERCEPT, orders.purpose);
        assertNull(orders.shot);
    }

    @Test
    void distantSeekerPingCanStartATurnWithoutForcingALongShot() {
        var sub = new Astra();
        sub.onMatchStart(WORLD);
        var orders = new Orders();
        sub.onTick(new Sounding(0, List.of(echo(0, 3600, -80))), orders);
        sub.onTick(new Sounding(401, List.of(), 7), orders);
        var contact = List.of(echo(0, 3950, -80));
        var ping = new SonarContact(0, 75, 0, false, 15, 0.01, 0, Double.NaN, 0,
                Double.NaN, Double.NaN, SonarContact.Classification.TORPEDO);
        // The first signal could still be one of our own two weapons.
        sub.onTick(new Sounding(10000, contact, 6, -80, List.of(ping)), orders);
        assertEquals(Purpose.INTERCEPT, orders.purpose);
        sub.onTick(new Sounding(16500, contact, 6, -80, List.of(ping)), orders);
        assertEquals(Purpose.EVADE, orders.purpose);
        assertEquals(2, orders.shots);
    }

    @Test
    void closesAtTargetDepthAfterFiringLastWeapon() {
        var sub = new Astra();
        sub.onMatchStart(WORLD);
        var orders = new Orders();
        sub.onTick(new Sounding(0, List.of(echo(0, 500, -63)), 0), orders);
        assertNull(orders.shot);
        assertEquals(-63, orders.goal.z());
        assertEquals(0, orders.goal.x());
        assertEquals(Math.sqrt(500 * 500 - 17 * 17), orders.goal.y(), 1e-6);
    }

    @Test
    void seekerRejectsNearbyLaunchEchoAndSteersTowardMovingContact() {
        var seeker = new AstraTorpedo();
        var location = new Vec3(0, 0, -80);
        var mission = new Mission(new Vec3(0, 1200, -80), new Vec3(5, 0, 0));
        seeker.onLaunch(new TorpedoLaunchContext(WORLD.config(), SEA, location, 0, 0, mission.encode()));
        var orders = new Fins();
        var ownEcho = echo(Math.PI, 50, -80);
        seeker.onTick(new Pulse(List.of(ownEcho)), orders);
        assertTrue(orders.aim.y() > 1100);
        assertTrue(orders.rudder > 0);
        var enemyEcho = echo(0.07, 1150, -105);
        seeker.onTick(new Pulse(List.of(ownEcho, enemyEcho)), orders);
        assertTrue(orders.aim.z() < -100);
        assertTrue(orders.planes < 0);
        assertEquals(1, orders.throttle);
    }

    @Test
    void anticipatesAClosingTurnOnlyOnTheDesignatedChase() {
        var straight = new Fins();
        var chase = new Fins();
        var seeker = new AstraTorpedo();
        for (boolean compensate : List.of(false, true)) {
            var handoff = new Mission(new Vec3(0, 95, -80), new Vec3(0, 13, 0), compensate);
            assertEquals(handoff, Mission.decode(handoff.encode()));
            seeker.onLaunch(new TorpedoLaunchContext(WORLD.config(), SEA, new Vec3(0, 0, -80), 0, 0,
                    handoff.encode()));
            var orders = compensate ? chase : straight;
            // A constant-speed arc turning to starboard, with one fix per second.
            for (int tick = 0; tick <= 550; tick++) {
                double angle = tick * 0.001;
                double x = 260 * (1 - Math.cos(angle));
                double y = 95 + 260 * Math.sin(angle);
                var fix = echo(Math.atan2(x, y), Math.hypot(x, y), -80);
                seeker.onTick(new Pulse(tick % 50 == 0 ? List.of(fix) : List.of()), orders);
            }
        }
        assertTrue(chase.aim.x() > straight.aim.x() + 5);
        assertTrue(chase.aim.y() < straight.aim.y());
    }

    @Test
    void keepsPowerUntilClearOfBowEvenForCrossingTarget() {
        var seeker = new AstraTorpedo();
        var mission = new Mission(new Vec3(550, 0, -80), Vec3.ZERO);
        seeker.onLaunch(new TorpedoLaunchContext(WORLD.config(), SEA, new Vec3(0, 0, -80), 0, 0,
                mission.encode()));
        var orders = new Fins();
        seeker.onTick(new Pulse(List.of()), orders);
        assertTrue(orders.rudder > 0);
        assertEquals(1, orders.throttle);
    }

    @Test
    void seekerKeepsLauncherSeparateAcrossLossOfTarget() {
        var seeker = new AstraTorpedo();
        var location = new Vec3(0, 0, -80);
        var mission = new Mission(new Vec3(0, 1200, -80), Vec3.ZERO);
        seeker.onLaunch(new TorpedoLaunchContext(WORLD.config(), SEA, location, 0, 0, mission.encode()));
        var own = echo(Math.PI, 50, -80);
        var orders = new Fins();
        seeker.onTick(new Pulse(List.of(own, echo(0, 1200, -80))), orders);
        // The acquisition gate grows past the launch point after a minute.
        for (int i = 0; i < 4000; i++) {
            seeker.onTick(new Pulse(i % 50 == 0 ? List.of(own) : List.of()), orders);
        }
        assertEquals(1200, orders.aim.y(), 1);
        seeker.onTick(new Pulse(List.of(echo(0, 950, -80), own)), orders);
        assertEquals(950, orders.aim.y(), 1);
    }

    private record Pulse(List<SonarContact> activeSonarReturns) implements TorpedoInput {
        @Override public long tick() { return 150; }
        @Override public double deltaTimeSeconds() { return 0.02; }
        @Override public Pose self() { return Pose.at(0, 0, -80, 0); }
        @Override public Velocity velocity() { return new Velocity(new Vec3(0, 20, 0), Vec3.ZERO); }
        @Override public double speed() { return 20; }
        @Override public double fuelRemaining() { return 240; }
    }

    private static final class Fins implements TorpedoOutput {
        Vec3 aim;
        double rudder, planes, throttle;
        @Override public void setRudder(double value) { rudder = value; }
        @Override public void setSternPlanes(double value) { planes = value; }
        @Override public void setThrottle(double value) { throttle = value; }
        @Override public void publishTarget(double x, double y, double z) { aim = new Vec3(x, y, z); }
    }

    @Test
    void searchChangesSectorsAfterAnUnreachableGoal() {
        var search = new Search(WORLD);
        var centre = new Vec3(0, 0, -30);
        search.survey(centre, 1900);
        var first = search.choose(centre, 2000);
        var next = search.choose(centre, 2600);
        assertTrue(first.horizontalDistanceTo(centre) > 1300);
        assertTrue(next.horizontalDistanceTo(centre) > 1300);
        assertTrue(first.horizontalDistanceTo(next) >= 1500);
        assertTrue(WORLD.config().battleArea().distanceToBoundary(next.x(), next.y()) > 600);
    }

    @Test
    void checksTheLastFixOfADamagedTargetBeforeLeavingTheArea() {
        var sub = new Astra();
        var orders = new Orders();
        sub.onMatchStart(WORLD);
        var blast = new ExplosionEvent(0, 3500, true, 42, true);
        sub.onTick(new Sounding(10000, List.of(), 0, -80, List.of(), 0, List.of(blast)), orders);
        sub.onTick(new Sounding(20000, List.of(), 0), orders);
        assertEquals(Purpose.PATROL, orders.purpose);
        assertEquals(3500, orders.goal.y(), 1);
        sub.onTick(new Sounding(45000, List.of(), 0), orders);
        assertNotEquals(3500, orders.goal.y(), 1);
    }

    @Test
    void resumesCoverageAfterALongGapEvenWithShotsAlreadyFired() {
        var sub = new Astra();
        var orders = new Orders();
        sub.onMatchStart(WORLD);
        sub.onTick(new Sounding(0, List.of(echo(0, 3600, -80))), orders);
        sub.onTick(new Sounding(401, List.of(), 7), orders);
        sub.onTick(new Sounding(75000, List.of(), 6), orders);
        var survey = new Search(WORLD);
        var here = new Vec3(0, 0, -80);
        survey.survey(here, 1500);
        var site = survey.choose(here, 1500);
        assertEquals(Purpose.PATROL, orders.purpose);
        assertEquals(site.x(), orders.goal.x());
        assertEquals(site.y(), orders.goal.y());

        sub.onMatchStart(WORLD);
        sub.onTick(new Sounding(0, List.of(echo(0, 3600, -80))), orders);
        sub.onTick(new Sounding(401, List.of(), 7), orders);
        sub.onTick(new Sounding(75000, List.of(), 6, -80, List.of(), 0, List.of(), 27), orders);
        assertEquals(Purpose.PATROL, orders.purpose);
        assertNotEquals(site.x(), orders.goal.x());
        sub.onTick(new Sounding(120000, List.of(), 6, -80, List.of(), 0, List.of(), 27), orders);
        assertEquals(site.x(), orders.goal.x());
        assertEquals(site.y(), orders.goal.y());
    }

    @Test
    void latePatrolPrioritizesWaterOutsideAllPreviousSonarSweeps() {
        var search = new Search(WORLD);
        // The northern half has had no coverage, while the water around
        // the boat has not been checked in over 40 minutes.
        double now = 0;
        for (int y = -6000; y <= 0; y += 2000) {
            for (int x = -6000; x <= 6000; x += 2000) {
                if (Math.hypot(x, y) > 7000) continue;
                search.survey(new Vec3(x, y, -30), now);
                now += 60;
            }
        }
        var goal = search.choose(new Vec3(0, -3500, -30), 6500);
        assertTrue(goal.y() > 2500);
    }

    @Test
    void routesAroundAnIslandAndClearsTheRouteForANewGoal() {
        int n = 81;
        double[] heights = new double[n * n];
        for (int y = 0; y < n; y++) {
            for (int x = 0; x < n; x++) {
                heights[y * n + x] = Math.hypot(x - 40, y - 40) < 7 ? 25 : -400;
            }
        }
        var island = new TerrainMap(heights, n, n, -4000, -4000, 100);
        var helm = new Helm(new MatchContext(WORLD.config(), island, List.of(), WORLD.currentField()));
        var start = new Vec3(0, -2500, -30);
        var goal = new Vec3(0, 2500, -30);
        var step = helm.passage(start, goal, 0);
        assertTrue(Math.abs(step.x()) > 100, "A direct course would cross land");
        var clear = new Vec3(2200, -2500, -30);
        assertEquals(clear, helm.passage(start, clear, 1));
    }

    @Test
    void slowsOnlyForAnOtherwiseImpassableChannelAndResumesSpeedOnEscape() {
        record CoastalInput(TerrainMap map) implements SubmarineInput {
            @Override public long tick() { return 6000; }
            @Override public double deltaTimeSeconds() { return 0.02; }
            @Override public SubmarineState self() {
                var velocity = new Velocity(new Vec3(0, 12, 0), Vec3.ZERO);
                return new SubmarineState(Pose.at(0, -1300, -30, 0), velocity, 1000, 8);
            }
            @Override public EnvironmentSnapshot environment() {
                return new EnvironmentSnapshot(map, List.of(), WORLD.currentField());
            }
        }
        for (int depth : List.of(-19, -90)) {
            int n = 81;
            double[] heights = new double[n * n];
            java.util.Arrays.fill(heights, -300);
            java.util.Arrays.fill(heights, 39 * n, 42 * n, depth);
            var seabed = new TerrainMap(heights, n, n, -8000, -8000, 200);
            var helm = new Helm(new MatchContext(WORLD.config(), seabed, List.of(), WORLD.currentField()));
            var in = new CoastalInput(seabed);
            var orders = new Orders();
            helm.passage(in.self().pose().position(), new Vec3(0, 1300, -30), 120);
            helm.steer(in, orders, 120, 0, -30, 15);
            assertEquals(depth == -19, orders.throttle < 0);
            double away = helm.escape(in, 121, Math.PI, 2200);
            helm.steer(in, orders, 121, away, -35, 15);
            assertEquals(1, orders.throttle);
        }
    }

    @Test
    void deepStartMustHaveTimeToClearASubmergedShelf() {
        int n = 81;
        double[] heights = new double[n * n];
        java.util.Arrays.fill(heights, 0, 44 * n, -400);
        java.util.Arrays.fill(heights, 44 * n, n * n, -92);
        var shelf = new TerrainMap(heights, n, n, -2000, -2000, 50);
        var context = new MatchContext(WORLD.config(), shelf, List.of(), WORLD.currentField());
        var orders = new Orders();
        new Helm(context).steer(new Sounding(0, List.of(), 8, -190), orders, 0, 0, -30, 15);
        assertEquals(-1, orders.throttle);
        new Helm(context).steer(new Sounding(0, List.of(), 8, -30), orders, 0, 0, -30, 15);
        assertEquals(1, orders.throttle);
    }

    @Test
    void checksNarrowPeaksBetweenBowSamples() {
        int n = 81;
        for (int column : List.of(40, 46)) {
            double[] heights = new double[n * n];
            java.util.Arrays.fill(heights, -100);
            heights[40 * n + column] = -3;
            // The first vertex sits 8 m to starboard and 44 m ahead.
            var rock = new TerrainMap(heights, n, n, -392, -356, 10);
            var helm = new Helm(new MatchContext(WORLD.config(), rock, List.of(), WORLD.currentField()));
            var orders = new Orders();
            helm.steer(new Sounding(0, List.of(), 8, -30), orders, 0, 0, -30, 15);
            assertEquals(column == 40 ? -1 : 1, orders.throttle);
        }
    }

    @Test
    void stopsBackingBeforeTheSternLeavesTheArena() {
        double edge = WORLD.config().battleArea().extent();
        int n = 81;
        double[] heights = new double[n * n];
        java.util.Arrays.fill(heights, 0, 38 * n, 10);
        java.util.Arrays.fill(heights, 38 * n, n * n, -400);
        var wall = new TerrainMap(heights, n, n, -2000, edge - 2070, 50);
        var context = new MatchContext(WORLD.config(), wall, List.of(), WORLD.currentField());
        record NearEdge(TerrainMap wall, double north, double heading) implements SubmarineInput {
            @Override public long tick() { return 90000; }
            @Override public double deltaTimeSeconds() { return 0.02; }
            @Override public SubmarineState self() {
                return new SubmarineState(Pose.at(0, north, -12, heading), Velocity.ZERO, 1000, 8);
            }
            @Override public EnvironmentSnapshot environment() {
                return new EnvironmentSnapshot(wall, List.of(), WORLD.currentField());
            }
        }
        var orders = new Orders();
        new Helm(context).steer(new NearEdge(wall, edge - 70, Math.PI), orders, 1800, Math.PI, -30, 15);
        assertTrue(orders.throttle > 0);
        new Helm(context).steer(new NearEdge(wall, edge - 70, 0), orders, 1800, Math.PI, -30, 15);
        assertEquals(-1, orders.throttle);
    }

    @Test
    void backsOutWithReversedRudderWhenTheBowIsBlocked() {
        // A shelf immediately north of the stopped boat leaves no safe forward turn.
        int n = 81;
        double[] heights = new double[n * n];
        java.util.Arrays.fill(heights, 0, 41 * n, -300);
        var shelf = new TerrainMap(heights, n, n, -2000, -2000, 50);
        var helm = new Helm(new MatchContext(WORLD.config(), shelf, List.of(), WORLD.currentField()));
        var orders = new Orders();
        helm.steer(new Sounding(0, List.of()), orders, 0, 0.7, -30, 15);
        assertEquals(-1, orders.throttle);
        assertTrue(orders.rudder < 0);
    }

    private static SonarContact echo(double bearing, double range, double depth) {
        return new SonarContact(bearing, 60, range, true, 5, 0.01, range * 0.02, 0, 1,
                Double.NaN, depth, SonarContact.Classification.SUBMARINE);
    }

    private record Sounding(long tick, List<SonarContact> activeSonarReturns, int ammo, double depth,
            List<SonarContact> sonarContacts, double north, List<ExplosionEvent> explosionEvents, int hp)
            implements SubmarineInput {
        Sounding(long tick, List<SonarContact> returns, int ammo, double depth, List<SonarContact> sounds,
                double north, List<ExplosionEvent> events) {
            this(tick, returns, ammo, depth, sounds, north, events, 1000);
        }

        Sounding(long tick, List<SonarContact> returns, int ammo, double depth, List<SonarContact> sounds,
                double north) {
            this(tick, returns, ammo, depth, sounds, north, List.of());
        }

        Sounding(long tick, List<SonarContact> returns, int ammo, double depth, List<SonarContact> sounds) {
            this(tick, returns, ammo, depth, sounds, 0);
        }

        Sounding(long tick, List<SonarContact> returns) {
            this(tick, returns, 8);
        }

        Sounding(long tick, List<SonarContact> returns, int ammo) {
            this(tick, returns, ammo, -80);
        }

        Sounding(long tick, List<SonarContact> returns, int ammo, double depth) {
            this(tick, returns, ammo, depth, List.of());
        }

        @Override public double deltaTimeSeconds() { return 0.02; }
        @Override public SubmarineState self() {
            return new SubmarineState(Pose.at(0, north, depth, 0), Velocity.ZERO, hp, ammo);
        }
        @Override public EnvironmentSnapshot environment() {
            return new EnvironmentSnapshot(SEA, List.of(), WORLD.currentField());
        }
    }

    private static final class Orders implements SubmarineOutput {
        TorpedoLaunchCommand shot;
        int shots;
        Waypoint goal;
        Purpose purpose;
        double rudder, throttle;
        @Override public void publishStrategicWaypoint(Waypoint waypoint, Purpose purpose) {
            goal = waypoint;
            this.purpose = purpose;
        }
        @Override public void launchTorpedo(TorpedoLaunchCommand command) {
            shot = command;
            shots++;
        }
        @Override public void setRudder(double value) { assertTrue(Math.abs(value) <= 1); rudder = value; }
        @Override public void setSternPlanes(double value) { assertTrue(Math.abs(value) <= 1); }
        @Override public void setThrottle(double value) { assertTrue(Math.abs(value) <= 1); throttle = value; }
        @Override public void setBallast(double value) { assertTrue(value >= 0 && value <= 1); }
    }
}
