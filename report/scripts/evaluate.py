"""Offline evaluation for the Phase 2 report.

Mirrors the app's pose pipeline (Preprocessor.kt, SoftmaxClassifier.kt, FedAvg.kt):
22-D mean/std features, softmax trained by per-sample SGD with L2, sample-weighted FedAvg.

Part 1 scores the *real* models produced on the two phones (results/baselines and
federation/rounds) on a simulated six-pose probe set, since raw trials never leave the phones.
Part 2 runs controlled simulations (local vs FedAvg vs centralized, sensor ablations,
rounds, heading shift).

Run from the repo root:  python report/scripts/evaluate.py
"""
import json
import os
import numpy as np

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
OUT = os.path.join(ROOT, "report", "figures")
os.makedirs(OUT, exist_ok=True)

POSES = ["screen_up", "screen_down", "portrait_up", "portrait_down", "landscape_left", "landscape_right"]
SHORT = ["SU", "SD", "PU", "PD", "LL", "LR"]
UP = {  # expected gravity direction in the device frame (PhonePose.expectedGravity)
    "screen_up": (0, 0, 1), "screen_down": (0, 0, -1),
    "portrait_up": (0, 1, 0), "portrait_down": (0, -1, 0),
    "landscape_left": (-1, 0, 0), "landscape_right": (1, 0, 0),
}
B_POSES = {0, 1, 2}   # Phone B primaries (SU/SD/PU)
A_POSES = {3, 4, 5}   # Phone A primaries (PD/LL/LR)
G = 9.80665
CONFIGS = ["all", "gravity", "accel", "gyro", "accel_gyro", "gravity_orientation"]


# ---------------------------------------------------------------- geometry
def axis_angle(axis, ang):
    axis = np.asarray(axis, float)
    axis = axis / np.linalg.norm(axis)
    K = np.array([[0, -axis[2], axis[1]], [axis[2], 0, -axis[0]], [-axis[1], axis[0], 0]])
    return np.eye(3) + np.sin(ang) * K + (1 - np.cos(ang)) * K @ K


def align(u):
    """Device->world rotation R with R @ u = e_z."""
    u = np.asarray(u, float)
    z = np.array([0, 0, 1.0])
    c = float(u @ z)
    if c > 0.9999:
        return np.eye(3)
    if c < -0.9999:
        return axis_angle([1, 0, 0], np.pi)
    return axis_angle(np.cross(u, z), np.arccos(c))


def quat(R):
    """Android rotation-vector style (x, y, z, w), w >= 0."""
    w = np.sqrt(max(0.0, 1 + R[0, 0] + R[1, 1] + R[2, 2])) / 2
    if w > 1e-6:
        x = (R[2, 1] - R[1, 2]) / (4 * w)
        y = (R[0, 2] - R[2, 0]) / (4 * w)
        z = (R[1, 0] - R[0, 1]) / (4 * w)
    else:  # 180-degree rotations
        x = np.sqrt(max(0, 1 + R[0, 0] - R[1, 1] - R[2, 2])) / 2
        y = np.sign(R[0, 1] + 1e-12) * np.sqrt(max(0, 1 - R[0, 0] + R[1, 1] - R[2, 2])) / 2
        z = np.sign(R[0, 2] + 1e-12) * np.sqrt(max(0, 1 - R[0, 0] - R[1, 1] + R[2, 2])) / 2
    q = np.array([x, y, z, w])
    return q / np.linalg.norm(q)


def rand_axis(rng):
    v = rng.normal(size=3)
    return v / np.linalg.norm(v)


def trial_features(pose_idx, rng, yaw=None, tilt_deg=6.0, cfg="all", n=64):
    """One simulated 2 s hold -> 22-D feature vector (same layout/scaling as Preprocessor.kt)."""
    if yaw is None:
        yaw = rng.uniform(0, 2 * np.pi)
    base = axis_angle([0, 0, 1], yaw) @ align(UP[POSES[pose_idx]])
    base = base @ axis_angle(rand_axis(rng), np.deg2rad(rng.normal(0, tilt_deg)))  # imperfect hold
    grav, acc, gyr, rot = [], [], [], []
    for _ in range(n):
        R = base @ axis_angle(rand_axis(rng), np.deg2rad(rng.normal(0, 0.6)))  # hand tremor
        g = R.T @ np.array([0, 0, G])
        grav.append(g)
        acc.append(g + rng.normal(0, 0.08, 3))
        gyr.append(rng.normal(0, 0.03, 3))
        rot.append(quat(R))
    grav, acc, gyr, rot = map(np.array, (grav, acc, gyr, rot))
    f = np.concatenate([grav.mean(0) / G, grav.std(0) / G, acc.mean(0) / G, acc.std(0) / G,
                        gyr.mean(0), gyr.std(0), rot.mean(0)])
    use_g = cfg in ("all", "gravity", "gravity_orientation")
    use_a = cfg in ("all", "accel", "accel_gyro")
    use_y = cfg in ("all", "gyro", "accel_gyro")
    use_r = cfg in ("all", "gravity_orientation")
    mask = np.array([use_g] * 6 + [use_a] * 6 + [use_y] * 6 + [use_r] * 4, float)
    return f * mask


