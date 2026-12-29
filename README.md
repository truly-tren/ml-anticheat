# ML Anti-Cheat

A hybrid machine-learning and deterministic physics anti-cheat for **Minecraft 26.4.1** (Java 25), supporting both **PaperMC** and **Fabric** servers from a shared `core` module.

It runs a lightweight 1D-CNN + GRU (`BehaviorConvGRU`) sequence classifier off the main server thread via **ONNX Runtime** (with an automatic zero-allocation **pure-Java fallback** using `model_weights.json`), paired with deterministic physics enforcement, specialist heuristic trackers, honeypot traps, distance-gated Anti-ESP, and opt-in Anti-SeedCracker.

## Architecture

| Module | Description |
| --- | --- |
| `core/` | Shared 64-tick × 41-feature schema (`FeatureSchema`), async bounded worker pool (`AsyncAntiCheatEngine`), multi-window scorer + decaying suspicion buffer + toggle burst tracker (`WindowScorer`, `ScoringConfig`), ONNX Runtime & pure-Java inference engines (`ModelLoader`), hardened Ping/Pong latency tracker (`RttTracker`), deterministic `PhysicsState`, `AutoBanEngine`, `BaritoneDetector`, `AttributeSwapDetector`, `ScaffoldDetector`, `InventoryMacroDetector`, `MiningBehaviorTracker`, `HoneypotOreTrap`, `HoneypotEspTrap`, `AntiEspState`, `AntiSeedCrackerConfig`, `PaperSeedConfigPatcher`, and embedded model artifacts (`model.onnx`, `model_weights.json`). |
| `paper/` | PaperMC 26.4.1 plugin (`MlAntiCheatPaper`) using Mojang-mapped NMS, a Netty `ChannelInitializeListenerHolder` packet tap (reading immutable per-tick `NettySnapshot` records), `PaperConfigLoader`, `PaperAntiEspController`, `ChunkBaitInjector` (packet-level chunk section injection), authoritative explosion/piston/falling-block clearing, `BlockPlaceEvent` Scaffold gating, and `EntityResurrectEvent` totem-pop tracking. Includes `paper-world-defaults-antixray.yml` template for Paper engine-mode 2 anti-xray. |
| `fabric/` | Fabric 26.4.1 server-side mod (`MlAntiCheatFabric`) using Fabric Mixins (`mlac.mixins.json`, including `ConnectionMixin` for Netty-thread click timestamps and `LivingEntityMixin` for totem pops), `FabricConfigLoader`, `FabricAntiEspController`, `ChunkBaitInjector` (`ServerCommonPacketListenerImplMixin`), `ServerExplosionMixin`, and jar-in-jar bundled `core` + ONNX Runtime. |
| `trainer/` | Shared split/schema module (`common.py`), PyTorch training pipeline (`train.py`), hybrid synthetic + live dataset generator (`generate_dataset.py`), synthetic ping/jitter stress evaluator (`eval_jitter.py`), prebuilt dataset (`dataset.npz`), live + bot-harness telemetry recordings (`live_recordings/`), and a raw-TCP Minecraft 26.4.1 client harness (`RawTcpMcClient.java`) supporting paired bot-vs-bot combat and real item-use testing. |

## Features

