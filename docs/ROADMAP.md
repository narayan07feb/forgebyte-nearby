# forgebyte-nearby roadmap

What is done, what is open and what is parked. The owner's decisions and the full test log are in `docs/PLAN.md`.
ceo picks the order of the open items.

## Done (tags on JitPack)

| Tag | Date | What it added |
|---|---|---|
| v0.1.0 | 2026-11-03 | Room, protocol, Ktor host and client, discovery, host-approved joins (Android, JVM) |
| v0.2.0 | 2026-11-03 | End-to-end encryption (P-256 ECDH, HKDF-SHA256, AES-256-GCM), key fingerprint in the join code, check code |
| v0.3.0 | 2026-11-03 | Bot pacing and turn timer, `NearbyGame.currentSeat`, nothing runs at app start (`NearbyAndroid.init`) |
| v0.3.1 | 2026-11-03 | Off-turn bot moves, "Too late" answers, seats given back after a bot takeover |
| v0.3.2 | 2026-11-03 | Test hosts bind loopback, leave traces, join id for the orphan seat |
| v0.3.3 | 2026-11-04 | `seqView` and `move(move, seenSeq)` on host and client |
| v0.3.4 | 2026-11-06 | Secure default deal seed, bot pacing under 1 s, AGP 8.11.2, room name and code-join warnings |
| v0.3.5 | 2026-11-07 | Short-code joins, discovery off the main thread |
| v0.3.6 | 2026-11-07 | Whole-character room names, R8 rule in the library |
| v0.3.7 | 2026-11-08 | Seat back after a kill, no endless Reconnecting, players stay players after the game |
| v0.3.8 | 2026-11-10 | Hosts can approve code joins, a fake second player for debug builds (`nearby-testing`) |
| v0.3.9 | 2026-11-14 | A joiner keeps its seat when a reconnect's Welcome is lost |
| v0.3.10 | 2026-11-27 | A silent link is noticed, pause and resume stop the clocks, host IPv4 in discovery, opt-in `nearby-hotspot` |
| v0.4.0 | 2026-11-28 | Accept and Decline check the join code under the room lock (`acceptRequest` / `declineRequest(id, checkCode)`); `acceptJoin(id)` / `declineJoin(id)` deprecated |
| v0.4.1 | 2026-11-29 | Host `leave()` waits for `open()` and always finishes, silent client teardown (cancel the join Job), a waiting request's Leave removes it |
| v0.4.2 | 2026-11-29 | Seat ownership: clients that share one `SeatStore` stamp or clear only the seat they saved or resumed |
| v0.4.3 | 2026-11-29 | `leave()` while the link is down ends the client: no reconnect afterwards, own saved seat cleared, `Left` (the host is not told and keeps the seat for its window) |
| v0.4.4 | 2026-12-14 | Host pause: the turn clock stops on every screen (no `TurnInfo` while paused) and restarts with the time left; a turn, bot move or join request started during a pause gets its full time from the resume; a timed-out player with no move no longer drops the bots' plan |
| v0.4.5 | 2026-12-14 | Host `pause()` and `resume()` count from the moment the app calls them, also when the room is busy or the caller is cancelled; changes that wait are applied in order, each at its own time |
| v0.4.6 | 2026-12-15 | A game error in the host's timer (a bot's move, a turn that ran out) or in a pause or resume that waits no longer ends the timer: that call is undone, the error goes to the scope's `CoroutineExceptionHandler` once per kind in a room, and the room plays on after 1 s; a host view that cannot be read is reported, not thrown |

Docs: `docs/ADAPTERS.md` (how a game uses the library), `docs/FAKE-PEER.md`, `docs/DATA-SAFETY.md`.

## Open

0. **Device checks for v0.3.10 to v0.4.6 in a game test build** (PRs #62, #63 and #38, merged in #66; #69; #71; #73; #75; #78; #80; #81): Home,
   screen off and link drops on host and joiner both ways, two Android 9 to 13 hosts named `Android.local`, and a
   join approved with `acceptRequest` while the joiner's link drops and comes back. They run in the games'
   integration builds on v0.4.0. Each case needs 10 PASS in a row (30 after any failure) and two clean rounds,
   each judged by a new fresh reviewer. Round 6 (2026-11-18, before the merge) gave 10 PASS, one per case.
1. **Device round: two phones and the Mac in one room.** One phone hosts a 3-seat room, the other phone and the Mac
   join, the host swaps each run, the phone joins by discovery and then by short code. No code change. Waits for a
   slot with the Lava on the network.
2. **Causes still UNEXPLAINED or UNVERIFIED** (see the Device test log in `docs/PLAN.md`):
   - run 12: a joiner got no view after the start. Most likely `LeaveTimingTest`'s own 10 s first-view check failing
     under the 3 Nov load. Not reproduced on 2026-11-29 (30 rooms, with and without every test-JVM core busy: first
     view 0 to 1 ms); a whole-Mac overload like 3 Nov cannot be recreated on the shared Mac;
     2026-12-11: reproduced on the Linux test server (forgebyte-1, 2 arm64 cores, JDK 21): main 23bf6f3 fails
     `givenJoinersMidGame_whenHostLeaves_thenLeaveIsQuickEveryTime` 5 of 5 runs, also with that test alone
     ("P1 got no view" after 10 s, while join and key exchange took about 16 ms in its timeline), so not load.
     Closed in v0.4.6 (#81): the test waited for `canStart`, which can still be true for P1 alone before P2's
     Welcome, so the game could start without P2; it now waits for the full ready lobby. `CutBeforeWelcomeTest` failed
     on the same server because its relay could still pass the joiner's Close frame to the host socket it keeps open;
     after the cut the relay now passes nothing more there. On that server, 0cc2b99: all 886 unit tests pass, and both
     tests 100 of 100 runs;
   - the 267 s leave: `leave()` is bounded by its own steps (flush 1 s, server stop 0.5 + 1 s); measured 1 to 21 ms,
     also under load and with a frozen joiner mid-game. Not reproduced; the test cleanup timeouts cannot cut it since
     v0.4.1 (see `docs/PLAN.md`);
   - the Mi A3 drops where every Mac connect timed out for about 52 s after the phone had its address back. The
     client side is cleared (back 153 to 171 ms after the port answers again, after about 20 refused tries); the rest
     needs the device probe in the PLAN's next round.

## Parked

- **iOS** (Bonjour, Local network permission): draft PR #24, Kotlin 2.3.20. Parked until after Android production
  (owner 2026-11-27: "no ios for now"); it needs the games on Kotlin 2.3.x and AGP 8.11+ first.
- **In-app hotspot** ("Make a network"): opt-in artifact `nearby-hotspot` from v0.3.10 (#36), parked by the owner on
  2026-11-07; no game uses it. Games show the "No Wi-Fi?"
  help text from `docs/ADAPTERS.md` instead.
- **Wi-Fi low-latency lock on the host during a match**: draft PR #26, closed 2026-11-12. The 2026-11-07 A/B phone
  run showed no clear gain (p50 125 ms with the lock against 134 ms without, p95 344 against 398, with a much wider
  spread), so ceo decided it does not merge. Do not start it again without new slow-move evidence and ceo's yes.
