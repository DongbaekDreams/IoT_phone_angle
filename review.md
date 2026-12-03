# Review: key terms & concepts

Study sheet for **CSC 8223 — Federated Learning with Smartphone Sensors**.  
Written for someone with **basic programming** only. Skip the Extra credit section if you are only presenting the required pose project.

---

## 1. The big idea (say this in one sentence)

Two phones each see only **half** of the six phone poses. Each trains a model on its own data. They share **model weights** (not raw sensor recordings). Averaging those weights builds a **global** model that should recognize **all six** poses better than either phone alone.

**Core question:** *Can devices with different local data collaboratively learn a model that performs better than either device can learn alone?*

---

## 2. Machine learning basics

| Term | Plain-English meaning |
|------|------------------------|
| **Model** | A set of numbers (weights) that takes sensor features in and outputs a pose guess. |
| **Train / training** | Adjust those numbers so predictions match the labeled examples you collected. |
| **Inference / predict / live test** | Use a trained model on new sensor data *without* changing the weights. |
| **Label** | The correct answer for a training example (e.g. “portrait_down”). |
| **Feature / feature vector** | Numbers computed from raw sensors (here: means and standard deviations). The model never sees the full time series for poses — only these summaries. |
| **Classifier** | A model that picks a **class** (one of the six poses). |
| **Softmax** | Math that turns six raw scores into six probabilities that add to 1. Highest probability = predicted pose. |
| **Weights / bias** | The trainable numbers inside the softmax classifier. These are what get uploaded in federation. |
| **Gradient descent** | Repeated tiny updates to weights to reduce prediction error on local data. |
| **Overfitting** | Memorizing your training trials so well that new trials (or the other phone) fail. |
| **Generalization** | Doing well on data the model did not train on (held-out trials, other phone, other grip). |

---

## 3. Data & evaluation terms

| Term | Plain-English meaning |
|------|------------------------|
| **Trial** | One labeled recording (~2 second hold in a pose). Stored on the phone as JSON. |
| **Dataset** | All trials on that phone. |
| **Train / test split (holdout)** | Some trials train the model; some are held back only for scoring. This app uses a **stable holdout**: every 4th trial of each pose (by recording order) is test. |
| **Accuracy** | Fraction of predictions that match the label. |
| **Per-class accuracy** | Accuracy for one pose only (e.g. how often “screen up” is correct). |
| **Confusion matrix** | Table: rows = true pose, columns = predicted pose. Shows which poses get mixed up. |
| **Macro-F1** | Average of per-class F1 scores. Treats rare and common poses more fairly than overall accuracy alone. |
| **Baseline** | A reference model to beat. Here: each phone’s **local-only** model trained from scratch on that phone. |
| **Ablation** | Turn pieces off on purpose (e.g. gyro-only vs all sensors) and re-measure. Shows which sensors matter. **This is the required technical contribution.** |

**Minimum data (current app rules):** ≥ **10** trials per ★ primary pose, ≥ **4** per other pose.

---

## 4. Phone sensors (what the model “hears”)

| Sensor | Roughly measures | Why it helps poses |
|--------|------------------|--------------------|
| **Accelerometer** | Linear acceleration + gravity feel | Tells which way is “down” when the phone is still. |
| **Gyroscope** | Rotation rate (spin) | Stronger for motion/typing; weaker alone for *static* holds. |
| **Gravity sensor** | Direction of gravity | Very useful for static orientation / pose. |
| **Rotation / orientation** | Phone attitude in space | Pitch / roll / yaw style orientation. |

**IMU** = inertial measurement unit → usually accel + gyro (sometimes more) as a group.

**Sensor config** = which channels are turned into features (accel only, gyro only, gravity, combined, **all**). Federation defaults to **all** (~22 features). Ablations compare the others.

---

## 5. The six poses

| Pose | How to hold the phone |
|------|------------------------|
| **Screen up** | Flat on a table, screen facing up |
| **Screen down** | Flat, screen facing down |
| **Portrait up** | Vertical, top edge up (normal “standing” phone) |
| **Portrait down** | Vertical, top edge down (upside down) |
| **Landscape left** | Vertical-ish, **left** edge pointing up |
| **Landscape right** | Vertical-ish, **right** edge pointing up |

---

## 6. Roles, slots, and non-IID data

| Term | Plain-English meaning |
|------|------------------------|
| **Client** | One participating phone in federated learning. |
| **Client A / Class phone** | Course role that mainly trains one half of the poses. |
| **Client B / Personal phone** | Course role that mainly trains the **other** half. |
| **Slot** | Permanent identity for a phone: nationality × Class/Personal. |
| **Claim / bind** | Lock this physical phone to one slot forever (reinstall can restore via hardware hash). |
| **Primary poses (★)** | The three poses this slot collects a lot of. |
| **Cover / other poses** | The remaining three — collect fewer trials so you can still evaluate all six. |
| **IID** | Independent and identically distributed — both phones see the same kind of data. |
| **Non-IID** | Phones see **different** data distributions. Required here so federation has something to fix. |

### Slots in this project

| Slot | ★ Primary poses |
|------|-----------------|
| `canada-class` | Screen up, screen down, portrait up |
| `canada-personal` | Portrait down, landscape left, landscape right |
| `peru-class` | Portrait down, landscape left, landscape right |
| `peru-personal` | Screen up, screen down, portrait up |

**Flag = whose phone (privacy / ownership).** Class/Personal = which pose half.  
**Pairing rule:** pick complementary halves. Same-nationality Class+Personal works. Both Class phones work.  
**Bad pair:** `canada-class` + `peru-personal` (same three poses — federation barely helps).