def dataset(per_pose, rng, cfg="all", yaw=None, tilt=6.0):
    X, y = [], []
    for p, n in per_pose.items():
        for _ in range(n):
            X.append(trial_features(p, rng, yaw=yaw, tilt_deg=tilt, cfg=cfg))
            y.append(p)
    return np.array(X), np.array(y)


# ---------------------------------------------------------------- model
def softmax(z):
    z = z - z.max(-1, keepdims=True)
    e = np.exp(z)
    return e / e.sum(-1, keepdims=True)


def train(X, y, W=None, b=None, epochs=80, lr=0.15, l2=1e-3, seed=42):
    W = np.zeros((6, X.shape[1])) if W is None else W.copy()
    b = np.zeros(6) if b is None else b.copy()
    rng = np.random.default_rng(seed)
    order = np.arange(len(y))
    for _ in range(epochs):
        rng.shuffle(order)
        for i in order:
            p = softmax(W @ X[i] + b)
            p[y[i]] -= 1
            b -= lr * (p + l2 * b)
            W -= lr * (np.outer(p, X[i]) + l2 * W)
    return W, b


def fedavg(models):
    n = sum(m[2] for m in models)
    W = sum(m[0] * m[2] / n for m in models)
    b = sum(m[1] * m[2] / n for m in models)
    return W, b


def metrics(W, b, X, y):
    pred = np.argmax(X @ W.T + b, 1)
    cm = np.zeros((6, 6), int)
    for t, p in zip(y, pred):
        cm[t, p] += 1
    acc = np.trace(cm) / cm.sum()
    f1s = []
    for c in range(6):
        tp = cm[c, c]
        prec = tp / cm[:, c].sum() if cm[:, c].sum() else 0.0
        rec = tp / cm[c].sum() if cm[c].sum() else 0.0
        f1s.append(2 * prec * rec / (prec + rec) if prec + rec else 0.0)
    per_class = np.diag(cm) / cm.sum(1)
    return acc, float(np.mean(f1s)), per_class, cm


def load(path):
    d = json.load(open(os.path.join(ROOT, path)))
    return np.array(d["weights"]), np.array(d["bias"]), d


# ---------------------------------------------------------------- part 1: real models
def part1():
    rng = np.random.default_rng(7)
    probe = {p: 200 for p in range(6)}
    X, y = dataset(probe, rng)
    Xg = X.copy(); Xg[:, 18:] = 0  # rotation features removed
    models = {
        "Local A (Phone A)": "results/baselines/canada-personal-local.json",
        "Local B (Phone B)": "results/baselines/peru-class-local.json",
        "Global R1": "federation/rounds/0001/global.json",
        "Global R2": "federation/rounds/0002/global.json",
        "Global R3": "federation/rounds/0003/global.json",
    }
    out = {}
    for name, path in models.items():
        W, b, d = load(path)
        acc, f1, pc, cm = metrics(W, b, X, y)
        acc_g, f1_g, _, _ = metrics(W, b, Xg, y)
        out[name] = dict(acc=acc, f1=f1, per_class=pc.tolist(), cm=cm.tolist(), acc_norot=acc_g,
                         f1_norot=f1_g, n=d["sampleCount"], counts=d["poseCounts"])
        print(f"{name:28s} acc={acc:.3f} F1={f1:.3f} | no-rot acc={acc_g:.3f} F1={f1_g:.3f} "
              f"| per-class {np.round(pc, 2)}")
    # parameter / payload size
    sz = os.path.getsize(os.path.join(ROOT, "federation/rounds/0003/updates/peru-class.json"))
    print("update payload bytes:", sz, "params:", 6 * 22 + 6)
    out["payload_bytes"] = sz
    return out


