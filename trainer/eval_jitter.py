#!/usr/bin/env python3
"""
Stress-tests the exported ONNX model (model.onnx) under synthetic varying ping,
jitter, delay bursts, and mid-window latency spikes — WITHOUT retraining.

Uses the exact same blocked temporal split as train.py so live-recording windows
are strictly held out with zero leakage across train/val/test.
"""

from __future__ import annotations

import argparse
from pathlib import Path
import numpy as np
import onnxruntime as ort
from sklearn.metrics import precision_score, recall_score, roc_auc_score

WINDOW_SIZE = 64
F_DX, F_DY, F_DZ, F_HSPEED, F_VACCEL = 0, 1, 2, 3, 4
F_PING, F_MSPT, F_PKT_INT, F_PKTS_TICK = 30, 31, 32, 33


def get_held_out_test_idx(data: np.lib.npyio.NpzFile, seed: int = 42) -> np.ndarray:
    """Reproduce train.py's exact train/val/test split to isolate held-out test rows."""
    y = data["y"].astype(np.float32)
    meta = data["meta"]
    is_live = data["is_live"].astype(bool) if "is_live" in data.files else np.zeros(len(y), dtype=bool)
    groups = data["groups"] if "groups" in data.files else np.array([f"fallback::{meta[i]}::{i}" for i in range(len(y))])
    seqs = data["seq"].astype(np.int32) if "seq" in data.files else np.zeros(len(y), dtype=np.int32)

    rng = np.random.default_rng(seed)
    PURGE_GAP = 7
    test_idx = []

    for prof in sorted(set(str(p) for p in meta)):
        prof_idx = np.where(meta == prof)[0]
        live_in_prof = prof_idx[is_live[prof_idx]]
        synth_in_prof = prof_idx[~is_live[prof_idx]]

        if len(synth_in_prof) > 0:
            rng.shuffle(synth_in_prof)
            nt = int(len(synth_in_prof) * 0.70)
            nv = int(len(synth_in_prof) * 0.15)
            test_idx.append(synth_in_prof[nt + nv:])

        if len(live_in_prof) > 0:
            prof_groups = sorted(set(str(g) for g in groups[live_in_prof]))
            if len(prof_groups) >= 5:
                rng.shuffle(prof_groups)
                nt_g = max(1, int(round(len(prof_groups) * 0.65)))
                nv_g = max(1, int(round(len(prof_groups) * 0.15)))
                test_g = set(prof_groups[nt_g + nv_g:])
                if not test_g and len(prof_groups) > nt_g + 1:
                    test_g.add(prof_groups[-1])
                for g in prof_groups:
                    if g in test_g:
                        test_idx.append(live_in_prof[groups[live_in_prof] == g])
            else:
                for g in prof_groups:
                    g_idx = live_in_prof[groups[live_in_prof] == g]
                    order = np.argsort(seqs[g_idx])
                    g_idx = g_idx[order]
                    m = len(g_idx)
                    if m < (PURGE_GAP * 2 + 12):
                        continue
                    tr_end = int(m * 0.60)
                    va_start = tr_end + PURGE_GAP
                    va_end = va_start + max(4, int(m * 0.15))
                    te_start = va_end + PURGE_GAP
                    if te_start >= m:
                        te_start = tr_end + PURGE_GAP
                    if te_start < m:
                        test_idx.append(g_idx[te_start:])

    return np.concatenate(test_idx) if test_idx else np.array([], dtype=int)


def recompute_kinematics(w: np.ndarray) -> None:
    w[:, F_HSPEED] = np.clip(np.hypot(w[:, F_DX], w[:, F_DZ]), 0.0, 4.0)
    prev_dy = np.concatenate([[w[0, F_DY]], w[:-1, F_DY]])
    w[:, F_VACCEL] = np.clip(w[:, F_DY] - prev_dy, -4.0, 4.0)


