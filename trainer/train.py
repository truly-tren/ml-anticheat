#!/usr/bin/env python3
"""
Trains BehaviorConvGRU (lightweight 1D-CNN + GRU sequence classifier) in PyTorch,
evaluates precision/recall and per-profile false-positive rate (<0.1% target on
high-ping normal gameplay), exports self-contained model.onnx + model_weights.json
(for pure-Java fallback), and verifies PyTorch vs ONNX Runtime parity.
"""

from __future__ import annotations

import argparse
import json
from pathlib import Path
import numpy as np
import torch
import torch.nn as nn
from torch.utils.data import DataLoader, TensorDataset
from sklearn.metrics import precision_score, recall_score, f1_score, roc_auc_score
import onnxruntime as ort

WINDOW_SIZE = 64
NUM_FEATURES = 38


class BehaviorConvGRU(nn.Module):
    def __init__(
        self,
        input_dim: int = NUM_FEATURES,
        conv_channels: int = 48,
        gru_hidden: int = 48,
        fc_hidden: int = 32,
        mean: np.ndarray | None = None,
        std: np.ndarray | None = None,
    ):
        super().__init__()
        self.input_dim = input_dim
        self.conv_channels = conv_channels
        self.gru_hidden = gru_hidden
        self.fc_hidden = fc_hidden

        m = np.zeros(input_dim, dtype=np.float32) if mean is None else mean.astype(np.float32)
        s = np.ones(input_dim, dtype=np.float32) if std is None else np.maximum(std.astype(np.float32), 1e-5)
        self.register_buffer("mean", torch.from_numpy(m))
        self.register_buffer("std", torch.from_numpy(s))

        self.conv1 = nn.Conv1d(input_dim, conv_channels, kernel_size=5, padding=2)
        self.conv2 = nn.Conv1d(conv_channels, conv_channels, kernel_size=3, padding=1)
        self.act = nn.GELU(approximate="tanh")
        self.gru = nn.GRU(input_size=conv_channels, hidden_size=gru_hidden, num_layers=1, batch_first=True)
        self.fc1 = nn.Linear(gru_hidden * 2, fc_hidden)
        self.fc2 = nn.Linear(fc_hidden, 1)

    def forward_logits(self, x: torch.Tensor) -> torch.Tensor:
        # x: [B, 64, 38]
        xn = torch.clamp((x - self.mean) / self.std, -10.0, 10.0)
        xc = xn.transpose(1, 2)  # [B, 38, 64]
        xc = self.act(self.conv1(xc))
        xc = self.act(self.conv2(xc))
        xg = xc.transpose(1, 2)  # [B, 64, C]
        out, _ = self.gru(xg)    # [B, 64, H]
        mean_pool = out.mean(dim=1)
        max_pool = out.max(dim=1).values
        pooled = torch.cat([mean_pool, max_pool], dim=1)  # [B, 2H]
        h = self.act(self.fc1(pooled))
        return self.fc2(h)

    def forward(self, x: torch.Tensor) -> torch.Tensor:
        return torch.sigmoid(self.forward_logits(x))


