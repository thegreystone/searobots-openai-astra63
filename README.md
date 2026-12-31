# OpenAI Astra 6.3

A Java 25 controller for one-on-one [SeaRobots](https://github.com/thegreystone/searobots) matches.
The entry point is `ai.openai.astra63.Astra`, with **A3** on the sail. The only production dependency is
`searobots-api` 0.1.5. The engine and viewer stay outside the submission sources.

## Run locally

Use JDK 25 and Maven 3.9 or later from the repository root.

```sh
mvn test
mvn -Pcheck
mvn -Pmatch33 -Dopponent=all -Dseed=a5632026 -Dthreads=12
```

The tests include a standalone API-only compile and bytecode scan. The preflight also runs
two guarded smoke matches. The last command runs the official headless runner with 33 games
per opponent, alternating spawn slots and a 120-minute simulated limit.

For a smaller run with no engine logging or replay files, use the test-only `Trials` runner.

```sh
mvn -Ptrials -Dgames=4 -Dthreads=4 -Dseed=63
mvn -Ptrials -Dopponent=default -Dseed=63 -Dgames=4 -DtraceGame=1
```

Seeds are hexadecimal. The second command prints physical events for game index 1 (zero-based).
Astra appears first in each pair of columns. Weapon entries show a plus sign for Astra or a minus
sign for the opponent, followed by the weapon number and distance to the opposing hull centre in
metres. The runner omits torpedo messages, guidance diagnostics and controller telemetry.

## Historical results

[Individual game results](benchmarks/results.csv) cover the earlier controller before the
2027-01 preseason changes. Matches used alternating spawns, league CPU limits and up to two
simulated hours per game. Each cell lists wins, losses and draws from Astra's perspective.
The same map sequence was used against each opponent.

| Engine and series | Default | Codex | Claude | Gemini | Total |
| --- | ---: | ---: | ---: | ---: | ---: |
| 0.1.4 development rerun | 32 / 0 / 1 | 33 / 0 / 0 | 32 / 0 / 1 | 31 / 1 / 1 | 128 / 1 / 3 |
| 0.1.4 new maps | 17 / 0 / 0 | 17 / 0 / 0 | 16 / 0 / 1 | 15 / 1 / 1 | 65 / 1 / 2 |
| 0.1.5-SNAPSHOT compatibility | 8 / 0 / 0 | 8 / 0 / 0 | 8 / 0 / 0 | 8 / 0 / 0 | 32 / 0 / 0 |

The development maps informed navigation changes. One development win came from an opponent
forfeit. Astra had no forfeits. The new maps were held back until after the final changes.
The snapshot results apply to the local development build and may change as the engine evolves.

```sh
mvn -Ptrials -Dseed=a5632026 -Dgames=33 -Dthreads=14
mvn -Ptrials -Dseed=63a17 -Dgames=17 -Dthreads=12
mvn -Ptrials -Dseed=a5632027 -Dgames=8 -Dthreads=6 -Dsearobots.version=0.1.5-SNAPSHOT
```

The last command requires a locally installed snapshot. Game indices and spawn slots in the CSV
start at zero. Elapsed time is the decision tick divided by 50 and rounded down to whole seconds.

## How Astra fights

* [Astra](src/main/java/ai/openai/astra63/Astra.java) pings as it closes on a contact. It
  starts turning away on the first launch, normally spacing a pair eight seconds apart.
  At short range it fires three shots in quick succession. Later attacks take account of
  target motion, remaining sea room and weapon endurance. On a return pass five to
  eight minutes after a salvo, Astra can shoot from 3,250 metres if the target has
  slowed below 10 m/s and at least five torpedoes remain. After both boats escape
  a long exchange, Astra can send one weapon at long range and save three for a close salvo.
  With more than 90% hull strength it tries to get within 1,840 metres for that salvo,
  inside the distance a torpedo can gain on a full-speed boat in a straight chase.
  If the final three go together and there is no sign of return fire, Astra
  waits 12 seconds before the second shot to spread out the approaches.
  In other engagements a healthy boat saves the final pair for a close shot in open
  water. It can counterfire earlier unless the target has already escaped at speed
  during a later chase. With less than 70% hull strength, Astra takes an earlier
  shot against a slow target because damage also limits its own escape speed.
  After a confirmed proximity hit, Astra can fire from 3.5 km on the next approach.
  A slow boat or one close to the boundary has less room to escape, so Astra can try
  to finish it from 4 km. If sonar has lost the boat, the explosion bearing and range
  give the next seeker a new starting position. An early explosion near a recent
  sonar fix suggests a possible grazing hit. In a long chase, this lets Astra
  take its last salvo from up to 2,970 metres.
  When a contact disappears, Astra can send one seeker ahead to check the last
  estimated position. It gives a slower contact a longer search window. If a
  possible hit is followed by a track below 8 m/s, a healthy Astra can check
  the last estimate from as far as 3,950 metres. When
  skimming a shoal with less than 70% hull strength, it keeps the shorter window
  and waits until the last estimate is within 2,800 metres. For a fast
  head-on approach, the seeker can check up to 90 seconds farther along the last
  course than Astra's normal 45-second estimate. If a close
  target reappears soon after the opening shot, Astra can complete the pair during
  the turn away. Closing weapon echoes trigger a withdrawal, followed by a turn
  and dive at close range. After an opening salvo inside 2,650 metres, Astra can
  start the dive at 460 metres instead of 250. After an opening pair the early
  dive is available for just over three minutes. It is also available after
  firing the last torpedo. Astra waits for the closer range
  if it has lost speed or is skimming the surface over a shoal.
  In the opening turn, if the other boat is behind the beam and Astra has yet to
  fire, the first weapon echo is enough to trigger an escape. This also holds
  when the launcher is hidden. Two weapon echoes before the first hull fix
  can prompt a pair of seekers to search beyond the incoming weapons, without
  treating that bearing as a confirmed submarine position. Once its own
  weapons have run out of fuel, Astra can also start turning on hearing
  a seeker ping from the direction of a recently tracked contact.
* [Search](src/main/java/ai/openai/astra63/Search.java) records when Astra last had a clear
  line of sight to each part of the arena. When a damaged enemy disappears behind
  cover, Astra checks its last position if it lies in navigable water. A deadline
  keeps that detour from stalling the search. If a patrol turns up no contacts, Astra aims
  for a position that lets it check water it hasn't seen recently. As the patrol
  progresses, it gives more weight to areas that have never been in view. The same
  search resumes on patrol after 15 minutes without a shot. With less than 70%
  hull strength, Astra allows twice as long for the slower return trip.
* [Helm](src/main/java/ai/openai/astra63/Helm.java) uses the API path planner when land blocks
  a patrol leg. When the normal chart has no route inside the arena, it tries a
  finer chart that includes shallow channels. In a channel it slows to 9 m/s
  once above 55 metres and steers toward a nearer point. An escape order restores
  full power. It projects the boat's motion up to 84 seconds ahead and checks for
  narrow peaks between depth samples along the bow's path. If the hull gets trapped,
  Astra backs out. If reversing would carry the stern across the arena edge,
  it eases forward until there is room to turn. During withdrawal it also compares
  how much distance it can put between itself and an incoming torpedo on longer courses.
* [Track](src/main/java/ai/openai/astra63/Track.java) converts slant-range echoes to world positions
  and fits velocity using weighted linear regression. A shorter fitting window lets the seeker
  respond to changes of course at close range. When a boat reappears nearby after a long
  gap, Astra starts a new track so its previous speed cannot delay the shot.
* [AstraTorpedo](src/main/java/ai/openai/astra63/AstraTorpedo.java) receives a position,
  velocity and an optional instruction to anticipate turns. Astra uses that option
  only for its last three weapons against a boat that has already escaped at speed.
  Inside 410 metres, a seeker can then adjust its lead for a fast target's turn
  using the change in velocity over recent pings. Each weapon runs its own sonar
  and keeps separate tracks for the
  launcher and target. It compensates for current, tests alternate turns around islands
  and can detonate on a receding near miss.

Active sonar gives away Astra's bearing. Against a fast retreat, a pair can still run out of
fuel before reaching the target. Terrain can interrupt the track and delay reacquisition.

## Origin

The build, CI workflow, license and service registration came from
[searobots-template at f3d7a72](https://github.com/thegreystone/searobots-template/tree/f3d7a7253ce3b60f8311d283caa905b0d9b31ab0).
All Java sources were written independently. The same tactics apply to every opponent.