def apply_synthetic_jitter(
    X: np.ndarray,
    rng: np.random.Generator,
    ping_lo: float,
    ping_hi: float,
    ping_jitter_std: float,
    stall_prob: float,
    max_stall_ticks: int,
    pkt_int_std: float,
    spike_prob: float = 0.0,
    perturb_kinematics: bool = True,
    mspt_bump: tuple[float, float] | None = None,
) -> np.ndarray:
    """
    Inject synthetic ping fluctuation, packet interval jitter, and TCP stall/catch-up
    bursts into evaluation windows. When perturb_kinematics=True, stalled ticks zero out
    displacement and accumulate it onto the catch-up burst tick (preserving total distance).
    """
    out = X.copy()
    for i in range(len(out)):
        w = out[i]
        base_ping = rng.uniform(ping_lo, ping_hi)
        ping_series = base_ping + rng.normal(0.0, ping_jitter_std, WINDOW_SIZE)
        if spike_prob > 0.0 and rng.random() < spike_prob:
            s0 = int(rng.integers(0, WINDOW_SIZE - 8))
            slen = int(rng.integers(4, 16))
            ping_series[s0:s0 + slen] += rng.uniform(120.0, 260.0)
        w[:, F_PING] = np.clip(ping_series, 0.0, 1000.0)

        if mspt_bump is not None:
            base_mspt = rng.uniform(mspt_bump[0], mspt_bump[1])
            w[:, F_MSPT] = np.clip(base_mspt + rng.normal(0.0, 3.0, WINDOW_SIZE), 0.2, 200.0)

        if stall_prob <= 0.0 and pkt_int_std <= 0.0:
            continue

        t = 0
        while t < WINDOW_SIZE:
            if rng.random() < stall_prob and t + 1 < WINDOW_SIZE:
                stall = int(rng.integers(1, min(max_stall_ticks + 1, WINDOW_SIZE - t)))
                acc_dx = 0.0
                acc_dy = 0.0
                acc_dz = 0.0
                for k in range(stall):
                    idx = t + k
                    acc_dx += w[idx, F_DX]
                    acc_dy += w[idx, F_DY]
                    acc_dz += w[idx, F_DZ]
                    w[idx, F_PKTS_TICK] = 0.0
                    w[idx, F_PKT_INT] = np.clip(50.0 * (k + 2) + rng.normal(0.0, pkt_int_std), 80.0, 490.0)
                    if perturb_kinematics:
                        w[idx, F_DX] = 0.0
                        w[idx, F_DY] = 0.0
                        w[idx, F_DZ] = 0.0
                b_idx = t + stall
                w[b_idx, F_PKTS_TICK] = float(min(6, stall + 1))
                w[b_idx, F_PKT_INT] = float(rng.uniform(1.0, 18.0))
                if perturb_kinematics:
                    w[b_idx, F_DX] = float(np.clip(w[b_idx, F_DX] + acc_dx, -4.0, 4.0))
                    w[b_idx, F_DY] = float(np.clip(w[b_idx, F_DY] + acc_dy, -4.0, 4.0))
                    w[b_idx, F_DZ] = float(np.clip(w[b_idx, F_DZ] + acc_dz, -4.0, 4.0))
                t = b_idx + 1
            else:
                w[t, F_PKT_INT] = float(np.clip(w[t, F_PKT_INT] + rng.normal(0.0, pkt_int_std), 10.0, 180.0))
                t += 1

        if perturb_kinematics:
            recompute_kinematics(w)

    return out


def predict_onnx(sess: ort.InferenceSession, X: np.ndarray, batch_size: int = 64) -> np.ndarray:
    probs = np.empty(len(X), dtype=np.float32)
    in_shape = sess.get_inputs()[0].shape
    dynamic = isinstance(in_shape[0], str) or in_shape[0] is None or in_shape[0] <= 0
    for start in range(0, len(X), batch_size):
        chunk = X[start:start + batch_size]
        if dynamic:
            probs[start:start + len(chunk)] = sess.run(None, {"input": chunk})[0][:, 0]
        else:
            for j in range(len(chunk)):
                probs[start + j] = float(sess.run(None, {"input": chunk[j:j + 1]})[0][0][0])
    return probs