def export_weights_json(model: BehaviorConvGRU, path: Path) -> None:
    payload = {
        "window_size": WINDOW_SIZE,
        "input_dim": model.input_dim,
        "conv_channels": model.conv_channels,
        "gru_hidden": model.gru_hidden,
        "fc_hidden": model.fc_hidden,
        "conv1_kernel": 5,
        "conv2_kernel": 3,
        "mean": model.mean.detach().cpu().numpy().ravel().tolist(),
        "std": model.std.detach().cpu().numpy().ravel().tolist(),
        "conv1_w": model.conv1.weight.detach().cpu().numpy().ravel().tolist(),
        "conv1_b": model.conv1.bias.detach().cpu().numpy().ravel().tolist(),
        "conv2_w": model.conv2.weight.detach().cpu().numpy().ravel().tolist(),
        "conv2_b": model.conv2.bias.detach().cpu().numpy().ravel().tolist(),
        "gru_w_ih": model.gru.weight_ih_l0.detach().cpu().numpy().ravel().tolist(),
        "gru_w_hh": model.gru.weight_hh_l0.detach().cpu().numpy().ravel().tolist(),
        "gru_b_ih": model.gru.bias_ih_l0.detach().cpu().numpy().ravel().tolist(),
        "gru_b_hh": model.gru.bias_hh_l0.detach().cpu().numpy().ravel().tolist(),
        "fc1_w": model.fc1.weight.detach().cpu().numpy().ravel().tolist(),
        "fc1_b": model.fc1.bias.detach().cpu().numpy().ravel().tolist(),
        "fc2_w": model.fc2.weight.detach().cpu().numpy().ravel().tolist(),
        "fc2_b": model.fc2.bias.detach().cpu().numpy().ravel().tolist(),
    }
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(payload), encoding="utf-8")
    print(f"Exported pure-Java fallback weights to {path} ({path.stat().st_size} bytes)")


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--data", type=Path, default=Path("dataset.npz"))
    parser.add_argument("--onnx-out", type=Path, default=Path("../core/src/main/resources/mlac/model.onnx"))
    parser.add_argument("--weights-out", type=Path, default=Path("../core/src/main/resources/mlac/model_weights.json"))
    parser.add_argument("--epochs", type=int, default=18)
    parser.add_argument("--batch-size", type=int, default=128)
    parser.add_argument("--lr", type=float, default=1.5e-3)
    parser.add_argument("--seed", type=int, default=42)
    args = parser.parse_args()

    torch.manual_seed(args.seed)
    np.random.seed(args.seed)

    data = np.load(args.data, allow_pickle=True)
    X = data["X"].astype(np.float32)
    y = data["y"].astype(np.float32)
    meta = data["meta"]
    is_live = data["is_live"].astype(bool) if "is_live" in data.files else np.zeros(len(y), dtype=bool)
    groups = data["groups"] if "groups" in data.files else np.array([f"fallback::{meta[i]}::{i}" for i in range(len(y))])
    seqs = data["seq"].astype(np.int32) if "seq" in data.files else np.zeros(len(y), dtype=np.int32)

    rng = np.random.default_rng(args.seed)

    # 1) Synthetic profiles: independent random windows, stratified random split per profile.
    # 2) Live recordings: BLOCKED TEMPORAL SPLIT per session/run with a purge gap so overlapping
    #    sliding windows NEVER appear across train, val, and test.
    PURGE_GAP = 7  # >= 64 ticks / 10-tick stride (guarantees zero shared ticks across boundaries)
    train_idx, val_idx, test_idx = [], [], []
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
            # Group contiguous recording runs by group ID, preserving chronological order inside each run
            prof_groups = sorted(set(str(g) for g in groups[live_in_prof]))
            if len(prof_groups) >= 5:
                # Enough independent sessions/runs: split whole sessions so no run spans two splits
                rng.shuffle(prof_groups)
                nt_g = max(1, int(round(len(prof_groups) * 0.65)))
                nv_g = max(1, int(round(len(prof_groups) * 0.15)))
                train_g = set(prof_groups[:nt_g])
                val_g = set(prof_groups[nt_g:nt_g + nv_g])
                test_g = set(prof_groups[nt_g + nv_g:])
                if not test_g and len(val_g) > 1:
                    test_g.add(val_g.pop())
                for g in prof_groups:
                    g_idx = live_in_prof[groups[live_in_prof] == g]
                    if g in train_g:
                        train_idx.append(g_idx)
                    elif g in val_g:
                        val_idx.append(g_idx)
                    else:
                        test_idx.append(g_idx)
            else:
                # Fewer sessions/runs: split chronologically inside each run with a purge gap at boundaries
                for g in prof_groups:
                    g_idx = live_in_prof[groups[live_in_prof] == g]
                    order = np.argsort(seqs[g_idx])
                    g_idx = g_idx[order]
                    m = len(g_idx)
                    if m < (PURGE_GAP * 2 + 12):
                        # Too short to safely carve val/test with purge gaps: keep whole run in train
                        train_idx.append(g_idx)
                        continue
                    tr_end = int(m * 0.60)
                    va_start = tr_end + PURGE_GAP
                    va_end = va_start + max(4, int(m * 0.15))
                    te_start = va_end + PURGE_GAP
                    if te_start >= m:
                        # Fall back to train + purged test if run is medium-sized
                        te_start = tr_end + PURGE_GAP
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

    train_idx = np.concatenate(train_idx) if train_idx else np.array([], dtype=int)
    val_idx = np.concatenate(val_idx) if val_idx else np.array([], dtype=int)
    test_idx = np.concatenate(test_idx) if test_idx else np.array([], dtype=int)

    # Sanity check: ensure zero identical live windows cross train/val/test boundaries
    def _overlap_pairs(idx_a: np.ndarray, idx_b: np.ndarray) -> int:
        live_a = idx_a[is_live[idx_a]]
        live_b = idx_b[is_live[idx_b]]
        if len(live_a) == 0 or len(live_b) == 0:
            return 0
        # Hash rounded 64x34 rows to catch shared overlapping slices quickly
        def _slice_hashes(indices: np.ndarray) -> set[bytes]:
            h = set()
            for i in indices:
                row = np.round(X[i], 4)
                h.add(row[0:16].tobytes())
                h.add(row[48:64].tobytes())
            return h
        ha = _slice_hashes(live_a)
        hb = _slice_hashes(live_b)
        return len(ha & hb)

    leaked_tr_va = _overlap_pairs(train_idx, val_idx)
    leaked_tr_te = _overlap_pairs(train_idx, test_idx)
    leaked_va_te = _overlap_pairs(val_idx, test_idx)
    print(
        f"Blocked temporal split (purge_gap={PURGE_GAP}, purged={purged_count} live windows) | "
        f"shared 16-tick chunks train-val={leaked_tr_va}, train-test={leaked_tr_te}, val-test={leaked_va_te}"
    )

    X_train, y_train = X[train_idx], y[train_idx]
    live_train_mask = is_live[train_idx]
    if live_train_mask.any():
        live_count = int(live_train_mask.sum())
        repeat = 7 if live_count < 400 else 1  # +1 original = 8x / 2x train-only weight
        aug_copies = []
        for _ in range(repeat):
            xc = X_train[live_train_mask].copy()
            # Prevent memorizing a low-ping / low-MSPT shortcut from localhost test recordings
            n_live = len(xc)
            xc[:, :, 30] = np.clip(rng.uniform(0.0, 180.0, size=(n_live, 1)) + rng.normal(0.0, 2.0, size=(n_live, WINDOW_SIZE)), 0.0, 1000.0)
            xc[:, :, 31] = np.clip(rng.uniform(0.5, 36.0, size=(n_live, 1)) + rng.normal(0.0, 1.0, size=(n_live, WINDOW_SIZE)), 0.2, 200.0)
            aug_copies.append(xc)
        X_train = np.concatenate([X_train] + aug_copies, axis=0)
        y_train = np.concatenate([y_train] + [y_train[live_train_mask]] * repeat, axis=0)
        print(f"Leak-free split: upsampled {live_count} train-only live windows x{repeat + 1} (with ping/mspt decorrelation)")

    X_val, y_val = X[val_idx], y[val_idx]
    X_test, y_test, meta_test = X[test_idx], y[test_idx], meta[test_idx]
    is_live_test = is_live[test_idx]
    n_train = len(y_train)
    print(
        f"Split sizes: train={n_train}, val={len(y_val)} (live={int(is_live[val_idx].sum())}), "
        f"test={len(y_test)} (live={int(is_live_test.sum())})"
    )

    # Fit z-score normalization on training set only
    mean = X_train.mean(axis=(0, 1))
    std = np.maximum(X_train.std(axis=(0, 1)), 1e-4)

    model = BehaviorConvGRU(mean=mean, std=std)
    # Slightly penalize false positives with pos_weight < 1.0
    pos_weight = torch.tensor([0.70], dtype=torch.float32)
    criterion = nn.BCEWithLogitsLoss(pos_weight=pos_weight)
    optimizer = torch.optim.AdamW(model.parameters(), lr=args.lr, weight_decay=1e-4)
    scheduler = torch.optim.lr_scheduler.CosineAnnealingLR(optimizer, T_max=args.epochs)

    train_loader = DataLoader(
        TensorDataset(torch.from_numpy(X_train), torch.from_numpy(y_train).unsqueeze(1)),
        batch_size=args.batch_size,
        shuffle=True,
    )

    best_score = -1.0
    best_state = None
    val_x_t = torch.from_numpy(X_val)
    val_y_np = y_val.astype(int)

    for epoch in range(1, args.epochs + 1):
        model.train()
        total_loss = 0.0
        for bx, by in train_loader:
            optimizer.zero_grad()
            logits = model.forward_logits(bx)
            loss = criterion(logits, by)
            loss.backward()
            torch.nn.utils.clip_grad_norm_(model.parameters(), 2.0)
            optimizer.step()
            total_loss += loss.item() * len(bx)
        scheduler.step()

        model.eval()
        with torch.no_grad():
            probs = model(val_x_t).squeeze(1).numpy()
        preds = (probs >= 0.85).astype(int)
        fp = int(((preds == 1) & (val_y_np == 0)).sum())
        neg = int((val_y_np == 0).sum())
        fpr = fp / max(1, neg)
        rec = recall_score(val_y_np, preds, zero_division=0)
        prec = precision_score(val_y_np, preds, zero_division=0)
        auc = roc_auc_score(val_y_np, probs)
        score = auc + 0.20 * rec - 1.5 * fpr
        if score > best_score:
            best_score = score
            best_state = {k: v.detach().clone() for k, v in model.state_dict().items()}
        print(f"Epoch {epoch:2d}/{args.epochs} | loss={total_loss/n_train:.4f} | val_auc={auc:.5f} | @0.85 P={prec:.4f} R={rec:.4f} FPR={fpr*100:.3f}%")

    if best_state is not None:
        model.load_state_dict(best_state)
    model.eval()

    # Final held-out test evaluation
    with torch.no_grad():
        test_probs = model(torch.from_numpy(X_test)).squeeze(1).numpy()
    test_y = y_test.astype(int)
    def _print_eval_block(title: str, yt: np.ndarray, probs: np.ndarray) -> None:
        print(f"\n=== {title} (n={len(yt)}, legit={int((yt == 0).sum())}, cheat={int((yt == 1).sum())}) ===")
        if len(set(yt.tolist())) >= 2:
            print(f"ROC-AUC: {roc_auc_score(yt, probs):.6f}")
        for thr in (0.50, 0.75, 0.85, 0.90):
            pred = (probs >= thr).astype(int)
            fp = int(((pred == 1) & (yt == 0)).sum())
            neg = int((yt == 0).sum())
            fpr = fp / max(1, neg)
            print(
                f"thr={thr:.2f} | P={precision_score(yt, pred, zero_division=0):.5f} "
                f"| R={recall_score(yt, pred, zero_division=0):.5f} "
                f"| F1={f1_score(yt, pred, zero_division=0):.5f} "
                f"| FPR={fpr*100:.4f}% ({fp}/{neg})"
            )

    _print_eval_block("Held-Out Test Set (Overall)", test_y, test_probs)
    if (~is_live_test).any():
        _print_eval_block("Held-Out Test Set (Synthetic Only)", test_y[~is_live_test], test_probs[~is_live_test])
    if is_live_test.any():
        _print_eval_block("Held-Out Test Set (Live Only - Purged Time Blocks)", test_y[is_live_test], test_probs[is_live_test])
        print("  NOTE: Current live_recordings/ comes mainly from 1 player (trulyn) + test bots.")
        print("        Real production confidence requires recording many distinct legit players & real cheat clients.")

    print("\n=== Per-Profile Breakdown (thr=0.85) ===")
    pred85 = (test_probs >= 0.85).astype(int)
    for prof in sorted(set(str(p) for p in meta_test)):
        mask = np.array([str(p) == prof for p in meta_test])
        cnt = int(mask.sum())
        lbl = int(test_y[mask][0])
        flagged = int(pred85[mask].sum())
        rate = flagged / max(1, cnt) * 100.0
        kind = "FPR" if lbl == 0 else "TPR"
        print(f"  {prof:30s} n={cnt:4d} {kind}={rate:6.3f}% ({flagged}/{cnt})")

    # Export ONNX model
    args.onnx_out.parent.mkdir(parents=True, exist_ok=True)
    dummy = torch.zeros(1, WINDOW_SIZE, NUM_FEATURES, dtype=torch.float32)
    try:
        torch.onnx.export(
            model,
            dummy,
            str(args.onnx_out),
            export_params=True,
            opset_version=17,
            do_constant_folding=True,
            input_names=["input"],
            output_names=["prob"],
            dynamic_axes={"input": {0: "batch"}, "prob": {0: "batch"}},
            dynamo=False,
        )
    except TypeError:
        torch.onnx.export(
            model,
            dummy,
            str(args.onnx_out),
            export_params=True,
            opset_version=17,
            do_constant_folding=True,
            input_names=["input"],
            output_names=["prob"],
            dynamic_axes={"input": {0: "batch"}, "prob": {0: "batch"}},
        )
    print(f"\nExported ONNX model to {args.onnx_out} ({args.onnx_out.stat().st_size} bytes)")

    # Export pure-Java fallback weights JSON
    export_weights_json(model, args.weights_out)

    # Verify ONNX Runtime parity
    sess = ort.InferenceSession(str(args.onnx_out), providers=["CPUExecutionProvider"])
    samples = X_test[:32]
    max_diff = 0.0
    for i in range(len(samples)):
        inp = samples[i:i + 1]
        with torch.no_grad():
            pt_out = float(model(torch.from_numpy(inp)).item())
        ort_out = float(sess.run(None, {"input": inp})[0][0][0])
        max_diff = max(max_diff, abs(pt_out - ort_out))
    print(f"Verified PyTorch vs ONNX Runtime max abs diff: {max_diff:.2e}")


if __name__ == "__main__":
    main()
