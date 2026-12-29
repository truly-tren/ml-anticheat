#!/usr/bin/env python3
"""
Hybrid synthetic + live-server dataset generator for ML Anti-Cheat (Minecraft 26.4.1).
Matches com.mlac.core.FeatureSchema exactly: [N, 64, 38] float32.

Ingests any real JSONL windows recorded from Paper/Fabric 26.4.1 via `/mlac record`
or the raw-TCP test client harness (--live-dir <path>).
"""

from __future__ import annotations

import argparse
import json
from pathlib import Path
import numpy as np
from common import (
    F_AACCEL, F_AJERK, F_ATK, F_ATK_INT, F_AVEL, F_BRK_CAD, F_BRK_DONE, F_BRK_RATIO,
    F_CLIMB, F_DPITCH, F_DX, F_DY, F_DYAW, F_DZ, F_EXPECTED_VEL_MAG, F_GCD_PITCH, F_GCD_YAW, F_GLIDE,
    F_HSPEED, F_HURT, F_IS_USING_ITEM, F_JUMP_MOD, F_LEVITATION, F_LIQUID, F_MFLAGS, F_MSPT,
    F_ONGROUND, F_PING, F_PKT_INT, F_PKTS_TICK, F_PLC_FLAG, F_PLC_SNAP, F_SLOT,
    F_SLOW_FALL, F_SPECIAL_BLOCK, F_SPEED_MOD, F_TANG, F_TDIST, F_USE_SPEED_MULT, F_VACCEL, F_VEHICLE,
    LEGACY_NUM_FEATURES, LEGACY_NUM_FEATURES_38, NUM_FEATURES, WINDOW_SIZE,
)


def wrap_deg(d: np.ndarray | float) -> np.ndarray | float:
    return (d + 180.0) % 360.0 - 180.0


def apply_kinematics(w: np.ndarray) -> None:
    """Fill derived kinematic columns (horizSpeed, vertAccel, angVel, angAccel, angJerk)."""
    w[:, F_HSPEED] = np.clip(np.hypot(w[:, F_DX], w[:, F_DZ]), 0.0, 4.0)
    prev_dy = np.concatenate([[w[0, F_DY]], w[:-1, F_DY]])
    w[:, F_VACCEL] = np.clip(w[:, F_DY] - prev_dy, -4.0, 4.0)

    w[:, F_AVEL] = np.clip(np.hypot(w[:, F_DYAW], w[:, F_DPITCH]), 0.0, 360.0)
    prev_av = np.concatenate([[w[0, F_AVEL]], w[:-1, F_AVEL]])
    w[:, F_AACCEL] = np.clip(w[:, F_AVEL] - prev_av, -360.0, 360.0)
    prev_aa = np.concatenate([[w[0, F_AACCEL]], w[:-1, F_AACCEL]])
    w[:, F_AJERK] = np.clip(w[:, F_AACCEL] - prev_aa, -720.0, 720.0)


def apply_network(w: np.ndarray, rng: np.random.Generator, ping_lo: float, ping_hi: float, jitter_scale: float = 1.0, mspt_spike: bool = False) -> None:
    base_ping = rng.uniform(ping_lo, ping_hi)
    ping_noise = rng.normal(0.0, max(1.0, base_ping * 0.08 * jitter_scale), WINDOW_SIZE)
    w[:, F_PING] = np.clip(base_ping + ping_noise, 0.0, 1000.0)

    if mspt_spike and rng.random() < 0.7:
        base_mspt = rng.uniform(35.0, 95.0)
    else:
        base_mspt = rng.uniform(0.5, 36.0)
    w[:, F_MSPT] = np.clip(base_mspt + rng.normal(0.0, 2.5, WINDOW_SIZE), 0.2, 200.0)

    # Normal packet delivery: ~50ms nominal, or bursty under high ping/jitter
    pkt_int = np.full(WINDOW_SIZE, 50.0, dtype=np.float32)
    pkts_tick = np.ones(WINDOW_SIZE, dtype=np.float32)

    if base_ping > 60.0 or jitter_scale > 1.2:
        t = 0
        while t < WINDOW_SIZE:
            r = rng.random()
            if r < 0.14 * jitter_scale and t + 1 < WINDOW_SIZE:
                # Delay burst: 0 packets on tick t, 2-3 packets arriving on next tick
                stall = int(rng.integers(1, min(4, WINDOW_SIZE - t + 1)))
                for k in range(stall):
                    if t + k < WINDOW_SIZE:
                        pkts_tick[t + k] = 0.0
                        pkt_int[t + k] = rng.uniform(90.0, 240.0)
                if t + stall < WINDOW_SIZE:
                    pkts_tick[t + stall] = float(min(5, stall + 1))
                    pkt_int[t + stall] = rng.uniform(2.0, 24.0)
                t += stall + 1
            else:
                pkt_int[t] = np.clip(50.0 + rng.normal(0.0, 8.0 * jitter_scale), 12.0, 140.0)
                pkts_tick[t] = 1.0
                t += 1
    else:
        pkt_int = np.clip(50.0 + rng.normal(0.0, 4.5, WINDOW_SIZE), 32.0, 72.0)

    w[:, F_PKT_INT] = pkt_int
    w[:, F_PKTS_TICK] = pkts_tick


def mc_sens_to_gcd(sens_pct: float) -> float:
    """Exact Minecraft mouse sensitivity (0..200%) -> yaw/pitch angular step in degrees."""
    s = sens_pct / 200.0
    f = s * 0.6 + 0.2
    return float(f * f * f * 8.0 * 0.15)


def sample_sens_step(rng: np.random.Generator) -> float:
    """Sample realistic mouse sensitivity steps across the full 0-200% MC range."""
    r = rng.random()
    if r < 0.18:
        return mc_sens_to_gcd(float(rng.uniform(0.0, 28.0)))     # ultra-low (0.01 - 0.06 deg)
    if r < 0.78:
        return mc_sens_to_gcd(float(rng.uniform(28.0, 125.0)))   # normal (0.06 - 0.85 deg)
    return mc_sens_to_gcd(float(rng.uniform(125.0, 200.0)))      # high/extreme (0.85 - 3.29 deg)


def human_rotation(w: np.ndarray, rng: np.random.Generator, sens_step: float, chaos: float = 1.0) -> None:
    """Realistic quantized mouse movement with sensitivity-aware GCD error and natural inertia."""
    # Scale raw counts inversely for extreme sensitivities so real turning speed stays human-like
    count_scale = float(np.clip(0.15 / max(sens_step, 0.015), 0.25, 9.0))
    yaw_counts = rng.normal(0.0, 6.0 * chaos * count_scale, WINDOW_SIZE)
    pitch_counts = rng.normal(0.0, 3.0 * chaos * count_scale, WINDOW_SIZE)
    # Smooth slightly for human hand inertia
    kernel = np.array([0.2, 0.6, 0.2], dtype=np.float32)
    yaw_counts = np.round(np.convolve(yaw_counts, kernel, mode="same"))
    pitch_counts = np.round(np.convolve(pitch_counts, kernel, mode="same"))

    w[:, F_DYAW] = np.clip(yaw_counts * sens_step, -180.0, 180.0)
    w[:, F_DPITCH] = np.clip(pitch_counts * sens_step, -180.0, 180.0)
    # Float rounding / extreme sens causes slightly broader GCD error tails than mid sens
    if sens_step < 0.055 or sens_step > 0.80:
        base_err, hi_err = 0.045, 0.24
    else:
        base_err, hi_err = 0.015, 0.14
    w[:, F_GCD_YAW] = np.clip(np.abs(rng.normal(base_err, 0.03, WINDOW_SIZE)), 0.0, hi_err)
    w[:, F_GCD_PITCH] = np.clip(np.abs(rng.normal(base_err, 0.03, WINDOW_SIZE)), 0.0, hi_err)