def summarize(name: str, yt: np.ndarray, probs: np.ndarray, thr: float = 0.85) -> str:
    preds = (probs >= thr).astype(int)
    fp = int(((preds == 1) & (yt == 0)).sum())
    neg = int((yt == 0).sum())
    fpr = fp / max(1, neg) * 100.0
    rec = recall_score(yt, preds, zero_division=0) * 100.0
    prec = precision_score(yt, preds, zero_division=0) * 100.0
    auc = roc_auc_score(yt, probs) if len(set(yt.tolist())) >= 2 else float("nan")
    return f"{name:18s} | AUC={auc:.5f} | P={prec:6.2f}% | R={rec:6.2f}% | FPR={fpr:6.3f}% ({fp}/{neg})"


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--data", type=Path, default=Path("dataset.npz"))
    parser.add_argument("--onnx", type=Path, default=Path("../core/src/main/resources/mlac/model.onnx"))
    parser.add_argument("--threshold", type=float, default=0.85)
    parser.add_argument("--seed", type=int, default=42)
    args = parser.parse_args()

    data = np.load(args.data, allow_pickle=True)
    test_idx = get_held_out_test_idx(data, seed=args.seed)
    X_test = data["X"][test_idx].astype(np.float32)
    y_test = data["y"][test_idx].astype(int)
    meta_test = data["meta"][test_idx]
    is_live_test = data["is_live"][test_idx].astype(bool)

    sess = ort.InferenceSession(str(args.onnx), providers=["CPUExecutionProvider"])
    rng = np.random.default_rng(args.seed + 100)

    tiers = [
        ("baseline", None),
        ("ping_only_high", dict(ping_lo=180, ping_hi=320, ping_jitter_std=20, stall_prob=0.0, max_stall_ticks=0, pkt_int_std=0.0, perturb_kinematics=False, mspt_bump=(20, 45))),
        ("low_jitter", dict(ping_lo=20, ping_hi=80, ping_jitter_std=10, stall_prob=0.03, max_stall_ticks=1, pkt_int_std=6.0, spike_prob=0.05)),
        ("med_jitter", dict(ping_lo=80, ping_hi=180, ping_jitter_std=30, stall_prob=0.08, max_stall_ticks=2, pkt_int_std=14.0, spike_prob=0.15)),
        ("high_jitter", dict(ping_lo=150, ping_hi=290, ping_jitter_std=55, stall_prob=0.14, max_stall_ticks=3, pkt_int_std=22.0, spike_prob=0.30)),
        ("extreme_spike", dict(ping_lo=120, ping_hi=420, ping_jitter_std=85, stall_prob=0.18, max_stall_ticks=4, pkt_int_std=30.0, spike_prob=0.60, mspt_bump=(30, 62))),
    ]

    print(f"Held-out test set: n={len(y_test)} (synth={int((~is_live_test).sum())}, live={int(is_live_test.sum())}), thr={args.threshold:.2f}")
    print("\n=== Overall (Synthetic + Live Held-Out) ===")
    saved_probs: dict[str, np.ndarray] = {}
    for name, params in tiers:
        Xt = X_test if params is None else apply_synthetic_jitter(X_test, rng, **params)
        probs = predict_onnx(sess, Xt)
        saved_probs[name] = probs
        print("  " + summarize(name, y_test, probs, args.threshold))

    if is_live_test.any():
        print("\n=== Live-Only Held-Out (Real Gameplay + Injected Synthetic Jitter) ===")
        for name, _ in tiers:
            print("  " + summarize(name, y_test[is_live_test], saved_probs[name][is_live_test], args.threshold))

    print("\n=== Per-Profile Impact: baseline -> high_jitter -> extreme_spike (thr={:.2f}) ===".format(args.threshold))
    for prof in sorted(set(str(p) for p in meta_test)):
        mask = np.array([str(p) == prof for p in meta_test])
        cnt = int(mask.sum())
        lbl = int(y_test[mask][0])
        kind = "FPR" if lbl == 0 else "TPR"
        r_base = (saved_probs["baseline"][mask] >= args.threshold).mean() * 100.0
        r_high = (saved_probs["high_jitter"][mask] >= args.threshold).mean() * 100.0
        r_ext = (saved_probs["extreme_spike"][mask] >= args.threshold).mean() * 100.0
        delta = r_ext - r_base
        flag = "  <-- SHIFT" if abs(delta) >= 5.0 else ""
        print(f"  {prof:30s} n={cnt:4d} {kind}: {r_base:6.2f}% -> {r_high:6.2f}% -> {r_ext:6.2f}%{flag}")


if __name__ == "__main__":
    main()
