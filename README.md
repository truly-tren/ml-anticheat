# ML Anti-Cheat

A hybrid machine-learning and deterministic physics anti-cheat for **Minecraft 26.4.1** (Java 25), supporting both **PaperMC** and **Fabric** servers from a shared `core` module.

It runs a lightweight 1D-CNN + GRU (`BehaviorConvGRU`) sequence classifier off the main server thread via **ONNX Runtime** (with an automatic **pure-Java fallback** using `model_weights.json`), paired with deterministic physics enforcement, specialist heuristic trackers, honeypot traps, and distance-gated Anti-ESP.

## Architecture

| Module | Description |
| --- | --- |
| `core/` | Shared 64-tick × 38-feature schema (`FeatureSchema`), async bounded worker pool (`AsyncAntiCheatEngine`), multi-window scorer + decaying suspicion buffer (`WindowScorer`, `ScoringConfig`), ONNX Runtime & pure-Java inference engines (`ModelLoader`), hardened Ping/Pong latency tracker (`RttTracker`), deterministic `PhysicsState`, `AutoBanEngine`, `BaritoneDetector`, `AttributeSwapDetector`, `MiningBehaviorTracker`, `HoneypotOreTrap`, `HoneypotEspTrap`, `AntiEspState`, and embedded model artifacts (`model.onnx`, `model_weights.json`). |
| `paper/` | PaperMC 26.4.1 plugin (`MlAntiCheatPaper`) using Mojang-mapped NMS, a Netty `ChannelInitializeListenerHolder` packet tap, `ChunkBaitInjector` (packet-level chunk section injection), and authoritative explosion clearing (`EntityExplodeEvent` / `BlockExplodeEvent`). Includes `paper-world-defaults-antixray.yml` template for Paper engine-mode 2 anti-xray. |
| `fabric/` | Fabric 26.4.1 server-side mod (`MlAntiCheatFabric`) using Fabric Mixins (`mlac.mixins.json`), `ChunkBaitInjector` (`ServerCommonPacketListenerImplMixin`), `ServerExplosionMixin`, and jar-in-jar bundled `core` + ONNX Runtime. |
| `trainer/` | PyTorch training pipeline (`train.py`), hybrid synthetic + live dataset generator (`generate_dataset.py`), synthetic ping/jitter stress evaluator (`eval_jitter.py`), prebuilt dataset (`dataset.npz`), live + test-harness telemetry recordings (`live_recordings/`), and a raw-TCP Minecraft 26.4.1 client harness (`RawTcpMcClient.java`). |

## Features

- **Async ML Behavioral Detection (`BehaviorConvGRU`):**
  - 64-tick sliding windows with 38 features covering movement kinematics, rotation velocity/acceleration/jerk, mouse GCD error, combat reach/angles, block break timing, placement snaps, slot switches, ping, server MSPT, packet cadence, Levitation/Slow Falling effects, special blocks (slime/honey/cobweb/powder snow/scaffolding), and hurt/knockback state.
  - Bounded off-thread queue using **staggered join evaluation phases** (`floorMod(uuid, stride)`) and **per-player latest-window coalescing** (each player occupies at most one pending immutable snapshot slot, replacing stale snapshots in place with fair FIFO turn, separate `MLAC-Recorder` executor so `/mlac record` never drops samples, and clean disconnect cancellation). Missing/coalesced/dropped inference never updates `WindowScorer`.
  - Alert-only option (`NONE`), legacy `KICK`, or default `AUTOBAN` (routes ML signals into the multi-signal `AutoBanEngine`), with MSPT lag grace and high-ping score scaling.
  - Transparent fallback from ONNX Runtime (`model.onnx`) to pure-Java inference (`model_weights.json`), plus **dynamic batching** (`onnxruntime-batched`, configurable via `batch-max-size` and `batch-wait-ms`) that packs queued player windows into a single `[B, 64, 38]` ONNX tensor call (auto-detecting dynamic vs static `[1, 64, 38]` models and falling back per-window on batch errors).
  - Suppresses ML evaluation during server-verified firework rocket boosts (`onFireworkBoost`) and capped **airborne** velocity launches (`onVelocityLaunch` / `setServerImpulseActive`) until the 64-tick window clears post-landing. Grounded impulses and normal/strong melee knockback never lock ML suppression or AutoBan grace indefinitely.