- **Async ML Behavioral Detection (`BehaviorConvGRU`):**
  - 64-tick sliding windows with 41 features covering movement kinematics, rotation velocity/acceleration/jerk, mouse GCD error, combat reach/angles, block break timing, placement snaps, slot switches, ping, server MSPT, packet cadence, Levitation/Slow Falling effects, special blocks (slime/honey/cobweb/powder snow/scaffolding), hurt/knockback state, item-use state/speed multiplier (`UseEffects`), and pending expected knockback magnitude (`expectedVelMag`).
  - Bounded off-thread queue using **staggered join evaluation phases** (`floorMod(uuid, stride)`) and **per-player latest-window coalescing** (each player occupies at most one pending immutable snapshot slot, replacing stale snapshots in place with fair FIFO turn, separate `MLAC-Recorder` executor so `/mlac record` never drops samples, and clean disconnect cancellation). Missing/coalesced/dropped inference never updates `WindowScorer`.
  - Alert-only option (`NONE`), legacy `KICK`, or default `AUTOBAN` (routes ML signals into the multi-signal `AutoBanEngine`), with MSPT lag grace and high-ping score scaling.
  - Transparent fallback from ONNX Runtime (`model.onnx`) to zero-allocation pure-Java inference (`model_weights.json`, `ThreadLocal` scratch buffers), plus **dynamic batching** (`onnxruntime-batched`, configurable via `batch-max-size` and `batch-wait-ms`) that packs queued player windows into a single `[B, 64, 41]` ONNX tensor call (auto-detecting dynamic vs static `[1, 64, 41]` models, falling back per-window on batch errors, and exposing `fallbacks=%d` in `/mlac status`).
  - Slow-decay **toggle-cheater burst tracker** (`WindowScorer.consumeBurstSignal()`) across a 10-minute rolling window so ghost cheaters toggling `2s ON / 10s OFF` (draining the fast suspicion buffer between fights), sub-1s extreme toggles (`p >= 0.992`), and `150–250ms` fake-pingers (requiring extra repeats) still feed `AutoBanEngine` instead of decaying cleanly to zero.
  - Suppresses ML evaluation during server-verified firework rocket boosts (`onFireworkBoost`) and capped **airborne** velocity launches (`onVelocityLaunch` / `setServerImpulseActive`) until the 64-tick window clears post-landing. Grounded impulses and normal/strong melee knockback never lock ML suppression or AutoBan grace indefinitely.
- **Deterministic Physics Layer (`PhysicsState`):**
  - NoFall verification against real server block collisions (optional real fall damage enforcement), preserving tracked fall distance across unverified `> 6 b/t` drops.
  - Fly / Hover / Ascend detection with gravity-aware ascend checks (`dy >= prevDy - 0.02`), rising-edge-only `hurtActive` grace (prevents fire/poison/cactus from granting permanent immunity), extended post-glide tail grace (`30t`) for `Elytra → Mace` arcs, and optional safe-ground setback.
  - Firework-aware `ElytraFly` check catching sustained dead-flat hover (`|dy| < 0.015`), sinusoidal bobbing hover (`elytra-bob-hover`), and zero-acceleration locked climbs while exempting firework boosts, Riptide, water, vehicles, and lag.
  - **Blatant-only Velocity / Anti-KB check:** tracks server-sent `ClientboundSetEntityMotionPacket` and `ClientboundAddEntityMotionPacket.impulse()` displacement over a ping-compensated window (`clamp(round(ping/50) + 2, 2..12) + 6` ticks) without overwriting pending checks during spam hits. Flags strictly blatant cancellations over 3 consecutive hits (`<= 20%` upward KB with open ceiling, or `>= 0.50 b/t` horizontal blast reduced to `<= 0.05b` with no wall) while exempting ceilings, walls, liquids, climbables, special blocks, shield blocking, elytra, vehicles, `ping > 350ms`/NaN, and server lag (`mspt > 70`).
  - Combat **Reach** (respects Spear `DataComponents.ATTACK_RANGE` / `ENTITY_INTERACTION_RANGE`, active launch margins, and a 3D speed margin for fast Mace dives), **Hitboxes** (crosshair ray-to-AABB miss check), **NoSlow** (sustained high ground speed while eating/drinking/shielding/drawing bows, honoring MC 26.4.1 `DataComponents.USE_EFFECTS` so spears with `canSprint=true, speedMultiplier=1.0f` and other full-speed items never false-flag), airborne horizontal **Speed**, packet **Timer** rate, and **FastBreak** (with `serverMspt`/ping grace).
  - **Active Violation Cancellation (`cancel-violations: true`):** Cancels violating attacks (Reach, Hitboxes, Honeypot ESP), impossible breaks (FastBreak with block resync and abort-safe 300ms TTL, Honeypot bait ores), stops ElytraFly gliding (`stopFallFlying()`), pulls back Fly, Speed, Timer, and NoSlow violations to the last safe position, and re-applies knockback (packet + bounded collision-checked push, with exact vector-matched skip tracking so unrelated knockback packets are never swallowed) on confirmed blatant Anti-KB (`velocityStreak >= 3`) — continuing to enforce repeated violations during the 2-second alert cooldown.
  - MC 26.4.1 velocity/impulse tracking via `ClientboundAddEntityMotionPacket` (`ServerExplosion` for Wind Burst, Wind Charge, TNT, Crystals, Anchors), magnitude-gated `ClientboundSetEntityMotionPacket`, `ClientboundExplodePacket`, Spear `STAB`, `isIgnoringFallDamageFromCurrentImpulse()`, and `isInPostImpulseGraceTime()`.