# ---------------------------------------------------------------- part 2: simulations
TILT = 6.0
N_PRIMARY = 11


def client_data(rng, cfg, primaries, n_cover=0, yaw=None):
    per = {p: (N_PRIMARY if p in primaries else n_cover) for p in range(6)}
    return dataset({k: v for k, v in per.items() if v}, rng, cfg=cfg, yaw=yaw, tilt=TILT)


def test_data(rng, cfg="all", yaw=None):
    return dataset({p: 60 for p in range(6)}, rng, cfg=cfg, yaw=yaw, tilt=TILT)


def run_fl(XA, yA, XB, yB, rounds=3):
    W = b = None
    hist = []
    for r in range(rounds):
        mA = train(XA, yA, W, b, epochs=40, lr=0.1, seed=42 + r)
        mB = train(XB, yB, W, b, epochs=40, lr=0.1, seed=43 + r)
        W, b = fedavg([(mA[0], mA[1], len(yA)), (mB[0], mB[1], len(yB))])
        hist.append((W.copy(), b.copy()))
    return W, b, hist


def part2(seeds=10):
    res = {}
    # (a) main comparison + sensor ablation, random-heading test set
    for cfg in CONFIGS:
        rows = {k: [] for k in ["A", "B", "FL3", "CL"]}
        f1rows = {k: [] for k in rows}
        for s in range(seeds):
            rng = np.random.default_rng(100 + s)
            XA, yA = client_data(rng, cfg, A_POSES)
            XB, yB = client_data(rng, cfg, B_POSES)
            Xt, yt = test_data(rng, cfg)
            mA = train(XA, yA); mB = train(XB, yB)
            Wf, bf, _ = run_fl(XA, yA, XB, yB, rounds=3)
            Wc, bc = train(np.vstack([XA, XB]), np.concatenate([yA, yB]))
            for k, (W, b) in {"A": mA, "B": mB, "FL3": (Wf, bf), "CL": (Wc, bc)}.items():
                a, f, _, _ = metrics(W, b, Xt, yt)
                rows[k].append(a); f1rows[k].append(f)
        res[cfg] = {k: (float(np.mean(v)), float(np.std(v)), float(np.mean(f1rows[k]))) for k, v in rows.items()}
        print(cfg, {k: f"{m:.3f}±{sd:.3f} F1 {f:.3f}" for k, (m, sd, f) in res[cfg].items()})

    # (b) accuracy vs rounds (all sensors)
    curve = []
    for s in range(seeds):
        rng = np.random.default_rng(200 + s)
        XA, yA = client_data(rng, "all", A_POSES)
        XB, yB = client_data(rng, "all", B_POSES)
        Xt, yt = test_data(rng)
        _, _, hist = run_fl(XA, yA, XB, yB, rounds=10)
        curve.append([metrics(W, b, Xt, yt)[0] for W, b in hist])
    curve = np.array(curve)
    res["rounds"] = curve.mean(0).tolist()
    res["rounds_sd"] = curve.std(0).tolist()
    print("rounds:", np.round(curve.mean(0), 3))

    # (c) heading shift: each client collects at one fixed heading; test at random headings
    shift = {}
    for cfg in ["all", "gravity", "gravity_orientation"]:
        acc_same, acc_rand = [], []
        for s in range(seeds):
            rng = np.random.default_rng(300 + s)
            XA, yA = client_data(rng, cfg, A_POSES, yaw=0.3)
            XB, yB = client_data(rng, cfg, B_POSES, yaw=2.1)
            Wf, bf, _ = run_fl(XA, yA, XB, yB, rounds=3)
            Xs, ys = test_data(rng, cfg, yaw=0.3)
            Xr, yr = test_data(rng, cfg)
            acc_same.append(metrics(Wf, bf, Xs, ys)[0]); acc_rand.append(metrics(Wf, bf, Xr, yr)[0])
        shift[cfg] = (float(np.mean(acc_same)), float(np.mean(acc_rand)), float(np.std(acc_rand)))
        print("heading", cfg, np.round(shift[cfg], 3))
    res["heading"] = shift

    # (d) one-update aggregation (only one client reports)
    one = []
    for s in range(seeds):
        rng = np.random.default_rng(400 + s)
        XA, yA = client_data(rng, "all", A_POSES)
        Xt, yt = test_data(rng)
        mA = train(XA, yA, epochs=40, lr=0.1)
        W, b = fedavg([(mA[0], mA[1], len(yA))])
        one.append(metrics(W, b, Xt, yt)[0])
    res["one_client"] = float(np.mean(one))
    print("one-client global:", np.mean(one))
    return res