def gen_legit_window(profile: str, rng: np.random.Generator) -> np.ndarray:
    w = np.zeros((WINDOW_SIZE, NUM_FEATURES), dtype=np.float32)
    w[:, F_ONGROUND] = 1.0
    w[:, F_SPEED_MOD] = 1.0
    w[:, F_ATK_INT] = 40.0
    w[:, F_BRK_CAD] = 40.0
    w[:, F_USE_SPEED_MULT] = 1.0

    sens_step = sample_sens_step(rng)
    heading = rng.uniform(-np.pi, np.pi)

    if profile == "walk_sprint_jump":
        sprint = rng.random() < 0.65
        speed = rng.uniform(0.24, 0.31) if sprint else rng.uniform(0.16, 0.22)
        speed_amp = int(rng.choice([-1, -1, -1, 0, 1]))
        jump_amp = int(rng.choice([-1, -1, -1, 0, 1]))
        speed_mod = 1.0 + (0.2 * (speed_amp + 1) if speed_amp >= 0 else 0.0) + (0.3 if sprint else 0.0)
        speed *= (1.0 + (0.2 * (speed_amp + 1) if speed_amp >= 0 else 0.0))
        w[:, F_SPEED_MOD] = speed_mod
        w[:, F_JUMP_MOD] = float(jump_amp + 1) if jump_amp >= 0 else 0.0
        w[:, F_MFLAGS] = 1.0 if sprint else rng.choice([0.0, -0.5])

        jump_phase = -1
        straight_walk = rng.random() < 0.25
        for t in range(WINDOW_SIZE):
            heading += rng.normal(0.0, 0.01 if straight_walk else 0.08)
            sp = speed * rng.uniform(0.95 if straight_walk else 0.85, 1.04 if straight_walk else 1.08)
            if not straight_walk and jump_phase < 0 and rng.random() < 0.08:
                jump_phase = 0
            if jump_phase >= 0:
                w[t, F_ONGROUND] = 0.0
                v0 = 0.42 + (0.1 * (jump_amp + 1) if jump_amp >= 0 else 0.0)
                w[t, F_DY] = v0 - 0.08 * jump_phase
                sp *= 1.15 if sprint else 1.0
                jump_phase += 1
                if jump_phase > 11 or w[t, F_DY] < -0.55:
                    jump_phase = -1
            w[t, F_DX] = np.cos(heading) * sp
            w[t, F_DZ] = np.sin(heading) * sp
        human_rotation(w, rng, sens_step, chaos=0.4 if straight_walk else 1.0)
        apply_network(w, rng, 0.0, 110.0, jitter_scale=1.0)

    elif profile == "stairs_water_elytra_vehicle":
        mode = rng.choice(["stairs", "water", "elytra", "elytra_swap", "vehicle", "climb"])
        if mode == "stairs":
            w[:, F_SPEED_MOD] = 1.3
            w[:, F_MFLAGS] = 1.0
            for t in range(WINDOW_SIZE):
                sp = rng.uniform(0.20, 0.30)
                w[t, F_DX] = np.cos(heading) * sp
                w[t, F_DZ] = np.sin(heading) * sp
                w[t, F_DY] = 0.5 if (t % 3 == 0) else 0.0
                w[t, F_ONGROUND] = 1.0 if (t % 3 != 1) else 0.0
            human_rotation(w, rng, sens_step, 1.1)
        elif mode == "water":
            w[:, F_LIQUID] = 1.0
            w[:, F_ONGROUND] = 0.0
            dolphin = rng.random() < 0.3
            w[:, F_SPEED_MOD] = 1.8 if dolphin else 1.0
            sp_base = rng.uniform(0.22, 0.48) if dolphin else rng.uniform(0.08, 0.22)
            for t in range(WINDOW_SIZE):
                heading += rng.normal(0.0, 0.1)
                w[t, F_DX] = np.cos(heading) * sp_base * rng.uniform(0.8, 1.1)
                w[t, F_DZ] = np.sin(heading) * sp_base * rng.uniform(0.8, 1.1)
                w[t, F_DY] = rng.normal(0.0, 0.06)
            human_rotation(w, rng, sens_step, 0.9)
        elif mode == "elytra":
            w[:, F_GLIDE] = 1.0
            w[:, F_ONGROUND] = 0.0
            if rng.random() < 0.40:
                # Vanilla Elytra steady-state equilibrium/terminal glide (lift + drag = gravity, pitch ~0 to -10 deg)
                eq_dy = float(rng.uniform(-0.22, -0.055))
                eq_sp = float(rng.uniform(0.32, 1.05))
                apply_network(w, rng, 0.0, 140.0, jitter_scale=1.1)
                for t in range(WINDOW_SIZE):
                    pkts = max(0.0, w[t, F_PKTS_TICK])
                    mult = min(2.0, pkts)
                    heading += rng.normal(0.0, 0.015)
                    w[t, F_DX] = np.cos(heading) * eq_sp * mult
                    w[t, F_DZ] = np.sin(heading) * eq_sp * mult
                    w[t, F_DY] = (eq_dy + rng.normal(0.0, 0.004)) * mult
                if rng.random() < 0.50:
                    human_rotation(w, rng, sens_step, 0.35)
                apply_kinematics(w)
                return w
            sp_base = rng.uniform(0.65, 1.95)
            # Realistic vanilla Elytra gravity curve / firework climb (varying dy & accel)
            dy_cur = rng.uniform(-0.35, 0.25)
            for t in range(WINDOW_SIZE):
                heading += rng.normal(0.0, 0.05)
                sp = max(0.35, sp_base + rng.normal(0.0, 0.12))
                w[t, F_DX] = np.cos(heading) * sp
                w[t, F_DZ] = np.sin(heading) * sp
                if rng.random() < 0.08:
                    dy_cur += rng.uniform(0.15, 0.55)  # firework/pitch-up pull
                else:
                    dy_cur += rng.uniform(-0.10, 0.06)
                dy_cur = float(np.clip(dy_cur, -1.8, 1.2))
                w[t, F_DY] = dy_cur
            human_rotation(w, rng, sens_step, 0.8)
        elif mode == "elytra_swap":
            # Legit repeated Elytra <-> Chestplate swapping mid-air (ballistic gravity / momentum arcs)
            w[:, F_ONGROUND] = 0.0
            period = int(rng.choice([6, 8, 12, 16, 20, 28]))
            sp_base = rng.uniform(0.35, 1.65)
            dy_cur = rng.uniform(-0.35, 0.45)
            for t in range(WINDOW_SIZE):
                gliding = (t % period) < (period // 2)
                w[t, F_GLIDE] = 1.0 if gliding else 0.0
                if t % (period // 2) == 0:
                    w[t, F_SLOT] = float(rng.choice([1.0, 2.0]))
                heading += rng.normal(0.0, 0.07)
                sp = max(0.18, sp_base * (1.0 if gliding else 0.72) + rng.normal(0.0, 0.08))
                w[t, F_DX] = np.cos(heading) * sp
                w[t, F_DZ] = np.sin(heading) * sp
                # Always changes under gravity (never flat dy=0 hover)
                dy_cur = dy_cur - rng.uniform(0.04, 0.09)
                if dy_cur < -1.35:
                    dy_cur = rng.uniform(0.15, 0.55)
                w[t, F_DY] = dy_cur
            human_rotation(w, rng, sens_step, 1.0)
        elif mode == "vehicle":
            w[:, F_VEHICLE] = 1.0
            w[:, F_ONGROUND] = 1.0
            sp_base = rng.uniform(0.35, 0.95)
            for t in range(WINDOW_SIZE):
                heading += rng.normal(0.0, 0.04)
                w[t, F_DX] = np.cos(heading) * sp_base * rng.uniform(0.9, 1.05)
                w[t, F_DZ] = np.sin(heading) * sp_base * rng.uniform(0.9, 1.05)
            human_rotation(w, rng, sens_step, 0.8)
        else:  # climb
            w[:, F_CLIMB] = 1.0
            w[:, F_ONGROUND] = 0.0
            w[:, F_DY] = rng.uniform(0.08, 0.14)
            w[:, F_DX] = rng.normal(0.0, 0.04, WINDOW_SIZE)
            w[:, F_DZ] = rng.normal(0.0, 0.04, WINDOW_SIZE)
            human_rotation(w, rng, sens_step, 0.9)
        apply_network(w, rng, 20.0, 140.0, jitter_scale=1.1)

    elif profile == "eff5_haste_mining":
        # Efficiency V + Haste II: instamine or very fast legal breaks -> breakDurationRatio >= 0.95
        human_rotation(w, rng, sens_step, 1.1)
        last_brk = -20
        step_cad = int(rng.integers(1, 5))
        for t in range(WINDOW_SIZE):
            w[t, F_DX] = rng.normal(0.0, 0.05)
            w[t, F_DZ] = rng.normal(0.0, 0.05)
            if t - last_brk >= max(1, step_cad + int(rng.integers(-1, 2))):
                w[t, F_BRK_DONE] = 1.0
                # Instamine normalizes to 1.0; regular Eff V mining ~0.95-1.35
                w[t, F_BRK_RATIO] = 1.0 if step_cad <= 2 else rng.uniform(0.92, 1.35)
                w[t, F_BRK_CAD] = float(min(40, t - last_brk))
                last_brk = t
            else:
                w[t, F_BRK_CAD] = float(min(40, t - last_brk))
            if rng.random() < 0.06:
                w[t, F_SLOT] = float(rng.integers(1, 3))
        apply_network(w, rng, 15.0, 150.0, jitter_scale=1.0)

    elif profile == "chaotic_mouse_flicks":
        # Wild fast human flicks (high vel/accel/jerk!) — both combat and non-combat turn-arounds
        w[:, F_SPEED_MOD] = 1.3
        w[:, F_MFLAGS] = 1.0
        for t in range(WINDOW_SIZE):
            sp = rng.uniform(0.18, 0.30)
            w[t, F_DX] = np.cos(heading + 0.05 * np.sin(t / 4.0)) * sp
            w[t, F_DZ] = np.sin(heading + 0.05 * np.sin(t / 4.0)) * sp
        human_rotation(w, rng, sens_step, chaos=2.0)
        # Inject 1-6 big organic flicks (up to 170 deg turn-around) with deceleration & overshoot tails
        for _ in range(int(rng.integers(1, 7))):
            idx = int(rng.integers(3, WINDOW_SIZE - 4))
            mag_y = float(rng.choice([-1.0, 1.0]) * rng.uniform(25.0, 170.0))
            mag_p = float(rng.uniform(-45.0, 45.0))
            mag_y = round(mag_y / max(sens_step, 1e-4)) * sens_step
            mag_p = round(mag_p / max(sens_step, 1e-4)) * sens_step
            w[idx, F_DYAW] = np.clip(mag_y * 0.65, -180.0, 180.0)
            w[idx + 1, F_DYAW] = np.clip(mag_y * 0.25, -180.0, 180.0)
            w[idx + 2, F_DYAW] = np.clip(-mag_y * 0.08, -180.0, 180.0)  # human overshoot correction
            w[idx, F_DPITCH] = np.clip(mag_p * 0.7, -180.0, 180.0)
            w[idx + 1, F_DPITCH] = np.clip(mag_p * 0.3, -180.0, 180.0)
            hi = 0.22 if (sens_step < 0.055 or sens_step > 0.80) else 0.12
            w[idx:idx + 3, F_GCD_YAW] = rng.uniform(0.0, hi, 3)
            w[idx:idx + 3, F_GCD_PITCH] = rng.uniform(0.0, hi, 3)
        # Half non-combat turn-arounds, half occasional legit attacks with realistic human angle error
        if rng.random() < 0.50:
            last_atk = -20
            for t in range(WINDOW_SIZE):
                if t - last_atk >= int(rng.integers(9, 17)) and rng.random() < 0.35:
                    w[t, F_ATK] = 1.0
                    w[t, F_TDIST] = rng.uniform(1.8, 3.2)
                    w[t, F_TANG] = rng.uniform(3.5, 22.0)
                    last_atk = t
                w[t, F_ATK_INT] = float(min(40, t - last_atk))
        apply_network(w, rng, 15.0, 220.0, jitter_scale=1.25)

    elif profile == "ice_soul_speed_movement":
        # Minecraft Wiki mechanics: Soul Speed I-III (1.405x-1.615x), Blue/Packed Ice slipperiness (0.989/0.985),
        # ice-boat highways, and Frost Walker momentum preservation.
        mode = rng.choice(["blue_ice_sprint", "soul_speed", "ice_boat", "frost_walker"])
        if mode == "ice_boat":
            w[:, F_VEHICLE] = 1.0
            w[:, F_ONGROUND] = 1.0
            w[:, F_SPEED_MOD] = 1.0
            sp_base = rng.uniform(1.4, 3.6)
            for t in range(WINDOW_SIZE):
                heading += rng.normal(0.0, 0.03)
                sp = max(0.4, sp_base + rng.normal(0.0, 0.12))
                w[t, F_DX] = np.clip(np.cos(heading) * sp, -4.0, 4.0)
                w[t, F_DZ] = np.clip(np.sin(heading) * sp, -4.0, 4.0)
        elif mode == "soul_speed":
            lvl = int(rng.choice([1, 2, 3]))
            mult = 1.3 + lvl * 0.105
            w[:, F_SPEED_MOD] = mult
            w[:, F_MFLAGS] = 1.0
            sp_base = 0.28 * (mult / 1.3)
            for t in range(WINDOW_SIZE):
                heading += rng.normal(0.0, 0.05)
                sp = sp_base * rng.uniform(0.90, 1.08)
                w[t, F_DX] = np.cos(heading) * sp
                w[t, F_DZ] = np.sin(heading) * sp
        else:
            # Blue/packed ice sprint-jump or frost walker dash
            w[:, F_SPEED_MOD] = 1.3
            w[:, F_MFLAGS] = 1.0
            sp_base = rng.uniform(0.36, 0.72) if mode == "blue_ice_sprint" else rng.uniform(0.24, 0.34)
            jump_phase = -1
            for t in range(WINDOW_SIZE):
                heading += rng.normal(0.0, 0.05)
                if jump_phase < 0 and rng.random() < 0.12:
                    jump_phase = 0
                if jump_phase >= 0:
                    w[t, F_ONGROUND] = 0.0
                    w[t, F_DY] = 0.42 - 0.08 * jump_phase
                    sp = sp_base * rng.uniform(0.95, 1.18)
                    jump_phase += 1
                    if jump_phase > 10 or w[t, F_DY] < -0.50:
                        jump_phase = -1
                else:
                    w[t, F_ONGROUND] = 1.0
                    w[t, F_DY] = 0.0
                    sp = sp_base * rng.uniform(0.92, 1.08)
                w[t, F_DX] = np.cos(heading) * sp
                w[t, F_DZ] = np.sin(heading) * sp
        human_rotation(w, rng, sens_step, 0.9)
        apply_network(w, rng, 10.0, 170.0, jitter_scale=1.1)

    elif profile == "special_vertical_blocks":
        # Minecraft Wiki mechanics: soul sand/magma bubble columns (~11 b/s = ~0.55 b/t),
        # slime block bounces, honey block slow/wall-slide, scaffolding climb, cobweb/powder snow,
        # levitation, and slow falling.
        mode = rng.choice(["bubble_up", "bubble_down", "slime_bounce", "honey_slide", "scaffolding", "cobweb_snow", "slow_fall", "levitation"])
        if mode == "bubble_up":
            w[:, F_LIQUID] = 1.0
            w[:, F_ONGROUND] = 0.0
            for t in range(WINDOW_SIZE):
                w[t, F_DY] = rng.uniform(0.45, 0.62)
                w[t, F_DX] = rng.normal(0.0, 0.04)
                w[t, F_DZ] = rng.normal(0.0, 0.04)
        elif mode == "bubble_down":
            w[:, F_LIQUID] = 1.0
            w[:, F_ONGROUND] = 0.0
            for t in range(WINDOW_SIZE):
                w[t, F_DY] = rng.uniform(-0.48, -0.25)
                w[t, F_DX] = rng.normal(0.0, 0.04)
                w[t, F_DZ] = rng.normal(0.0, 0.04)
        elif mode == "slime_bounce":
            w[:, F_ONGROUND] = 0.0
            w[:, F_SPECIAL_BLOCK] = 1.0
            dy_cur = float(rng.uniform(-0.95, -0.45))
            sp_h = rng.uniform(0.05, 0.25)
            for t in range(WINDOW_SIZE):
                w[t, F_DX] = np.cos(heading) * sp_h
                w[t, F_DZ] = np.sin(heading) * sp_h
                w[t, F_DY] = dy_cur
                dy_cur -= 0.08
                if dy_cur < -0.95:
                    w[t, F_ONGROUND] = 1.0
                    dy_cur = float(rng.uniform(0.55, 0.90))
                else:
                    w[t, F_ONGROUND] = 0.0
        elif mode == "honey_slide":
            w[:, F_ONGROUND] = 0.0
            w[:, F_SPECIAL_BLOCK] = 1.0
            for t in range(WINDOW_SIZE):
                w[t, F_DY] = rng.uniform(-0.14, -0.05)
                w[t, F_DX] = rng.normal(0.0, 0.015)
                w[t, F_DZ] = rng.normal(0.0, 0.015)
        elif mode == "scaffolding":
            w[:, F_CLIMB] = 1.0
            w[:, F_SPECIAL_BLOCK] = 1.0
            w[:, F_ONGROUND] = 0.0
            dir_y = float(rng.choice([-0.18, 0.18, 0.22]))
            for t in range(WINDOW_SIZE):
                w[t, F_DY] = dir_y + rng.normal(0.0, 0.01)
                w[t, F_DX] = rng.normal(0.0, 0.03)
                w[t, F_DZ] = rng.normal(0.0, 0.03)
        elif mode == "cobweb_snow":
            w[:, F_ONGROUND] = 0.0
            w[:, F_SPECIAL_BLOCK] = 1.0
            for t in range(WINDOW_SIZE):
                w[t, F_DX] = rng.normal(0.0, 0.025)
                w[t, F_DZ] = rng.normal(0.0, 0.025)
                w[t, F_DY] = rng.uniform(-0.08, -0.02)
        elif mode == "slow_fall":
            w[:, F_ONGROUND] = 0.0
            w[:, F_SLOW_FALL] = 1.0
            sp_h = rng.uniform(0.10, 0.26)
            for t in range(WINDOW_SIZE):
                heading += rng.normal(0.0, 0.06)
                w[t, F_DX] = np.cos(heading) * sp_h
                w[t, F_DZ] = np.sin(heading) * sp_h
                w[t, F_DY] = rng.uniform(-0.11, -0.04)
        else:  # levitation
            w[:, F_ONGROUND] = 0.0
            w[:, F_LEVITATION] = 1.0
            lvl = int(rng.choice([1, 2, 3]))
            for t in range(WINDOW_SIZE):
                w[t, F_DY] = rng.uniform(0.04 * lvl, 0.06 * lvl)
                w[t, F_DX] = rng.normal(0.0, 0.05)
                w[t, F_DZ] = rng.normal(0.0, 0.05)
        human_rotation(w, rng, sens_step, 0.85)
        apply_network(w, rng, 10.0, 175.0, jitter_scale=1.1)

    elif profile == "combat_mobility_vanilla":
        # Minecraft Wiki mechanics: Riptide trident, Wind Charge / Wind Burst I-III,
        # Spear Lunge forward burst, Swift Sneak III, Depth Strider III.
        mode = rng.choice(["riptide", "wind_burst", "spear_lunge", "swift_sneak", "depth_strider"])
        if mode == "riptide":
            w[:, F_ONGROUND] = 0.0
            if rng.random() < 0.4:
                w[:, F_LIQUID] = 1.0
            dy_cur = float(rng.uniform(0.7, 1.35))
            sp_h = float(rng.uniform(1.1, 2.4))
            for t in range(WINDOW_SIZE):
                if t % 28 == 0 and t > 0:
                    dy_cur = float(rng.uniform(0.65, 1.25))
                    sp_h = float(rng.uniform(1.0, 2.2))
                w[t, F_DX] = np.cos(heading) * sp_h
                w[t, F_DZ] = np.sin(heading) * sp_h
                w[t, F_DY] = dy_cur
                dy_cur = max(-1.2, dy_cur - 0.08)
                sp_h = max(0.25, sp_h * 0.96)
        elif mode == "wind_burst":
            w[:, F_ONGROUND] = 0.0
            dy_cur = float(rng.uniform(0.85, 1.65))
            sp_h = float(rng.uniform(0.22, 0.48))
            for t in range(WINDOW_SIZE):
                heading += rng.normal(0.0, 0.06)
                w[t, F_DX] = np.cos(heading) * sp_h
                w[t, F_DZ] = np.sin(heading) * sp_h
                w[t, F_DY] = dy_cur
                dy_cur -= 0.08
                if dy_cur < -1.4:
                    w[t, F_ATK] = 1.0
                    w[t, F_TDIST] = rng.uniform(2.0, 3.6)
                    w[t, F_TANG] = rng.uniform(3.0, 18.0)
                    dy_cur = float(rng.uniform(0.80, 1.55))
        elif mode == "spear_lunge":
            w[:, F_SPEED_MOD] = 1.3
            w[:, F_MFLAGS] = 1.0
            sp_h = 0.25
            for t in range(WINDOW_SIZE):
                if t % 18 == 0:
                    sp_h = float(rng.uniform(0.65, 1.25))
                    w[t, F_ATK] = 1.0
                    w[t, F_TDIST] = rng.uniform(2.8, 4.4)
                    w[t, F_TANG] = rng.uniform(3.0, 18.0)
                    w[t, F_ONGROUND] = 0.0
                    w[t, F_DY] = rng.uniform(0.05, 0.28)
                else:
                    w[t, F_DY] = max(-0.45, w[t - 1, F_DY] - 0.08) if t > 0 and w[t - 1, F_ONGROUND] == 0.0 else 0.0
                    w[t, F_ONGROUND] = 1.0 if abs(w[t, F_DY]) < 0.02 else 0.0
                    sp_h = max(0.20, sp_h * 0.86)
                w[t, F_DX] = np.cos(heading) * sp_h
                w[t, F_DZ] = np.sin(heading) * sp_h
        elif mode == "swift_sneak":
            w[:, F_SPEED_MOD] = 0.75
            w[:, F_MFLAGS] = -0.5
            for t in range(WINDOW_SIZE):
                heading += rng.normal(0.0, 0.05)
                sp = rng.uniform(0.11, 0.17)
                w[t, F_DX] = np.cos(heading) * sp
                w[t, F_DZ] = np.sin(heading) * sp
        else:  # depth_strider
            w[:, F_LIQUID] = 1.0
            w[:, F_ONGROUND] = 0.0
            w[:, F_SPEED_MOD] = 1.0
            for t in range(WINDOW_SIZE):
                heading += rng.normal(0.0, 0.08)
                sp = rng.uniform(0.20, 0.34)
                w[t, F_DX] = np.cos(heading) * sp
                w[t, F_DZ] = np.sin(heading) * sp
                w[t, F_DY] = rng.normal(0.0, 0.04)
        human_rotation(w, rng, sens_step, 1.1)
        apply_network(w, rng, 10.0, 185.0, jitter_scale=1.2)

    elif profile == "high_ping_jitter":
        # CRITICAL: 50-250ms simulated jitter (plus lag bursts & MSPT spikes) with normal gameplay!
        sprint = rng.random() < 0.7
        w[:, F_SPEED_MOD] = 1.3 if sprint else 1.0
        w[:, F_MFLAGS] = 1.0 if sprint else 0.0
        human_rotation(w, rng, sens_step, 1.3)
        apply_network(w, rng, 55.0, 290.0, jitter_scale=2.2, mspt_spike=True)
        for t in range(WINDOW_SIZE):
            pkts = w[t, F_PKTS_TICK]
            if pkts == 0:
                w[t, F_DX] = 0.0
                w[t, F_DZ] = 0.0
            else:
                # Delayed packet burst carries slightly larger per-tick displacement (catch-up),
                # which MUST be recognized as legit when pkts_tick > 1 & ping is high!
                sp = (rng.uniform(0.20, 0.30) if sprint else rng.uniform(0.14, 0.22)) * min(3.0, pkts)
                heading += rng.normal(0.0, 0.09)
                w[t, F_DX] = np.clip(np.cos(heading) * sp, -1.2, 1.2)
                w[t, F_DZ] = np.clip(np.sin(heading) * sp, -1.2, 1.2)
        if rng.random() < 0.4:
            # Also include normal mining/building under high ping
            last_brk = -20
            for t in range(WINDOW_SIZE):
                if t - last_brk >= int(rng.integers(6, 14)):
                    w[t, F_BRK_DONE] = 1.0
                    w[t, F_BRK_RATIO] = rng.uniform(0.88, 1.65)
                    last_brk = t
                w[t, F_BRK_CAD] = float(min(40, t - last_brk))

    elif profile == "legit_pvp_combat":
        w[:, F_SPEED_MOD] = 1.3
        w[:, F_MFLAGS] = 1.0
        human_rotation(w, rng, sens_step, 1.4)
        for t in range(WINDOW_SIZE):
            heading += rng.normal(0.0, 0.16)
            sp = rng.uniform(0.18, 0.30)
            w[t, F_DX] = np.cos(heading) * sp
            w[t, F_DZ] = np.sin(heading) * sp
        last_atk = -15
        for t in range(WINDOW_SIZE):
            if t - last_atk >= int(rng.integers(8, 16)):
                w[t, F_ATK] = 1.0
                w[t, F_TDIST] = rng.uniform(1.6, 3.3)
                w[t, F_TANG] = rng.uniform(2.5, 19.0)
                # Legit manual swap sometimes happens a tick before/after attack (rarely same-tick round-trip)
                if rng.random() < 0.25:
                    w[t, F_SLOT] = 1.0
                elif rng.random() < 0.04:
                    w[t, F_SLOT] = 2.0
                last_atk = t
            w[t, F_ATK_INT] = float(min(40, t - last_atk))
            if w[t, F_SLOT] == 0.0 and rng.random() < 0.08:
                w[t, F_SLOT] = 1.0
        # Legitimate PvP knockback reactions when hurtTime > 0
        if rng.random() < 0.70:
            kb_left = 0
            for t in range(WINDOW_SIZE):
                if kb_left == 0 and rng.random() < 0.06:
                    kb_left = int(rng.integers(5, 10))
                    kb_ang = heading + np.pi + rng.normal(0.0, 0.4)
                    # Netherite KB resistance occasionally softens (but rarely completely zeroes) knockback
                    netherite_res = rng.random() < 0.20
                    kb_h = rng.uniform(0.14, 0.30) if netherite_res else rng.uniform(0.32, 0.62)
                    w[t, F_DX] = np.cos(kb_ang) * kb_h
                    w[t, F_DZ] = np.sin(kb_ang) * kb_h
                    w[t, F_DY] = rng.uniform(0.22, 0.42)
                    w[t, F_ONGROUND] = 0.0
                if kb_left > 0:
                    w[t, F_HURT] = 1.0
                    kb_left -= 1
        apply_network(w, rng, 15.0, 190.0, jitter_scale=1.3)

    elif profile == "intense_pvp_advanced":
        # Intense PvP: W-tap sprint resets, jump-crit chains, high-CPS bursts, fast manual hotbar
        # swaps (sword/axe/mace/pearl/totem/spear), heavy KB, 180-deg tracking flicks, varied ping/jitter
        w[:, F_SPEED_MOD] = 1.3
        w[:, F_MFLAGS] = 1.0
        human_rotation(w, rng, sens_step, 1.8)
        for _ in range(int(rng.integers(1, 5))):
            idx = int(rng.integers(2, WINDOW_SIZE - 4))
            mag_y = float(rng.choice([-1.0, 1.0]) * rng.uniform(35.0, 165.0))
            mag_y = round(mag_y / max(sens_step, 1e-4)) * sens_step
            w[idx, F_DYAW] = np.clip(mag_y * 0.62, -180.0, 180.0)
            w[idx + 1, F_DYAW] = np.clip(mag_y * 0.28, -180.0, 180.0)
            w[idx + 2, F_DYAW] = np.clip(-mag_y * 0.09, -180.0, 180.0)
        jp = -1
        kb_left = 0
        last_atk = -12
        spear_mode = rng.random() < 0.28
        for t in range(WINDOW_SIZE):
            heading += rng.normal(0.0, 0.22)
            wtap = (t % int(rng.integers(10, 14))) in (0, 1)
            sp = rng.uniform(0.10, 0.16) if wtap else rng.uniform(0.22, 0.34)
            if jp < 0 and rng.random() < 0.15:
                jp = 0
            if jp >= 0:
                w[t, F_ONGROUND] = 0.0
                w[t, F_DY] = 0.42 - 0.08 * jp
                sp *= 1.12
                jp += 1
                if jp > 10 or w[t, F_DY] < -0.52:
                    jp = -1
            if kb_left == 0 and rng.random() < 0.09:
                kb_left = int(rng.integers(5, 10))
                kb_ang = heading + np.pi + rng.normal(0.0, 0.4)
                kb_h = rng.uniform(0.22, 0.58)
                w[t, F_DX] = np.cos(kb_ang) * kb_h
                w[t, F_DZ] = np.sin(kb_ang) * kb_h
                w[t, F_DY] = rng.uniform(0.22, 0.42)
                w[t, F_ONGROUND] = 0.0
                jp = 1
            else:
                w[t, F_DX] = np.cos(heading) * sp
                w[t, F_DZ] = np.sin(heading) * sp
            if kb_left > 0:
                w[t, F_HURT] = 1.0
                kb_left -= 1
            if t - last_atk >= int(rng.integers(5, 14)):
                w[t, F_ATK] = 1.0
                w[t, F_TDIST] = rng.uniform(2.4, 4.6) if spear_mode else rng.uniform(1.4, 3.35)
                w[t, F_TANG] = rng.uniform(2.0, 22.0)
                r = rng.random()
                w[t, F_SLOT] = 3.0 if r < 0.07 else (2.0 if r < 0.22 else (1.0 if r < 0.60 else 0.0))
                last_atk = t
            elif rng.random() < 0.12:
                w[t, F_SLOT] = float(rng.choice([1.0, 2.0]))
            if rng.random() < 0.08:
                w[t, F_PLC_FLAG] = 1.0
                w[t, F_PLC_SNAP] = rng.uniform(2.0, 26.0)
            w[t, F_ATK_INT] = float(min(40, t - last_atk))
        high_net = rng.random() < 0.40
        apply_network(w, rng, 110.0 if high_net else 10.0, 320.0 if high_net else 160.0, jitter_scale=2.2 if high_net else 1.2, mspt_spike=high_net)
        if high_net:
            for t in range(WINDOW_SIZE):
                if w[t, F_PKTS_TICK] == 0:
                    w[t, F_DX] = w[t, F_DY] = w[t, F_DZ] = 0.0
                elif w[t, F_PKTS_TICK] > 1:
                    m = min(3.0, w[t, F_PKTS_TICK])
                    w[t, F_DX] = float(np.clip(w[t, F_DX] * m, -1.3, 1.3))
                    w[t, F_DZ] = float(np.clip(w[t, F_DZ] * m, -1.3, 1.3))

    elif profile == "analog_controller_smooth":
        # Non-mouse human input: analog stick, touchpad, or cinematic smooth camera (no robotic locked attacks)
        w[:, F_SPEED_MOD] = rng.choice([1.0, 1.3])
        w[:, F_MFLAGS] = rng.choice([0.0, 1.0])
        base_y = rng.uniform(2.5, 22.0)
        freq = rng.uniform(0.05, 0.22)
        phase = rng.uniform(0.0, 6.28)
        for t in range(WINDOW_SIZE):
            w[t, F_DYAW] = base_y * np.sin(t * freq + phase) + rng.normal(0.0, 0.45)
            w[t, F_DPITCH] = (base_y * 0.28) * np.cos(t * freq * 0.8 + phase) + rng.normal(0.0, 0.25)
            w[t, F_GCD_YAW] = float(np.clip(rng.uniform(0.04, 0.42), 0.0, 0.49))
            w[t, F_GCD_PITCH] = float(np.clip(rng.uniform(0.04, 0.42), 0.0, 0.49))
            heading += rng.normal(0.0, 0.09)
            sp = rng.uniform(0.12, 0.29)
            w[t, F_DX] = np.cos(heading) * sp
            w[t, F_DZ] = np.sin(heading) * sp
        # Occasional natural human swings (wide angle error, never tight aimbot lock)
        if rng.random() < 0.35:
            last_atk = -14
            for t in range(WINDOW_SIZE):
                if t - last_atk >= int(rng.integers(11, 20)):
                    w[t, F_ATK] = 1.0
                    w[t, F_TDIST] = rng.uniform(1.8, 3.2)
                    w[t, F_TANG] = rng.uniform(5.0, 24.0)
                    last_atk = t
                w[t, F_ATK_INT] = float(min(40, t - last_atk))
        apply_network(w, rng, 10.0, 240.0, jitter_scale=1.3)

    else:
        # idle / building / placing blocks
        human_rotation(w, rng, sens_step, 0.9)
        for t in range(WINDOW_SIZE):
            w[t, F_DX] = rng.normal(0.0, 0.04)
            w[t, F_DZ] = rng.normal(0.0, 0.04)
            if rng.random() < 0.15:
                w[t, F_PLC_FLAG] = 1.0
                w[t, F_PLC_SNAP] = rng.uniform(1.0, 18.0)
            if rng.random() < 0.07:
                w[t, F_SLOT] = float(rng.integers(1, 3))
        apply_network(w, rng, 15.0, 160.0, jitter_scale=1.1)

    apply_kinematics(w)
    return w


def gen_cheat_window(profile: str, rng: np.random.Generator) -> np.ndarray:
    w = np.zeros((WINDOW_SIZE, NUM_FEATURES), dtype=np.float32)
    w[:, F_ONGROUND] = 1.0
    w[:, F_SPEED_MOD] = 1.0
    w[:, F_ATK_INT] = 40.0
    w[:, F_BRK_CAD] = 40.0
    w[:, F_USE_SPEED_MULT] = 1.0
    heading = rng.uniform(-np.pi, np.pi)

    if profile == "rotation_snap_aimbot":
        w[:, F_SPEED_MOD] = 1.3
        w[:, F_MFLAGS] = 1.0
        apply_network(w, rng, 0.0, 160.0, jitter_scale=1.0)
        for t in range(WINDOW_SIZE):
            sp = rng.uniform(0.22, 0.30)
            w[t, F_DX] = np.cos(heading) * sp
            w[t, F_DZ] = np.sin(heading) * sp
        # Robotic off-GCD snaps toward target + exact attack cadence + razor-tight target angle
        cadence = int(rng.choice([9, 10, 11, 12]))
        last_atk = -cadence
        for t in range(WINDOW_SIZE):
            if t % cadence == 0:
                w[t, F_DYAW] = float(rng.choice([-1.0, 1.0]) * rng.uniform(35.0, 165.0))
                w[t, F_DPITCH] = float(rng.uniform(-45.0, 45.0))
                w[t, F_GCD_YAW] = rng.uniform(0.26, 0.49)
                w[t, F_GCD_PITCH] = rng.uniform(0.22, 0.49)
                w[t, F_ATK] = 1.0
                w[t, F_TDIST] = rng.uniform(2.5, 4.3)
                w[t, F_TANG] = rng.uniform(0.05, 1.1)
                last_atk = t
            else:
                w[t, F_DYAW] = rng.normal(0.0, 0.25)
                w[t, F_DPITCH] = rng.normal(0.0, 0.15)
                w[t, F_GCD_YAW] = rng.uniform(0.18, 0.48)
                w[t, F_GCD_PITCH] = rng.uniform(0.18, 0.48)
            w[t, F_ATK_INT] = float(min(40, t - last_atk))

    elif profile == "automated_pathing":
        # Baritone-style: robotic constant speed, quantized exact cardinal/linear rotations
        # Cover BOTH learned GCD (0.25..0.48) and unlearned GCD (0.0 on fresh join / >5 deg/t turns)
        sp = rng.uniform(0.21, 0.29)
        w[:, F_SPEED_MOD] = rng.choice([1.0, 1.3])
        w[:, F_MFLAGS] = rng.choice([0.0, 1.0])
        apply_network(w, rng, 0.0, 180.0, jitter_scale=1.0)
        gcd_visible = rng.random() < 0.5
        yaw_rate = float(rng.choice([-1.0, 1.0]) * rng.uniform(2.5, 14.0))
        period = int(rng.choice([20, 24, 30, 40, 64]))
        sweep_len = int(rng.integers(6, min(14, period - 4)))
        for t in range(WINDOW_SIZE):
            w[t, F_DX] = np.cos(heading) * sp
            w[t, F_DZ] = np.sin(heading) * sp
            phase = t % period
            if phase < sweep_len:
                w[t, F_DYAW] = yaw_rate  # perfectly constant angular step
                w[t, F_DPITCH] = 0.0
                w[t, F_GCD_YAW] = rng.uniform(0.26, 0.48) if gcd_visible else 0.0
            elif phase == sweep_len:
                w[t, F_DYAW] = float(rng.choice([-90.0, 90.0, 45.0, -45.0]))
                w[t, F_GCD_YAW] = rng.uniform(0.28, 0.49) if gcd_visible else 0.0
            else:
                w[t, F_DYAW] = 0.0
                w[t, F_DPITCH] = 0.0
                w[t, F_GCD_YAW] = 0.0

    elif profile == "impossible_break_cadence":
        # FastBreak / Nuker: breakDurationRatio well below expected (0.04-0.58) with rapid snapped breaks
        apply_network(w, rng, 0.0, 180.0, jitter_scale=1.0)
        gcd_visible = rng.random() < 0.5
        cad = int(rng.integers(1, 5))
        last_brk = -cad
        for t in range(WINDOW_SIZE):
            w[t, F_DX] = rng.normal(0.0, 0.02)
            w[t, F_DZ] = rng.normal(0.0, 0.02)
            if t - last_brk >= cad:
                w[t, F_BRK_DONE] = 1.0
                w[t, F_BRK_RATIO] = rng.uniform(0.04, 0.56)  # impossibly fast vs tool/enchant expectation!
                w[t, F_BRK_CAD] = float(cad)
                w[t, F_DYAW] = rng.uniform(-75.0, 75.0)
                w[t, F_DPITCH] = rng.uniform(-45.0, 45.0)
                w[t, F_GCD_YAW] = rng.uniform(0.20, 0.48) if gcd_visible else 0.0
                if rng.random() < 0.4:
                    w[t, F_PLC_FLAG] = 1.0
                    w[t, F_PLC_SNAP] = rng.uniform(30.0, 120.0)
                last_brk = t
            else:
                w[t, F_BRK_CAD] = float(min(40, t - last_brk))

    elif profile == "timer_speed_drift":
        # Sustained timer acceleration (1.15x - 1.75x) OR illegal speed without potion/elytra/vehicle
        mode = rng.choice(["timer", "speed", "both"])
        base_ping = rng.uniform(0.0, 310.0)
        w[:, F_PING] = np.clip(base_ping + rng.normal(0.0, max(3.0, base_ping * 0.06), WINDOW_SIZE), 0.0, 1000.0)
        w[:, F_MSPT] = np.clip(rng.uniform(0.5, 42.0) + rng.normal(0.0, 2.0, WINDOW_SIZE), 0.2, 200.0)

        w[:, F_SPEED_MOD] = 1.3
        w[:, F_MFLAGS] = 1.0

        if mode in ("timer", "both"):
            factor = rng.uniform(1.16, 1.85)
            w[:, F_PKT_INT] = np.clip((50.0 / factor) + rng.normal(0.0, 2.2, WINDOW_SIZE), 15.0, 45.0)
            w[:, F_PKTS_TICK] = np.clip(factor + rng.normal(0.0, 0.14, WINDOW_SIZE), 1.12, 3.0)
        else:
            w[:, F_PKT_INT] = np.clip(50.0 + rng.normal(0.0, 4.0, WINDOW_SIZE), 35.0, 65.0)
            w[:, F_PKTS_TICK] = 1.0
        # Include jittery high-ping timer/speed bursts on 35% of samples so ping alone doesn't hide sustained drift
        if rng.random() < 0.35:
            for t in range(0, WINDOW_SIZE, int(rng.integers(8, 16))):
                w[t, F_PKT_INT] = float(np.clip(w[t, F_PKT_INT] + rng.uniform(10.0, 35.0), 18.0, 95.0))

        if mode in ("speed", "both"):
            sp = rng.uniform(0.42, 0.98)
            for t in range(WINDOW_SIZE):
                heading += rng.normal(0.0, 0.05)
                w[t, F_DX] = np.cos(heading) * sp
                w[t, F_DZ] = np.sin(heading) * sp
        else:
            sp = rng.uniform(0.22, 0.31)
            for t in range(WINDOW_SIZE):
                heading += rng.normal(0.0, 0.06)
                w[t, F_DX] = np.cos(heading) * sp
                w[t, F_DZ] = np.sin(heading) * sp
        human_rotation(w, rng, sample_sens_step(rng), 1.0)

    elif profile == "attribute_swap_macro":
        # Automated attribute-swap macro (A -> B -> Attack -> A inside the same tick, F_SLOT >= 2 on attacks)
        w[:, F_SPEED_MOD] = 1.3
        w[:, F_MFLAGS] = 1.0
        apply_network(w, rng, 0.0, 170.0, jitter_scale=1.1)
        manual_aim = rng.random() < 0.55
        if manual_aim:
            human_rotation(w, rng, sample_sens_step(rng), 1.3)
        for t in range(WINDOW_SIZE):
            heading += rng.normal(0.0, 0.12)
            sp = rng.uniform(0.19, 0.30)
            w[t, F_DX] = np.cos(heading) * sp
            w[t, F_DZ] = np.sin(heading) * sp
        cadence = int(rng.choice([8, 9, 10, 11, 12, 13]))
        last_atk = -cadence
        for t in range(WINDOW_SIZE):
            if (t - last_atk) >= cadence + (0 if not manual_aim else int(rng.integers(-1, 2))):
                w[t, F_ATK] = 1.0
                w[t, F_TDIST] = rng.uniform(1.8, 3.4)
                w[t, F_TANG] = rng.uniform(1.0, 9.0) if manual_aim else rng.uniform(0.05, 1.4)
                w[t, F_SLOT] = float(rng.choice([2.0, 2.0, 2.0, 3.0, 4.0]))
                if not manual_aim:
                    w[t, F_DYAW] = float(rng.choice([-1.0, 1.0]) * rng.uniform(18.0, 95.0))
                    w[t, F_DPITCH] = float(rng.uniform(-25.0, 25.0))
                    w[t, F_GCD_YAW] = rng.uniform(0.24, 0.49)
                    w[t, F_GCD_PITCH] = rng.uniform(0.20, 0.49)
                last_atk = t
            w[t, F_ATK_INT] = float(min(40, t - last_atk))

    elif profile == "water_walk_jesus":
        # Hacked Jesus / WaterWalk: full walk/sprint speed gliding flat on top of liquid surface
        w[:, F_LIQUID] = 1.0
        w[:, F_ONGROUND] = float(rng.choice([0.0, 1.0]))
        w[:, F_SPEED_MOD] = rng.choice([1.0, 1.3])
        w[:, F_MFLAGS] = 1.0
        apply_network(w, rng, 0.0, 190.0, jitter_scale=1.0)
        sp = rng.uniform(0.23, 0.36)
        for t in range(WINDOW_SIZE):
            heading += rng.normal(0.0, 0.03)
            w[t, F_DX] = np.cos(heading) * sp
            w[t, F_DZ] = np.sin(heading) * sp
            w[t, F_DY] = rng.normal(0.0, 0.002)  # unnaturally dead-flat on water surface
        human_rotation(w, rng, sample_sens_step(rng), 0.7)

    elif profile == "scaffold_snap_bridge":
        # Hacked Scaffold / fast snap-bridge: brisk movement + rapid block placements with sharp off-GCD snaps
        w[:, F_SPEED_MOD] = 1.0
        w[:, F_MFLAGS] = 1.0
        apply_network(w, rng, 0.0, 180.0, jitter_scale=1.0)
        sp = rng.uniform(0.18, 0.28)
        cad = int(rng.integers(2, 5))
        for t in range(WINDOW_SIZE):
            w[t, F_DX] = np.cos(heading) * sp
            w[t, F_DZ] = np.sin(heading) * sp
            if t % cad == 0:
                w[t, F_PLC_FLAG] = 1.0
                w[t, F_PLC_SNAP] = rng.uniform(55.0, 165.0)
                w[t, F_DYAW] = float(rng.choice([-1.0, 1.0]) * rng.uniform(45.0, 160.0))
                w[t, F_DPITCH] = float(rng.uniform(25.0, 65.0))
                w[t, F_GCD_YAW] = rng.uniform(0.22, 0.49)
                w[t, F_GCD_PITCH] = rng.uniform(0.20, 0.49)
                w[t, F_SLOT] = float(rng.choice([0.0, 1.0, 2.0]))
            else:
                w[t, F_DYAW] = rng.normal(0.0, 0.3)
                w[t, F_DPITCH] = rng.normal(0.0, 0.2)

    elif profile == "blink_lag_abuse":
        # Intentional Blink / fake-lag packets: long artificial stalls + huge catch-up jump at LOW ping & LOW MSPT
        w[:, F_SPEED_MOD] = 1.3
        w[:, F_MFLAGS] = 1.0
        base_ping = rng.uniform(5.0, 75.0)
        w[:, F_PING] = np.clip(base_ping + rng.normal(0.0, 2.0, WINDOW_SIZE), 0.0, 95.0)
        w[:, F_MSPT] = np.clip(rng.uniform(2.0, 24.0) + rng.normal(0.0, 1.0, WINDOW_SIZE), 0.5, 32.0)
        human_rotation(w, rng, sample_sens_step(rng), 0.9)
        t = 0
        while t < WINDOW_SIZE:
            stall = int(rng.integers(7, 17))
            for k in range(stall):
                if t + k < WINDOW_SIZE:
                    w[t + k, F_PKTS_TICK] = 0.0
                    w[t + k, F_PKT_INT] = rng.uniform(220.0, 480.0)
                    w[t + k, F_DX] = 0.0
                    w[t + k, F_DZ] = 0.0
            burst_t = t + stall
            if burst_t < WINDOW_SIZE:
                pkts = float(min(10, stall))
                w[burst_t, F_PKTS_TICK] = pkts
                w[burst_t, F_PKT_INT] = rng.uniform(0.5, 6.0)
                jump = float(np.clip(pkts * rng.uniform(0.24, 0.34), 1.4, 3.8))
                w[burst_t, F_DX] = np.cos(heading) * jump
                w[burst_t, F_DZ] = np.sin(heading) * jump
            t += stall + 1 + int(rng.integers(0, 4))

    elif profile == "attribute_swap_jitter_macro":
        # Randomized-delay attribute-swap macro (evades rigid fixed-interval checks)
        w[:, F_SPEED_MOD] = 1.3
        w[:, F_MFLAGS] = 1.0
        apply_network(w, rng, 0.0, 180.0, jitter_scale=1.1)
        human_rotation(w, rng, sample_sens_step(rng), 1.3)
        for t in range(WINDOW_SIZE):
            heading += rng.normal(0.0, 0.12)
            sp = rng.uniform(0.19, 0.30)
            w[t, F_DX] = np.cos(heading) * sp
            w[t, F_DZ] = np.sin(heading) * sp
        last_atk = -10
        for t in range(WINDOW_SIZE):
            if (t - last_atk) >= int(rng.integers(7, 15)):
                w[t, F_ATK] = 1.0
                w[t, F_TDIST] = rng.uniform(1.8, 3.5)
                w[t, F_TANG] = rng.uniform(0.6, 8.5)
                w[t, F_SLOT] = float(rng.choice([2.0, 2.0, 3.0, 4.0]))
                last_atk = t
            w[t, F_ATK_INT] = float(min(40, t - last_atk))

    elif profile == "anti_knockback_velocity":
        # Anti-KB / Velocity cheat: repeated hurtTime > 0 episodes with virtually zero knockback displacement
        w[:, F_SPEED_MOD] = 1.3
        w[:, F_MFLAGS] = 1.0
        apply_network(w, rng, 0.0, 310.0, jitter_scale=1.5)
        human_rotation(w, rng, sample_sens_step(rng), 1.1)
        sp = rng.uniform(0.21, 0.30)
        for t in range(WINDOW_SIZE):
            heading += rng.normal(0.0, 0.05)
            w[t, F_DX] = np.cos(heading) * sp
            w[t, F_DZ] = np.sin(heading) * sp
            w[t, F_DY] = 0.0
            w[t, F_ONGROUND] = 1.0
        # 2-4 hit episodes with zero knockback impulse / grounded locked motion
        hit_t = int(rng.integers(4, 14))
        while hit_t < WINDOW_SIZE - 2:
            dur = int(rng.integers(6, 10))
            w[hit_t:min(WINDOW_SIZE, hit_t + dur), F_HURT] = 1.0
            w[hit_t:min(WINDOW_SIZE, hit_t + dur), F_EXPECTED_VEL_MAG] = float(rng.uniform(0.42, 0.95))
            w[hit_t, F_ATK] = float(rng.choice([0.0, 1.0]))
            if w[hit_t, F_ATK] > 0.5:
                w[hit_t, F_TDIST] = rng.uniform(1.9, 3.2)
                w[hit_t, F_TANG] = rng.uniform(1.0, 9.0)
            hit_t += dur + int(rng.integers(5, 13))

    elif profile == "noslow_sprint":
        # NoSlow cheat: sustained sprint speed while actively using a slowing item (eat/block/bow)
        w[:, F_SPEED_MOD] = 1.3
        w[:, F_MFLAGS] = 1.0
        apply_network(w, rng, 0.0, 260.0, jitter_scale=1.2)
        human_rotation(w, rng, sample_sens_step(rng), 0.9)
        sp = rng.uniform(0.24, 0.30)
        for t in range(WINDOW_SIZE):
            heading += rng.normal(0.0, 0.06)
            w[t, F_DX] = np.cos(heading) * sp
            w[t, F_DZ] = np.sin(heading) * sp
        use_start = int(rng.integers(0, 16))
        use_end = min(WINDOW_SIZE, use_start + int(rng.integers(24, 48)))
        w[use_start:use_end, F_IS_USING_ITEM] = 1.0
        w[use_start:use_end, F_USE_SPEED_MULT] = 0.2

    elif profile == "silent_killaura_multiaura":
        # Real-world silent-aim KillAura / MultiAura: hits targets far off-crosshair (up to 160 deg)
        # and at rapid intervals (4-8 ticks) with small/normal visible camera rotation.
        w[:, F_SPEED_MOD] = rng.choice([1.0, 1.3])
        w[:, F_MFLAGS] = rng.choice([0.0, 1.0])
        apply_network(w, rng, 0.0, 280.0, jitter_scale=1.3)
        human_rotation(w, rng, sample_sens_step(rng), 0.85)
        sp = rng.uniform(0.05, 0.30)
        for t in range(WINDOW_SIZE):
            heading += rng.normal(0.0, 0.08)
            w[t, F_DX] = np.cos(heading) * sp
            w[t, F_DZ] = np.sin(heading) * sp
        cad = int(rng.integers(4, 9))
        last_atk = -cad
        for t in range(WINDOW_SIZE):
            if (t - last_atk) >= max(4, cad + int(rng.integers(-1, 2))):
                w[t, F_ATK] = 1.0
                w[t, F_TDIST] = rng.uniform(2.2, 5.2)
                w[t, F_TANG] = rng.uniform(24.0, 160.0) if rng.random() < 0.72 else rng.uniform(8.0, 24.0)
                if rng.random() < 0.35:
                    w[t, F_GCD_YAW] = rng.uniform(0.25, 0.49)
                    w[t, F_GCD_PITCH] = rng.uniform(0.25, 0.49)
                last_atk = t
            w[t, F_ATK_INT] = float(min(40, t - last_atk))

    elif profile == "elytra_fly":
        # Meteor/hacked ElytraFly: gliding with dead-flat hover (dy ~= 0) or constant locked climb (va ~= 0)
        w[:, F_GLIDE] = 1.0
        w[:, F_ONGROUND] = 0.0
        w[:, F_SPEED_MOD] = 1.0
        apply_network(w, rng, 0.0, 220.0, jitter_scale=1.1)
        mode = rng.choice(["flat_hover", "flat_hover", "locked_climb"])
        sp = rng.uniform(0.0, 1.9)
        const_dy = 0.0 if mode == "flat_hover" else float(rng.uniform(0.10, 0.65))
        for t in range(WINDOW_SIZE):
            heading += rng.normal(0.0, 0.04)
            w[t, F_DX] = np.cos(heading) * sp
            w[t, F_DZ] = np.sin(heading) * sp
            w[t, F_DY] = const_dy + rng.normal(0.0, 0.001)
        human_rotation(w, rng, sample_sens_step(rng), 0.9)

    else:  # smooth_aimbot_hybrid / fly_hover / nofall_spoof
        if profile == "fly_hover":
            w[:, F_ONGROUND] = 0.0
            w[:, F_SPEED_MOD] = 1.0
            apply_network(w, rng, 0.0, 240.0, jitter_scale=1.2)
            mode = rng.choice(["hover", "ascend", "glide"])
            sp = rng.uniform(0.0, 0.45)
            for t in range(WINDOW_SIZE):
                heading += rng.normal(0.0, 0.04)
                w[t, F_DX] = np.cos(heading) * sp
                w[t, F_DZ] = np.sin(heading) * sp
                if mode == "hover":
                    w[t, F_DY] = rng.normal(0.0, 0.015)
                elif mode == "ascend":
                    w[t, F_DY] = rng.uniform(0.10, 0.42)
                else:
                    w[t, F_DY] = rng.uniform(-0.05, 0.02)
            human_rotation(w, rng, sample_sens_step(rng), 0.8)
        elif profile == "nofall_spoof":
            # Spoofed onGround=1 while continuously falling downward (dy < -0.15)
            w[:, F_ONGROUND] = 1.0
            w[:, F_SPEED_MOD] = 1.0
            apply_network(w, rng, 0.0, 240.0, jitter_scale=1.2)
            sp = rng.uniform(0.02, 0.25)
            for t in range(WINDOW_SIZE):
                w[t, F_DX] = np.cos(heading) * sp
                w[t, F_DZ] = np.sin(heading) * sp
                w[t, F_DY] = rng.uniform(-1.8, -0.22)
                if rng.random() < 0.15:
                    w[t, F_ONGROUND] = 0.0  # flicker NoFall pattern
            human_rotation(w, rng, sample_sens_step(rng), 0.9)
        else:
            w[:, F_SPEED_MOD] = 1.3
            w[:, F_MFLAGS] = 1.0
            apply_network(w, rng, 0.0, 150.0, jitter_scale=1.0)
            for t in range(WINDOW_SIZE):
                sp = rng.uniform(0.22, 0.30)
                w[t, F_DX] = np.cos(heading) * sp
                w[t, F_DZ] = np.sin(heading) * sp
                # Smooth but unnaturally GCD-violating lock-on
                w[t, F_DYAW] = 8.0 * np.sin(t / 3.0) + rng.normal(0.0, 0.4)
                w[t, F_DPITCH] = 2.5 * np.cos(t / 4.0)
                w[t, F_GCD_YAW] = rng.uniform(0.25, 0.49)
                w[t, F_GCD_PITCH] = rng.uniform(0.25, 0.49)
                if t % 10 == 0:
                    w[t, F_ATK] = 1.0
                    w[t, F_TDIST] = rng.uniform(2.5, 3.8)
                    w[t, F_TANG] = rng.uniform(0.1, 1.2)
                w[t, F_ATK_INT] = float(t % 10)

    apply_kinematics(w)
    return w


def windows_overlap(prev: np.ndarray, curr: np.ndarray) -> bool:
    """Detect sliding-window overlap (e.g., stride 1..32 out of 64 ticks) between consecutive windows."""
    for stride in range(1, 33):
        if np.allclose(prev[stride:], curr[:-stride], atol=1e-5):
            return True
    return False


def load_live_jsonl(live_dir: Path | None) -> tuple[list[np.ndarray], list[float], list[str], list[str], list[int]]:
    xs, ys, profs, groups, seqs = [], [], [], [], []
    if live_dir is None or not live_dir.exists():
        return xs, ys, profs, groups, seqs
    for fname, default_label, prof_name in [
        ("legit.jsonl", 0.0, "live_legit"),
        ("cheat.jsonl", 1.0, "live_cheat"),
    ]:
        p = live_dir / fname
        if not p.is_file():
            continue
        count = 0
        run_idx_by_key: dict[tuple[str, str], int] = {}
        last_win_by_key: dict[tuple[str, str], np.ndarray] = {}
        seq_by_group: dict[str, int] = {}
        with p.open("r", encoding="utf-8") as f:
            for line in f:
                line = line.strip()
                if not line:
                    continue
                obj = json.loads(line)
                arr = np.asarray(obj["window"], dtype=np.float32)
                if arr.size == WINDOW_SIZE * NUM_FEATURES:
                    win = arr.reshape(WINDOW_SIZE, NUM_FEATURES)
                elif arr.size == WINDOW_SIZE * LEGACY_NUM_FEATURES_38:
                    win = np.zeros((WINDOW_SIZE, NUM_FEATURES), dtype=np.float32)
                    win[:, :LEGACY_NUM_FEATURES_38] = arr.reshape(WINDOW_SIZE, LEGACY_NUM_FEATURES_38)
                    win[:, F_USE_SPEED_MULT] = 1.0
                elif arr.size == WINDOW_SIZE * LEGACY_NUM_FEATURES:
                    win = np.zeros((WINDOW_SIZE, NUM_FEATURES), dtype=np.float32)
                    win[:, :LEGACY_NUM_FEATURES] = arr.reshape(WINDOW_SIZE, LEGACY_NUM_FEATURES)
                    win[:, F_USE_SPEED_MULT] = 1.0
                else:
                    continue
                prof = str(obj.get("profile", prof_name))
                player = str(obj.get("player", "unknown"))
                explicit_session = obj.get("sessionId") or obj.get("session")
                if explicit_session:
                    group_id = f"{prof}::{player}::{explicit_session}"
                else:
                    # Group contiguous overlapping runs separately so train.py never leaks overlapping windows across splits
                    key = (prof, player)
                    prev_win = last_win_by_key.get(key)
                    if prev_win is None or not windows_overlap(prev_win, win):
                        run_idx_by_key[key] = run_idx_by_key.get(key, -1) + 1
                    last_win_by_key[key] = win
                    group_id = f"{prof}::{player}::run{run_idx_by_key[key]}"
                seq = seq_by_group.get(group_id, 0)
                seq_by_group[group_id] = seq + 1

                xs.append(win)
                ys.append(float(obj.get("label", default_label)))
                profs.append(prof)
                groups.append(group_id)
                seqs.append(seq)
                count += 1
        print(f"Loaded {count} live windows from {p} across {len(seq_by_group)} session/run group(s)")
    return xs, ys, profs, groups, seqs


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--out", type=Path, default=Path("dataset.npz"))
    parser.add_argument("--live-dir", type=Path, default=Path("live_recordings"))
    parser.add_argument("--legit-count", type=int, default=8800)
    parser.add_argument("--cheat-count", type=int, default=6000)
    parser.add_argument("--seed", type=int, default=42)
    args = parser.parse_args()

    rng = np.random.default_rng(args.seed)

    legit_profiles = [
        ("walk_sprint_jump", 0.12),
        ("stairs_water_elytra_vehicle", 0.13),
        ("eff5_haste_mining", 0.07),
        ("chaotic_mouse_flicks", 0.07),
        ("high_ping_jitter", 0.12),
        ("legit_pvp_combat", 0.07),
        ("intense_pvp_advanced", 0.12),
        ("analog_controller_smooth", 0.08),
        ("idle_building", 0.04),
        ("ice_soul_speed_movement", 0.06),
        ("special_vertical_blocks", 0.06),
        ("combat_mobility_vanilla", 0.06),
    ]
    cheat_profiles = [
        ("rotation_snap_aimbot", 0.09),
        ("silent_killaura_multiaura", 0.08),
        ("automated_pathing", 0.07),
        ("impossible_break_cadence", 0.08),
        ("timer_speed_drift", 0.08),
        ("smooth_aimbot_hybrid", 0.05),
        ("fly_hover", 0.07),
        ("nofall_spoof", 0.07),
        ("attribute_swap_macro", 0.05),
        ("attribute_swap_jitter_macro", 0.05),
        ("elytra_fly", 0.07),
        ("water_walk_jesus", 0.06),
        ("scaffold_snap_bridge", 0.06),
        ("blink_lag_abuse", 0.06),
        ("anti_knockback_velocity", 0.06),
        ("noslow_sprint", 0.05),
    ]

    xs: list[np.ndarray] = []
    ys: list[float] = []
    profs: list[str] = []
    is_live: list[bool] = []
    groups: list[str] = []
    seqs: list[int] = []

    for prof, frac in legit_profiles:
        n = int(round(args.legit_count * frac))
        for i in range(n):
            xs.append(gen_legit_window(prof, rng))
            ys.append(0.0)
            profs.append(prof)
            is_live.append(False)
            groups.append(f"synth::{prof}::{i}")
            seqs.append(0)

    for prof, frac in cheat_profiles:
        n = int(round(args.cheat_count * frac))
        for i in range(n):
            xs.append(gen_cheat_window(prof, rng))
            ys.append(1.0)
            profs.append(prof)
            is_live.append(False)
            groups.append(f"synth::{prof}::{i}")
            seqs.append(0)

    # Include unique live-server windows WITHOUT pre-repeating so train.py can perform
    # session/time-blocked splitting with a purge gap and upsample training-only rows.
    lxs, lys, lprofs, lgroups, lseqs = load_live_jsonl(args.live_dir)
    if lxs:
        xs.extend(lxs)
        ys.extend(lys)
        profs.extend(lprofs)
        is_live.extend([True] * len(lxs))
        groups.extend(lgroups)
        seqs.extend(lseqs)

    X = np.stack(xs, axis=0).astype(np.float32)
    y = np.asarray(ys, dtype=np.float32)
    meta = np.asarray(profs)
    live_mask = np.asarray(is_live, dtype=bool)
    groups_arr = np.asarray(groups)
    seqs_arr = np.asarray(seqs, dtype=np.int32)

    perm = rng.permutation(len(y))
    X, y, meta, live_mask = X[perm], y[perm], meta[perm], live_mask[perm]
    groups_arr, seqs_arr = groups_arr[perm], seqs_arr[perm]

    args.out.parent.mkdir(parents=True, exist_ok=True)
    np.savez_compressed(args.out, X=X, y=y, meta=meta, is_live=live_mask, groups=groups_arr, seq=seqs_arr)
    print(f"Saved dataset to {args.out}: X={X.shape}, legit={(y==0).sum()}, cheat={(y==1).sum()}, live={live_mask.sum()}")


if __name__ == "__main__":
    main()
