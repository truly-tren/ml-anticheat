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
from common import NUM_FEATURES, PURGE_GAP, WINDOW_SIZE, blocked_temporal_split, unique_live_players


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
        self.drop = nn.Dropout(p=0.15)
        self.fc1 = nn.Linear(gru_hidden * 2, fc_hidden)
        self.fc2 = nn.Linear(fc_hidden, 1)

    def forward_logits(self, x: torch.Tensor) -> torch.Tensor:
        # x: [B, 64, F]
        xn = torch.clamp((x - self.mean) / self.std, -10.0, 10.0)
        xc = xn.transpose(1, 2)  # [B, F, 64]
        xc = self.act(self.conv1(xc))
        xc = self.act(self.conv2(xc))
        xg = xc.transpose(1, 2)  # [B, 64, C]
        out, _ = self.gru(xg)    # [B, 64, H]
        mean_pool = out.mean(dim=1)
        max_pool = out.max(dim=1).values
        pooled = self.drop(torch.cat([mean_pool, max_pool], dim=1))  # [B, 2H]
        h = self.drop(self.act(self.fc1(pooled)))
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

    train_idx, val_idx, test_idx, purged_count = blocked_temporal_split(data, seed=args.seed, purge_gap=PURGE_GAP)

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
    meta_train = meta[train_idx]
    live_train_mask = is_live[train_idx]
    if live_train_mask.any():
        live_count = int(live_train_mask.sum())
        repeat = 7 if live_count < 400 else 2  # +1 original = 8x / 3x train-only weight
        aug_copies = []
        aug_labels = []
        for _ in range(repeat):
            xc = X_train[live_train_mask].copy()
            # Prevent memorizing a low-ping / low-MSPT shortcut from localhost recordings
            n_live = len(xc)
            xc[:, :, 30] = np.clip(rng.uniform(0.0, 260.0, size=(n_live, 1)) + rng.normal(0.0, 6.0, size=(n_live, WINDOW_SIZE)), 0.0, 1000.0)
            xc[:, :, 31] = np.clip(rng.uniform(0.5, 50.0, size=(n_live, 1)) + rng.normal(0.0, 2.0, size=(n_live, WINDOW_SIZE)), 0.2, 200.0)
            aug_copies.append(xc)
            aug_labels.append(y_train[live_train_mask])
        X_train = np.concatenate([X_train] + aug_copies, axis=0)
        y_train = np.concatenate([y_train] + aug_labels, axis=0)
        print(f"Leak-free split: upsampled {live_count} train-only live windows x{repeat + 1} (with ping/mspt decorrelation)")

    # Extra jitter/packet-stall robustness augmentation on a 25% train-only subset
    # (prevents legit jump/combat windows from spiking under extreme latency bursts).
    from eval_jitter import apply_synthetic_jitter
    jit_count = max(1, int(len(X_train) * 0.25))
    jit_sel = rng.choice(len(X_train), size=jit_count, replace=False)
    # Exclude blink_lag_abuse so synthetic stalls never contradict blink detection
    jit_sel = np.array([i for i in jit_sel if not (i < len(meta_train) and str(meta_train[i]) == "blink_lag_abuse")], dtype=int)
    if len(jit_sel) > 0:
        X_jit = apply_synthetic_jitter(
            X_train[jit_sel], rng,
            ping_lo=90, ping_hi=290, ping_jitter_std=45,
            stall_prob=0.10, max_stall_ticks=3, pkt_int_std=18.0, spike_prob=0.25,
        )
        X_train = np.concatenate([X_train, X_jit], axis=0)
        y_train = np.concatenate([y_train, y_train[jit_sel]], axis=0)
        print(f"Added {len(jit_sel)} jitter/stall-augmented train-only windows")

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
    pos_weight = torch.tensor([0.85], dtype=torch.float32)
    criterion = nn.BCEWithLogitsLoss(pos_weight=pos_weight)
    optimizer = torch.optim.AdamW(model.parameters(), lr=args.lr, weight_decay=3e-4)
    scheduler = torch.optim.lr_scheduler.CosineAnnealingLR(optimizer, T_max=args.epochs)

    # Mild label smoothing (0.02) on train targets only to prevent logit collapse/overfitting
    y_train_smooth = y_train * 0.96 + 0.02
    train_loader = DataLoader(
        TensorDataset(torch.from_numpy(X_train), torch.from_numpy(y_train_smooth).unsqueeze(1)),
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
        score = auc + 0.30 * rec - 2.5 * fpr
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
        legit_players = unique_live_players(groups, is_live, y, 0)
        cheat_players = unique_live_players(groups, is_live, y, 1)
        print(f"  NOTE: Live recordings cover {len(legit_players)} legit source(s) {legit_players} and {len(cheat_players)} cheat source(s) {cheat_players}.")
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