- **Deterministic Physics Layer (`PhysicsState`):**
  - NoFall verification against real server block collisions (optional real fall damage enforcement).
  - Fly / Hover / Ascend detection with gravity-aware ascend checks (`dy >= prevDy - 0.02`), extended post-glide tail grace (`30t`) for `Elytra → Mace` arcs, and optional safe-ground setback.
  - Firework-aware `ElytraFly` check catching sustained dead-flat hover (`|dy| < 0.015`) and zero-acceleration locked climbs while exempting firework boosts, Riptide, water, vehicles, and lag.
  - **Blatant-only Velocity / Anti-KB check:** tracks server-sent `ClientboundSetEntityMotionPacket` and `ClientboundAddEntityMotionPacket.impulse()` displacement over a ping-compensated window (`clamp(round(ping/50) + 2, 2..12) + 6` ticks) without overwriting pending checks during spam hits. Flags strictly blatant cancellations over 3 consecutive hits (`<= 20%` upward KB with open ceiling, or `>= 0.50 b/t` horizontal blast reduced to `<= 0.05b` with no wall) while exempting ceilings, walls, liquids, climbables, special blocks, shield blocking, elytra, vehicles, `ping > 350ms`/NaN, and server lag (`mspt > 70`).
  - Combat **Reach** (respects Spear `DataComponents.ATTACK_RANGE` / `ENTITY_INTERACTION_RANGE`, active launch margins, and a 3D speed margin for fast Mace dives), **Hitboxes** (crosshair ray-to-AABB miss check), **NoSlow** (sustained high ground speed while eating/drinking/shielding/drawing bows, honoring MC 26.4.1 `DataComponents.USE_EFFECTS` so spears with `canSprint=true, speedMultiplier=1.0f` and other full-speed items never false-flag), airborne horizontal **Speed**, packet **Timer** rate, and **FastBreak** (with `serverMspt`/ping grace).
  - **Active Violation Cancellation (`cancel-violations: true`):** Cancels violating attacks (Reach, Hitboxes, Honeypot ESP), impossible breaks (FastBreak with block resync, Honeypot bait ores), stops ElytraFly gliding (`stopFallFlying()`), pulls back Fly, Speed, Timer, and NoSlow violations to the last safe position, and re-applies knockback (packet + bounded collision-checked push) on confirmed blatant Anti-KB (`velocityStreak >= 3`) — continuing to enforce repeated violations during the 2-second alert cooldown.
  - MC 26.4.1 velocity/impulse tracking via `ClientboundAddEntityMotionPacket` (`ServerExplosion` for Wind Burst, Wind Charge, TNT, Crystals, Anchors), magnitude-gated `ClientboundSetEntityMotionPacket`, `ClientboundExplodePacket`, Spear `STAB`, `isIgnoringFallDamageFromCurrentImpulse()`, and `isInPostImpulseGraceTime()`.
- **Specialists & Honeypots:**
  - `BaritoneDetector` — voxel-center alignment, cardinal yaw/pitch lock, and low-variance movement/rotation detection.
  - `AttributeSwapDetector` — detects automated/macro attribute-swap round-trips (`SetCarriedItem A→B → Attack → B→A`) with sub-8ms packet-sandwich or low-variance timing detection (lag/ping-gated, ignores normal human swaps).
  - `MiningBehaviorTracker` — hidden-vein X-Ray / CaveFinder heuristic (ignores cave-exposed ores and deduplicates veins).
  - `HoneypotEspTrap` — synthetic client-side hidden bait entity placed inside solid occluding blocks behind walls (dual eye+feet occlusion verified at spawn, every tick, and on attack; skipped/despawned when gliding, airborne-launching, within 8 blocks, or on line of sight) to catch KillAura / ESP / tracers (Paper & Fabric).
  - `HoneypotOreTrap` + `ChunkBaitInjector` — scatters multiple adaptive fake bait ore veins matching the player's dimension/Y-level/target ore directly inside `ClientboundLevelChunkWithLightPacket` section bytes on chunk load (zero pop-in), and authoritatively clears/restores affected veins on TNT/bed/anchor/crystal explosions even beyond the 64-block explosion packet radius (Paper & Fabric).
