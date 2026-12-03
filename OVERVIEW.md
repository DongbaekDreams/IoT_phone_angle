# Project overview (short)

**CSC 8223** — *Federated Learning with Smartphone Sensors*

Android app that classifies **six phone poses** from motion sensors, trains **on-device**, then improves via **FedAvg**. Raw sensor data never leaves the phone — only model weights and counts are shared.

## Core question

Can two phones with different local data learn a model that beats either phone alone?

## What the app does

| Tab | Role |
|-----|------|
| **Home** | Checklist: claim slot → sync → collect → train → federate → compare |
| **Collect** | Record pose trials (hold phone ~2 s in each pose) |
| **Model** | Train local baseline, metrics, live test |
| **Sync** | Connect (Git or LAN) + run one federated round |
| **Results** | Local vs peer vs global on held-out trials |

**Extra credit:** typed search-query detection (tap model) under Home → Extra credit; can federate over Git only.

## Key facts

- **6 poses:** screen up/down, portrait up/down, landscape left/right
- **Non-IID split:** each phone trains on half the poses (by nationality × Class/Personal slot) so federation actually helps
- **Slots:** `canada-class`, `canada-personal`, `peru-class`, `peru-personal` — claim locks a phone forever
- **Privacy:** uploads are allowlisted (`PrivacyGuard`); no raw trials in git
- **Transports:** LAN (`server/fedavg_server.py`) or GitHub Contents API
- **Models kept separate:** local baseline, round-local update, global (FedAvg), peer baseline

## Repo map

```
app/          Android client (Kotlin) — sensors, ML, UI, federation
server/       Python FedAvg LAN server
tools/        aggregate_from_git.py (FedAvg without the LAN server)
federation/   Shared round updates + global models (git sync)
docs/         Typed-word pipeline + Phase 1 survey
CSC8223_Project2026.md   Requirements / plan (source of truth)
README.md                Full setup + run instructions
ROADMAP.md               Progress checklists
```

## Typical workflow

1. Claim a slot on each phone  
2. Collect ≥10 trials per primary pose, ≥4 per other pose  
3. Train local baseline  
4. Federate: Train from global → Send update → Aggregate → Get global  
5. Compare local / peer / global on Results  

## Status (high level)

Core pose FL pipeline, UI, LAN/Git sync, privacy guards, and unit tests are in place. Typed-word extra credit is implemented locally; two-phone real-data federation runs are the main remaining validation.
