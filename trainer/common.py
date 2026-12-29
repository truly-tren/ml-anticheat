"""
Shared constants and leak-free split logic for the ML Anti-Cheat training pipeline.
Single source of truth imported by train.py and eval_jitter.py so they never drift.
"""

from __future__ import annotations

import numpy as np

WINDOW_SIZE = 64
NUM_FEATURES = 41
LEGACY_NUM_FEATURES_38 = 38
LEGACY_NUM_FEATURES = 34
PURGE_GAP = 7  # >= 64 ticks / 10-tick stride (zero shared ticks across boundaries)

# Feature indices matching com.mlac.core.FeatureSchema
F_DX, F_DY, F_DZ, F_HSPEED, F_VACCEL = 0, 1, 2, 3, 4
F_ONGROUND, F_LIQUID, F_CLIMB, F_GLIDE, F_VEHICLE = 5, 6, 7, 8, 9
F_SPEED_MOD, F_JUMP_MOD, F_MFLAGS = 10, 11, 12
F_DYAW, F_DPITCH, F_AVEL, F_AACCEL, F_AJERK = 13, 14, 15, 16, 17
F_GCD_YAW, F_GCD_PITCH, F_ATK, F_ATK_INT, F_TDIST, F_TANG = 18, 19, 20, 21, 22, 23
F_BRK_RATIO, F_BRK_DONE, F_BRK_CAD = 24, 25, 26
F_PLC_SNAP, F_PLC_FLAG, F_SLOT = 27, 28, 29
F_PING, F_MSPT, F_PKT_INT, F_PKTS_TICK = 30, 31, 32, 33
F_LEVITATION, F_SLOW_FALL, F_SPECIAL_BLOCK, F_HURT = 34, 35, 36, 37
F_IS_USING_ITEM, F_USE_SPEED_MULT, F_EXPECTED_VEL_MAG = 38, 39, 40


def blocked_temporal_split(
    data: np.lib.npyio.NpzFile,
    seed: int = 42,
    purge_gap: int = PURGE_GAP,
) -> tuple[np.ndarray, np.ndarray, np.ndarray, int]:
    """
    Build deterministic (train_idx, val_idx, test_idx, purged_count) arrays.
    - Synthetic profiles: stratified random 70/15/15 split per profile.
    - Live recordings: whole-session split when >= 5 runs exist, otherwise
      chronological split inside each run with a purge gap at boundaries.
    """
    y = data["y"].astype(np.float32)
    meta = data["meta"]
    is_live = data["is_live"].astype(bool) if "is_live" in data.files else np.zeros(len(y), dtype=bool)
    groups = data["groups"] if "groups" in data.files else np.array([f"fallback::{meta[i]}::{i}" for i in range(len(y))])
    seqs = data["seq"].astype(np.int32) if "seq" in data.files else np.zeros(len(y), dtype=np.int32)

    rng = np.random.default_rng(seed)
    train_idx: list[np.ndarray] = []
    val_idx: list[np.ndarray] = []
    test_idx: list[np.ndarray] = []
    purged_count = 0

    for prof in sorted(set(str(p) for p in meta)):
        prof_idx = np.where(meta == prof)[0]
        live_in_prof = prof_idx[is_live[prof_idx]]
        synth_in_prof = prof_idx[~is_live[prof_idx]]

        if len(synth_in_prof) > 0:
            rng.shuffle(synth_in_prof)
            nt = int(len(synth_in_prof) * 0.70)
            nv = int(len(synth_in_prof) * 0.15)
            train_idx.append(synth_in_prof[:nt])
            val_idx.append(synth_in_prof[nt:nt + nv])
            test_idx.append(synth_in_prof[nt + nv:])

        if len(live_in_prof) > 0:
            prof_groups = sorted(set(str(g) for g in groups[live_in_prof]))
            if len(prof_groups) >= 5:
                rng.shuffle(prof_groups)
                nt_g = max(1, int(round(len(prof_groups) * 0.65)))
                nv_g = max(1, int(round(len(prof_groups) * 0.15)))
                train_g = set(prof_groups[:nt_g])
                val_g = set(prof_groups[nt_g:nt_g + nv_g])
                test_g = set(prof_groups[nt_g + nv_g:])
                if not test_g and len(val_g) > 1:
                    test_g.add(sorted(val_g)[-1])
                    val_g.remove(sorted(val_g)[-1])
                for g in prof_groups:
                    g_idx = live_in_prof[groups[live_in_prof] == g]
                    if g in train_g:
                        train_idx.append(g_idx)
                    elif g in val_g:
                        val_idx.append(g_idx)
                    else:
                        test_idx.append(g_idx)
            else:
                for g in prof_groups:
                    g_idx = live_in_prof[groups[live_in_prof] == g]
                    order = np.argsort(seqs[g_idx])
                    g_idx = g_idx[order]
                    m = len(g_idx)
                    if m < (purge_gap * 2 + 12):
                        train_idx.append(g_idx)
                        continue
                    tr_end = int(m * 0.60)
                    va_start = tr_end + purge_gap
                    va_end = va_start + max(4, int(m * 0.15))
                    te_start = va_end + purge_gap
                    if te_start >= m:
                        te_start = tr_end + purge_gap
                        if te_start < m:
                            train_idx.append(g_idx[:tr_end])
                            test_idx.append(g_idx[te_start:])
                            purged_count += te_start - tr_end
                        else:
                            train_idx.append(g_idx)
                    else:
                        train_idx.append(g_idx[:tr_end])
                        val_idx.append(g_idx[va_start:va_end])
                        test_idx.append(g_idx[te_start:])
                        purged_count += (va_start - tr_end) + (te_start - va_end)

    tr = np.concatenate(train_idx) if train_idx else np.array([], dtype=int)
    va = np.concatenate(val_idx) if val_idx else np.array([], dtype=int)
    te = np.concatenate(test_idx) if test_idx else np.array([], dtype=int)
    return tr, va, te, purged_count


def unique_live_players(groups: np.ndarray, is_live: np.ndarray, y: np.ndarray, label: int) -> list[str]:
    """Extract sorted unique player names from group IDs ('profile::player::session')."""
    players: set[str] = set()
    mask = is_live & (y.astype(int) == label)
    for g in groups[mask]:
        parts = str(g).split("::")
        if len(parts) >= 2:
            players.add(parts[1])
    return sorted(players)