- **Automated Permanent Ban Engine (`AutoBanEngine`):**
  - Evidence-tiered permanent bans (`BAN` default, plus `WAVE` and `SHADOW` modes) with no temp-ban ladder required.
  - **Tier 1:** 2+ hidden ESP bait attacks (`HoneypotEspTrap`) or 2+ distinct buried bait ore hits (`HoneypotOreTrap`).
  - **Tier 2:** Consensus score (`>= 100` points) — 4+ cooldown-separated deterministic physics violations (`25 pts` each) or corroborated signals; ML and each specialist are individually capped at `50`, so probabilistic signals require independent corroboration.
  - Fail-closed safety gates: MSPT lag freeze + post-lag cooldown, tiered ping gate (`<= 250 ms` normal, `250–600 ms` half weight & 2× cooldown + 5s honeypot cooldown, `> 600 ms` / NaN suppressed) backed by hardened negative-ID Ping/Pong `RttTracker` (defeats selective KeepAlive spoofing and Pong withholding), grace-window gates (strictly for join/teleport/respawn/gamemode/world-change/bounce blocks — never PvP KB hits), one-shot ban latch, server-wide anomaly circuit breaker, and JSONL evidence logs at `evidence/bans.jsonl`.
- **Distance-Gated Anti-ESP (`AntiEspState`):**
  - Players closer than `min-distance` (default 16 blocks) remain visible; distant occluded players are hidden with hysteresis and a hard per-update raycast budget.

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
# Run core unit tests (61 tests, including ONNX vs PureJava & batch parity, spear NoSlow, cancellation, Velocity, jitter, & queue coalescing)
./gradlew :core:test

# Build full Paper shadow JAR (~56 MB, bundles ONNX Runtime) -> paper/build/libs/ml-anticheat-paper-1.9.8.jar
# and slim Paper JAR (~604 KB, pure-Java fallback, no ONNX Runtime) -> paper/build/libs/ml-anticheat-paper-1.9.8-slim.jar
./gradlew :paper:shadowJar :paper:slimJar