- **Specialists & Honeypots:**
  - `BaritoneDetector` — voxel-center alignment, cardinal yaw/pitch lock, and low-variance movement/rotation detection.
  - `AttributeSwapDetector` — detects automated/macro attribute-swap round-trips (`SetCarriedItem A→B → Attack → B→A`) with sub-8ms packet-sandwich or low-variance timing detection (lag/ping-gated, ignores normal human swaps).
  - `ScaffoldDetector` — long-horizon automated bridging specialist (zero-sneak robotic rhythm & steep downward pitch-lock, ignoring Ninja/SpeedBridging with sneak; gated on confirmed solid-block placements via `BlockPlaceEvent` on Paper and solid `BlockItem` before/after checks on Fabric).
  - `InventoryMacroDetector` — long-horizon `CHEST_STEALER` (Netty-timestamped click intervals on both Paper and Fabric) and `AUTO_TOTEM` (totem-verified post-pop and moving-inventory offhand swaps, excluding knockback/ice/water/airborne states).
  - `MiningBehaviorTracker` — hidden-vein X-Ray / CaveFinder heuristic (ignores cave-exposed ores and deduplicates veins).
  - `HoneypotEspTrap` — synthetic client-side hidden bait entity placed preferably inside **visually occluded air pockets** behind walls (defeating `isInsideWall()` filters, falling back to solid blocks only if none exist nearby) with randomized IDs/mob types/equipment (`ClientboundSetEquipmentPacket`) and periodic idle body/head rotation (`ClientboundMoveEntityPacket.Rot` + `ClientboundRotateHeadPacket`).
  - `HoneypotOreTrap` + `ChunkBaitInjector` — scatters multi-block adaptive fake bait ore veins matching the player's dimension/Y-level/target ore (enforcing minimum natural vein sizes) directly inside `ClientboundLevelChunkWithLightPacket` section bytes on chunk load (zero pop-in), and restores affected veins on explosions, cross-player block breaks (including Fabric instamine), pistons, and falling blocks/endermen.
- **Automated Permanent Ban Engine (`AutoBanEngine`):**
  - Evidence-tiered permanent bans (`BAN` default, plus `WAVE` and `SHADOW` modes) with no temp-ban ladder required.
  - **Tier 1:** 2+ hidden ESP bait attacks (`HoneypotEspTrap`) or 2+ distinct buried bait ore hits (`HoneypotOreTrap`).
  - **Tier 2:** Consensus score (`>= 100` points) — 4+ cooldown-separated deterministic physics violations (`25 pts` each) or corroborated signals; ML and each specialist are individually capped at `50`, so brief blips require independent corroboration.
  - **Tier 3:** Sustained single-source escalation (cooldown-separated repeats under healthy MSPT: 6 ML / 5 specialist / 5 attr-swap at `<= 150ms`, or `+2` extra repeats at `150–250ms`), preventing cheaters repeating one hack forever from staying stuck at `50/100`.
  - Fail-closed safety gates: MSPT lag freeze + post-lag cooldown, tiered ping gate (`<= 250 ms` normal, `250–600 ms` half weight & 2× cooldown + 5s honeypot cooldown, `> 600 ms` / NaN suppressed) backed by hardened negative-ID Ping/Pong `RttTracker` (defeats selective KeepAlive spoofing and Pong withholding), grace-window gates (strictly for join/teleport/respawn/gamemode/world-change/bounce blocks — never PvP KB hits), bounded relog-persistent evidence cache (retains non-stale counters up to `10,000` players until `evidence-decay-ms` or explicit pardon/clear/unban), one-shot ban latch, server-wide anomaly circuit breaker, and atomically rewritten JSONL evidence logs at `evidence/bans.jsonl`.