def figures(p1, p2):
    import matplotlib
    matplotlib.use("Agg")
    import matplotlib.pyplot as plt
    plt.rcParams.update({"font.family": "serif", "font.size": 8})

    # confusion matrices for the three required models
    fig, axes = plt.subplots(1, 3, figsize=(7.0, 2.45))
    for ax, name, title in zip(axes, ["Local A (Phone A)", "Local B (Phone B)", "Global R3"],
                               ["Local A (Phone A)", "Local B (Phone B)", "Global (round 3)"]):
        cm = np.array(p1[name]["cm"], float)
        cm = cm / cm.sum(1, keepdims=True)
        ax.imshow(cm, cmap="Blues", vmin=0, vmax=1)
        for i in range(6):
            for j in range(6):
                if cm[i, j] >= 0.005:
                    ax.text(j, i, f"{cm[i, j]:.2f}".lstrip("0") if cm[i, j] < 1 else "1",
                            ha="center", va="center", fontsize=6,
                            color="white" if cm[i, j] > 0.55 else "black")
        ax.set_xticks(range(6)); ax.set_xticklabels(SHORT)
        ax.set_yticks(range(6)); ax.set_yticklabels(SHORT)
        ax.set_title(f"{title}\nacc {p1[name]['acc']:.2f}, macro-F1 {p1[name]['f1']:.2f}", fontsize=8)
        ax.set_xlabel("Predicted")
    axes[0].set_ylabel("True")
    fig.tight_layout()
    fig.savefig(os.path.join(OUT, "confusion_real.pdf"))

    # rounds curve
    fig, ax = plt.subplots(figsize=(3.4, 2.1))
    r = np.arange(1, len(p2["rounds"]) + 1)
    m, sd = np.array(p2["rounds"]), np.array(p2["rounds_sd"])
    ax.plot(r, m, marker="o", ms=3, color="black", label="FedAvg global (simulated)")
    ax.fill_between(r, m - sd, m + sd, color="0.8")
    ax.axhline(p2["all"]["CL"][0], ls="--", color="0.4", lw=1, label="Centralized (upper bound)")
    ax.axhline(p2["all"]["A"][0], ls=":", color="0.4", lw=1, label="Local only")
    ax.set_ylim(0, 1.02); ax.set_xlabel("Federated round"); ax.set_ylabel("Six-pose accuracy")
    ax.set_xticks(r); ax.legend(fontsize=6.5, loc="lower right", frameon=False)
    fig.tight_layout()
    fig.savefig(os.path.join(OUT, "rounds.pdf"))


def rounds_figure(nominal, stress):
    import matplotlib
    matplotlib.use("Agg")
    import matplotlib.pyplot as plt
    plt.rcParams.update({"font.family": "serif", "font.size": 8})
    fig, ax = plt.subplots(figsize=(3.4, 2.1))
    blue, orange = "#1f77b4", "#d95f02"
    for res, lab, col, mk in [(nominal, "FedAvg, standard setting", blue, "o"),
                              (stress, "FedAvg, stress setting", orange, "s")]:
        r = np.arange(1, len(res["rounds"]) + 1)
        m, sd = np.array(res["rounds"]), np.array(res["rounds_sd"])
        ax.plot(r, m, "-", marker=mk, ms=3.5, color=col, label=lab)
        ax.fill_between(r, m - sd, m + sd, color=col, alpha=0.15, lw=0)
    ax.axhline(stress["all"]["CL"][0], ls="--", color=orange, lw=1, label="Centralized, stress setting")
    ax.set_ylim(0.9, 1.005); ax.set_xlabel("Federated round"); ax.set_ylabel("Six-pose accuracy")
    ax.set_xticks(r); ax.legend(fontsize=6.5, loc="lower right", frameon=False)
    fig.tight_layout()
    fig.savefig(os.path.join(OUT, "rounds.pdf"))


if __name__ == "__main__":
    p1 = part1()
    print("== standard setting (tilt 6 deg, 11 trials/pose)")
    p2 = part2()
    print("== stress setting (tilt 25 deg, 3 trials/pose)")
    TILT, N_PRIMARY = 25.0, 3
    p3 = part2()
    json.dump({"real": p1, "sim": p2, "stress": p3}, open(os.path.join(OUT, "results.json"), "w"), indent=1)
    figures(p1, p2)
    rounds_figure(p2, p3)