# Build full Fabric mod JAR (~56 MB, bundles ONNX Runtime) -> fabric/build/libs/ml-anticheat-fabric-1.9.8.jar
# and slim Fabric JAR (~1.0 MB, pure-Java fallback, no ONNX Runtime) -> fabric/build/libs/ml-anticheat-fabric-1.9.8-slim.jar
./gradlew :fabric:build
```

> **Note:** Full JARs are ~55–56 MB because they bundle ONNX Runtime native libraries. Slim JARs (`-slim.jar`) omit ONNX Runtime and fall back transparently to `PureJavaInferenceEngine` (`model_weights.json`); prebuilt binaries for tagged releases are published under GitHub Releases.

## Commands

Requires permission `mlac.admin` (op by default on Paper) or gamemaster permissions on Fabric:

| Command | Description |
| --- | --- |
| `/mlac alerts` | Toggle in-game anti-cheat alerts for yourself (console always receives alerts). |
| `/mlac status` | Show inference backend, tracked players, total inferences, batch count/average size, coalesced/dropped windows, alerts, recorded windows, average inference time, queue depth, and auto-ban stats. |
| `/mlac pardon <player\|uuid>` | Unban directly from `banned-players.json` (by exact UUID or case-insensitive name, avoiding offline/hybrid UUID mismatches) and clear all anti-cheat state/evidence. |
| `/mlac clear <player\|uuid>` | Unconditionally clear all anti-cheat state, pending wave bans, and persisted evidence for a player. |
| `/mlac profile <player\|uuid>` | Show a player's live ping, ML window/score/buffer, active bait traps, and auto-ban evidence summary. |
| `/mlac reload` | Reload all config files without restarting the server. |
| `/mlac record [player] <legit\|cheat\|stop>` | Record live 64-tick telemetry windows to `recordings/<label>.jsonl` for retraining. |

## Configuration

- **Paper:** `paper/src/main/resources/config.yml` (copied to the plugin data folder on first run), including `batch-max-size` / `batch-wait-ms`, `physics.velocity-*`, `physics.hitbox-*`, `physics.noslow-*`, and `auto-ban.*` settings. For Paper's built-in ore obfuscation, merge [`paper/paper-world-defaults-antixray.yml`](paper/paper-world-defaults-antixray.yml) into your server's `config/paper-world-defaults.yml`.
- **Fabric:** Configuration JSON files are created under `config/mlac/` on first launch.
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

`trainer/dataset.npz` (`19,160` windows, shape `[19160, 64, 38]`, `float32`: `12,331` legit / `6,829` cheat / `4,360` live) is included in the repository alongside:
- `trainer/live_recordings/legit.jsonl` (`3,531` windows: `96` test-harness bot rows + `1,774` `trulyn` windows across Wind Burst, Spear Lunge, Mace Elytra PvP, Elytra glide, and v2 legit gameplay + `1,661` `MakarsBeast` ~190ms high-ping legit PvP windows).
- `trainer/live_recordings/cheat.jsonl` (`829` windows: `96` test-harness bot rows + `326` `live_cheat_elytra_fly`, `185` `live_cheat_killaura` including standing KillAura+Velocity, `131` `live_cheat_boat_fly`, and `91` `live_cheat_velocity`).

Legacy 34-feature live windows are zero-padded to 38 features automatically by `generate_dataset.py`.

`train.py` uses a blocked temporal split with a 7-window purge gap (`0` shared 16-tick chunks across train/val/test) plus ping/MSPT decorrelation on augmented live training copies to prevent localhost latency shortcuts. On the current `v1.9.8` model (`thr=0.85`):
- **Overall held-out (`n=3,686`):** `ROC-AUC = 0.997283`, `P = 99.57%`, `R = 97.90%`, `FPR = 0.200% (5/2,497)` (`0.160%` at `thr=0.90`).
- **Synthetic held-out (`n=2,794`):** `ROC-AUC = 0.999999`, `P = 99.81%`, `R = 100.00%`, `FPR = 0.115% (2/1,737)`.
- **Live-only held-out (`n=892`):** `ROC-AUC = 0.965500`, `P = 97.27%`, `R = 81.06%`, `FPR = 0.395% (3/760)` (`0.000% (0/760)` under `high_jitter` and `extreme_spike`).
- **Intense synthetic stress suite (`n=2,800` legit + `2,400` cheat across `0–200%` sens, controller/cinematic aim, intense PvP, spear charge, and high ping):** `ROC-AUC = 0.99565`, `P = 100.00%`, `R = 93.54%`, `FPR = 0.000% (0/2,800)`.
- **Parity:** PyTorch vs ONNX Runtime max abs diff `9.65e-08`; ONNX vs PureJava max abs diff `6.73e-08`; ONNX dynamic batch vs single max abs diff `0.0`.

### Performance & Integration Benchmark (`v1.9.8`, Paper & Fabric `26.4.1`)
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
- Under synthetic `extreme_spike` latency bursts, `blink_lag_abuse` drops to `0%` and synthetic `anti_knockback_velocity` drops to `16.36%`.
- Both Paper `26.4.1` and Fabric `26.4.1` are live smoke-tested (`ChunkBaitInjector`, `RttTracker`, `VELOCITY`, `ServerExplosionMixin`, coalescing queue); live tests against real multi-player human PvP & third-party cheat clients remain ongoing for v2.

## License

This project is licensed under the **GNU Affero General Public License v3.0 or later** (`AGPL-3.0-or-later`). See [LICENSE](LICENSE) for the full text.