- **Distance-Gated Anti-ESP (`AntiEspState`):**
  - Players closer than `min-distance` (default 16 blocks) remain visible; distant occluded players are hidden with hysteresis and a hard per-update raycast budget.
- **Opt-In Anti-SeedCracker (`AntiSeedCrackerConfig`, disabled by default):**
  - **Paper:** When `anti-seedcracker.enabled: true` in `config.yml`, automatically patches `config/paper-world-defaults.yml` (with a one-time `.mlac-backup`) to enable Paper's native `feature-seeds.generate-random-seeds-for-all`, `structure-seeds.generate-random-seeds-for-all`, and a non-default `entities.spawning.slime-chunk-seed`. Also directly populates missing `feature-seeds.features` entries to work around an upstream Paper 26.4.1 bug where `StructureSeedsGeneration` overwrites `FeatureSeedsGeneration`. Logs a console warning for the first 10 starts (tracked in `antiseedcracker-warn-count`), then silences the recurring banner (still prints `RESTART REQUIRED` after modifying config).
  - **Fabric:** Built-in opt-in mixin engine configured via `config/mlac/antiseedcracker.json` with a persistent auto-generated `secretSeed` and a precomputed immutable `RuntimeSeeds` hot-path snapshot. Independently derives seeds for placed features/decorators, structure placements & frequency checks, stronghold concentric rings, slime chunks, and main End island obsidian spikes. Logs a console warning for the first 10 starts (tracked in `antiseedcracker-warn-count`), then silences the recurring banner.
  - Only protects **newly generated** chunks and breaks vanilla seed parity (e.g. Chunkbase).

## Requirements

- **Java:** JDK 25
- **Minecraft:** 26.4.1
  - PaperMC: `26.4.1.build.90-beta`
  - Fabric: Loader `>=0.16.0` (built with `0.20.1`) + Fabric API (`0.170.1+26.4.1`)
- **Gradle:** Included `./gradlew` wrapper (Gradle 9.9.4; no local Gradle install required)
- **Trainer (optional):** Python 3.12 with `numpy`, `torch`, `scikit-learn`, `onnx`, `onnxscript`, and `onnxruntime`

## Building & Testing

From the repository root:

```bash
# Run core unit tests (88 tests, including ONNX vs PureJava & batch parity, Tier 3 escalation, toggle burst tracker, Scaffold/AutoTotem/ChestStealer, click-timestamp FIFO, Anti-SeedCracker, hardening regressions, spear NoSlow, cancellation, Velocity, jitter, & queue coalescing)
./gradlew :core:test

# Build full Paper shadow JAR (~56 MB, bundles ONNX Runtime) -> paper/build/libs/ml-anticheat-paper-1.9.10.jar
# and slim Paper JAR (~661 KB, pure-Java fallback, no ONNX Runtime) -> paper/build/libs/ml-anticheat-paper-1.9.10-slim.jar
./gradlew :paper:shadowJar :paper:slimJar

# Build full Fabric mod JAR (~56 MB, bundles ONNX Runtime) -> fabric/build/libs/ml-anticheat-fabric-1.9.10.jar
# and slim Fabric JAR (~1.1 MB, pure-Java fallback, no ONNX Runtime) -> fabric/build/libs/ml-anticheat-fabric-1.9.10-slim.jar
./gradlew :fabric:build
```

> **Note:** Full JARs are ~55–56 MB because they bundle ONNX Runtime native libraries. Slim JARs (`-slim.jar`) omit ONNX Runtime and fall back transparently to `PureJavaInferenceEngine` (`model_weights.json`); prebuilt binaries for tagged releases are published under GitHub Releases.

## Commands

Requires permission `mlac.admin` (op by default on Paper) or gamemaster permissions on Fabric:

| Command | Description |
| --- | --- |
| `/mlac alerts` | Toggle in-game anti-cheat alerts for yourself (console always receives alerts). |
| `/mlac status` | Show inference backend, tracked players, total inferences, batch count/average size/fallback errors, coalesced/dropped windows, alerts, recorded windows, average inference time, queue depth, and auto-ban stats. |
| `/mlac pardon <player\|uuid>` | Unban directly from `banned-players.json` (by exact UUID or case-insensitive name, avoiding offline/hybrid UUID mismatches) and clear all anti-cheat state/evidence. |
| `/mlac clear <player\|uuid>` | Unconditionally clear all anti-cheat state, pending wave bans, and persisted evidence for a player. |
| `/mlac profile <player\|uuid>` | Show a player's live ping, ML window/score/buffer, active bait traps, and auto-ban evidence summary. |
| `/mlac reload` | Reload all config files without restarting the server (propagates `ScoringConfig` immediately to online players' `WindowScorer`s). |
| `/mlac record [player] <legit\|cheat\|stop>` | Record live 64-tick telemetry windows to `recordings/<label>.jsonl` for retraining. |

## Configuration

- **Paper:** `paper/src/main/resources/config.yml` (copied to the plugin data folder on first run), including `batch-max-size` / `batch-wait-ms`, `physics.velocity-*`, `physics.hitbox-*`, `physics.noslow-*`, `auto-ban.*`, and opt-in `anti-seedcracker.*` settings. For Paper's built-in ore obfuscation, merge [`paper/paper-world-defaults-antixray.yml`](paper/paper-world-defaults-antixray.yml) into your server's `config/paper-world-defaults.yml`.
- **Fabric:** Configuration JSON files are created under `config/mlac/` on first launch (including opt-in `antiseedcracker.json`).
- Custom models can be supplied without rebuilding by placing `model.onnx` or `model_weights.json` inside the plugin/mod data directory.

## Training Pipeline

`trainer/` contains everything used to build and evaluate the model:

```bash
cd trainer

# (Optional) Regenerate dataset.npz deterministically from synthetic profiles + live_recordings/
python generate_dataset.py --out dataset.npz --live-dir live_recordings --seed 42

# Train BehaviorConvGRU, evaluate held-out metrics, export model.onnx & model_weights.json
python train.py --data dataset.npz \
  --onnx-out ../core/src/main/resources/mlac/model.onnx \
  --weights-out ../core/src/main/resources/mlac/model_weights.json

# Stress-test the exported ONNX model under synthetic ping, jitter, stalls, and latency spikes
python eval_jitter.py --data dataset.npz --onnx ../core/src/main/resources/mlac/model.onnx
```

`trainer/dataset.npz` (`23,251` windows, shape `[23251, 64, 41]`, `float32`: `14,319` legit / `8,932` cheat / `8,151` live+bot) is included in the repository alongside:
- `trainer/live_recordings/legit.jsonl` (`5,519` windows: `96` original harness bot rows + `1,774` `trulyn` windows + `1,661` `MakarsBeast` ~190ms high-ping legit PvP windows + `1,599` expanded survival/PvP/sensitivity bot windows + `389` paired real-entity duel & real-eating windows).
- `trainer/live_recordings/cheat.jsonl` (`2,632` windows: `96` original harness bot rows + `326` `live_cheat_elytra_fly`, `185` `live_cheat_killaura`, `131` `live_cheat_boat_fly`, `91` `live_cheat_velocity` + `1,062` subtle/adversarial bot windows + `741` paired real-entity KillAura/SmoothAim/Velocity & real-NoSlow windows).

Legacy 34- and 38-feature live windows are padded to 41 features automatically by `generate_dataset.py` (with `useSpeedMult=1.0` default for older rows).

`train.py` uses a shared blocked temporal split (`trainer/common.py`, 7-window purge gap, `0` shared 16-tick chunks across train/val/test), dropout (`0.15`), mild label smoothing (`0.02`), ping/MSPT decorrelation on upsampled live training copies (`3×`), and 25% train-time packet-stall/jitter augmentation. On the current 41-feature model (`thr=0.85`):
- **Overall held-out (`n=3,591`):** `ROC-AUC = 0.999919`, `P = 100.00%`, `R = 97.80%`, **`FPR = 0.000% (0/2,320)`** (`0.043%` under `high_jitter`, `0.086%` under `extreme_spike`).
- **Synthetic held-out (`n=2,279`):** `ROC-AUC = 1.000000`, `P = 100.00%`, `R = 99.79%`, **`FPR = 0.000% (0/1,330)`**.
- **Live + bot held-out (`n=1,312`):** `ROC-AUC = 0.999398`, `P = 100.00%`, `R = 91.93%`, **`FPR = 0.000% (0/990)`** (`0.101%` under `high_jitter`, `0.202%` under `extreme_spike`).
- **Paired real-entity bot combat & item-use held-out:** `100.00%` TPR on `bot_real_cheat_killaura` (20/20), `bot_real_cheat_noslow` (23/23), `bot_real_cheat_smoothaim` (20/20), `bot_real_cheat_velocity` (20/20); **`0.00%` FPR** on `bot_real_legit_duel` (0/22) and `bot_real_legit_eat` (0/23).
- **Parity:** PyTorch vs ONNX Runtime max abs diff `5.96e-08`; ONNX vs PureJava max abs diff `6.15e-08`; ONNX dynamic batch vs single max abs diff `0.0`.

### Performance & Integration Benchmark (`v1.9.9` / `v1.9.8` baseline, Paper & Fabric `26.4.1`)
- **ONNX Runtime throughput (dynamic batching, `batchMaxSize=32, batchWaitMs=0`):**
  - Raw Java `OnnxInferenceEngine` (1 intra-op thread): `14.6k win/s` (`68.6 µs/win`) at `batch=1` → **`21.1k win/s` (`47.3 µs/win`, +45%)** at `batch=32` (exact `0.0` batch-vs-single parity).
  - End-to-end `AsyncAntiCheatEngine` bursts (10 waves, 2 workers, `queue-capacity: 1024`): **50 players** `32.8ms → 16.5ms` (**1.99×**), **100 players** `43.4ms → 32.3ms` (**1.34×**), **250 players** `107.3ms → 74.3ms` (**1.44×**), **500 players** `204.2ms → 141.7ms` (**1.44×**, `35.3k win/s`), reducing JNI calls from `5,000` to `169` (~29.6× fewer).
  - Slim JAR `PureJavaInferenceEngine` fallback reference: `~675 win/s` (`~1.48 ms/win`).
- **500-player synchronized burst (prior `batch=1` baseline):** `peakQ=54/1024`, tick `p50=0.569 ms` / `p95=1.632 ms` / `max=2.425 ms`, **`0` dropped windows (`0.0%`)**, `~13 MB` heap.
- **Real world-geometry Anti-ESP raycasts (`500` players, `625` chunks):** sub-millisecond (`0.11–0.77 ms`/update) up to `maxRaycasts=512`.
- **`ChunkBaitInjector` section rewriting (4 threads, `500` chunks):** `p50=37 µs`, `max=2.00 ms`, `0` errors.

### Current Limitations
- Live recordings still come mainly from **2 legit humans** (`trulyn`, `MakarsBeast`) and **1 cheat player** (`trulyn`) across 4 cheat types; broad public-server deployment needs more diverse players and cheat clients.
- Mild ping correlation on `live_cheat_velocity` (`91.7%` at `3ms` vs `80.0%` at `190ms`) because live Velocity cheat recordings are currently low-ping only.
- Under synthetic `extreme_spike` latency bursts, `blink_lag_abuse` drops to `0%` (since extreme TCP stalls mimic blink packets).
- Anti-ESP hides distant occluded players (and newly generated chunks with opt-in `anti-seedcracker`), not chests/tile entities or already-generated structures.
- Injected fake ore veins use multi-block random neighbor walks rather than exact vanilla blob generation or seed-correlated worldgen.
- Paper `26.4.1` (build 93) is live smoke-tested on `v1.9.10` (`backend=onnxruntime-batched`, `fallbacks=0`, `autoban=BAN`, clean reload & shutdown). Fabric `26.4.1` (loader 0.20.1) was live smoke-tested on prior builds; live boot verification of `v1.9.10`'s new `ConnectionMixin` / `LivingEntityMixin` and real multi-player PvP/cheat-client testing remain ongoing.

## License

This project is licensed under the **GNU Affero General Public License v3.0 or later** (`AGPL-3.0-or-later`). See [LICENSE](LICENSE) for the full text.