You are **peru-class** → primarily train portrait down, landscape left, landscape right.

---

## 7. Federated learning (the heart of the project)

| Term | Plain-English meaning |
|------|------------------------|
| **Federated learning (FL)** | Many devices train locally; a server (or shared repo) combines **updates**, not raw data. |
| **FedAvg** | Federated Averaging: new global weights = average of client weights, weighted by how many training samples each client used. |
| **Round** | One cycle: get global → train locally → send update → aggregate → new global. |
| **Warm start** | Begin local training from the current global weights instead of from scratch. |
| **Update / payload** | Uploaded package: weights, sample counts, pose counts, metrics, config — **not** raw trials. |
| **Aggregate** | Merge all clients’ updates for this round into one global model. |
| **Global model** | Shared model after FedAvg. Should cover all six poses. |
| **Local model** | Trained only on one phone’s data. |
| **Peer baseline** | The other phone’s local-only baseline, pulled so you can compare fairly on *your* held-out trials. |
| **Transport** | How phones exchange updates: **LAN server** or **GitHub** Contents API. |
| **Privacy rule** | Raw sensor samples stay on the phone. Only weights + allowed metadata leave. |
| **PrivacyGuard** | Code that **rejects** uploads that look like raw sensor data or have unexpected fields. |

### Four model slots (kept separate on purpose)

| Slot name | What it is |
|-----------|------------|
| **Local baseline** | Trained from scratch on this phone only. Never overwritten by FedAvg. |
| **Round-local** | Warm-started from global, then trained on local data; this is what you **upload**. |
| **Global** | Result of FedAvg for the current round. |
| **Peer baseline** | Other client’s local baseline (comparison only). |

### One federated round (Sync tab)

1. **Train from global** — warm-start + local training → round-local model  
2. **Send update** — upload weights/counts (+ publishes your baseline if you have one)  
3. **Aggregate** — when enough clients have sent (ideally both); early 1-client aggregate is warned  
4. **Get global** — download the new global model  

Do this for **2+ rounds**.

---

## 8. App workflow (tabs)

| Tab | Job |
|-----|-----|
| **Home** | Checklist: claim → sync → collect → train → federate → compare |
| **Collect** | Record pose trials |
| **Model** | Train local baseline, see metrics, live test (defaults to global once it exists) |
| **Sync** | Git/LAN settings + one FL round |
| **Results** | Score local vs peer vs global on **this phone’s** held-out trials; share results |

**Dev tools** (⋮ menu): HUD, experiments/ablations, synthetic seed data, resets.

---

## 9. System pieces (repo map, plain language)

| Piece | What it is |
|-------|------------|
| **Android app (`app/`)** | Kotlin client: sensors, training, UI, federation |
| **Kotlin** | Language of the Android app (like a modern Java for Android) |
| **LAN server (`server/fedavg_server.py`)** | Small Python server on a laptop; phones on same Wi‑Fi POST updates |
| **Git transport** | Phones read/write JSON into the private GitHub repo (no one needs to be online at the same time) |
| **`tools/aggregate_from_git.py`** | Laptop script to FedAvg from git files without the LAN server |
| **`federation/`** | Shared round updates + global models in git |
| **`results/`** | Shared baselines, slot bindings, published metrics |
| **Binding** | Record that slot X is claimed by a phone (install key + hardware-model hash) |

**What never goes to git:** raw trial JSON / sensor time series / GitHub tokens.

---

## 10. Metrics story you should be able to explain

On the **same** six-pose evaluation set (held-out trials):

1. **Local A** is strong on A’s primary poses, weaker on B’s.  
2. **Local B** is the opposite.  
3. **Global (FedAvg)** should improve the poses each phone barely saw, and often win overall.

**Ablations:** expect gravity / accel-heavy configs to matter most for *static* poses; gyro-only is usually weaker.

---

## 11. Extra credit only — typed search-query detection

Skip if you are not demoing this.

| Term | Meaning |
|------|---------|
| **Typed-word / search-query detection** | Guess whether the user typed a target like `google` / `yahoo` from **IMU motion only** — not by reading the keyboard text. |
| **Tap model** | Detect taps → predict tap position on a keyboard layout → spot target words among fillers. |
| **Idle** | Non-typing motion, used to measure false flags. |
| **Live flagging** | After a typing pause, show **Flagged** if the IMU pattern looks like a target query. |
| **Cross-device** | Model from phone A tested on phone B’s typing. |

Federation for typed models is Git-only in this project and is optional polish after the pose FL story works.

---

## 12. Glossary cheat sheet (quick scan)

- **On-device / local-first** — collect and train on the phone before networking.  
- **Sample count** — how many training examples contributed to an update (used to weight FedAvg).  
- **Pose counts** — how many trials of each pose went into that update.  
- **Preprocessing** — turn a raw trial into a fixed-length feature vector.  
- **Synthetic data** — fake pose trials for emulator dry-runs (not a substitute for the real demo).  
- **Round trip** — full send → aggregate → get-global cycle that proves the transport works.  
- **Allowlist** — only known-safe JSON keys may be uploaded.  
- **Demo-ready** — real data on both complementary phones, local baselines, ≥2 FL rounds, Results compare, ablations on real data.

---

## 13. Your personal checklist words (`peru-class`)

Know these cold for your role:

1. Claim **peru-class**  
2. Collect ★ **portrait down / landscape left / landscape right** (≥10 each) + cover of the other three (≥4 each)  
3. Train **local baseline**  
4. Run **FedAvg rounds** with Canada  
5. On **Results**, compare **local / peer / global**  
6. Run **sensor ablations** on your real data  

If you can explain every bold term in sections 2–7 out loud, you know enough to present the technical half of the project.
)
