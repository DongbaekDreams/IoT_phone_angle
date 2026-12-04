# CSC 8223 Phase 2 Submission: Federated Learning with Smartphone Sensors

**Team:** Carter Tierney and Jacob Cartwright, Georgia State University (CSC 8223 Internet of Things)

## Package contents

| Path | What it is |
|------|------------|
| `CartwrightJ_TierneyC_ProjectReport_IoT.pdf` | Phase 2 project report |
| `README.md` | This file: package overview and the phones' sync repository |
| `Sources/` | All project code, the prebuilt Android client, and its own `README.md` with required software versions and step-by-step build/run instructions for the client app, server, and evaluation code |
| `Sources/PhoneAngle-debug.apk` | Prebuilt Android client (debug build, installs on Android 8.0+) |

Start with [`Sources/README.md`](Sources/README.md) to build and run the system.

## Private values removed from this package

The only private setting in the code was the default GitHub sync repository in
`Sources/app/src/main/java/edu/iot/phoneangle/ProjectSettings.kt`. It has been replaced with a **dummy**:

```kotlin
const val DEFAULT_GITHUB_REPO = "YOUR_GITHUB_USER/YOUR_SYNC_REPO"
```

A comment next to it marks it as a dummy value. Either replace it with your own `owner/repo` before building,
or (easier) leave it and type the real `owner/repo` on the app's **Sync** tab. The prebuilt APK was built
with the dummy value, so with the APK you must enter the repository on the Sync tab.

No GitHub token is stored anywhere in the code; tokens are only ever typed into the app on each phone and kept
in app-private storage (Android backups are disabled for the app).

## The phones' sync repository (Git mode)

In Git mode there is no server: the phones exchange model weights through a GitHub repository, reading and
writing small JSON files with the
[GitHub REST API repository-contents endpoints](https://docs.github.com/en/rest/repos/contents).
Phones never need to be online at the same time. (LAN mode, with the Python server instead, is in
`Sources/README.md`.)

### What the repository needs

- A **private** repository with a **`main`** branch that has at least one commit (e.g. created with a README).
  It can be empty otherwise; the phones create `federation/` and `results/` on first use. We used the project
  repository itself; the app only touches those two folders.
- A **fine-grained personal access token** limited to that repository with **Contents: Read and write**
  ([GitHub Docs: fine-grained tokens](https://docs.github.com/en/authentication/keeping-your-account-and-data-secure/managing-your-personal-access-tokens#creating-a-fine-grained-personal-access-token)).
  Fine-grained tokens only reach repositories owned by the token's account or organization, so the simplest
  setup is one token from the repository owner, entered on both phones.

### Connecting the phones

1. **Home** → claim a slot on each phone (one Canada, one Peru, so the pair covers all six poses).
2. **Sync** tab → mode **Git** → repository `owner/name` (a pasted GitHub URL also works) → branch `main` →
   paste the token → **Test connection**. Success reads "Connected to owner/name@main (write access)".
3. Each round: **1 Train from global** → **2 Send update** on both phones → **Aggregate round now** on one
   phone → **3 Get new global** on both phones.

Instead of the in-app button, a round can be aggregated from a laptop clone of the repository with
`python tools/aggregate_from_git.py --commit` (FedAvg for round latest+1, then commit and push).

### What the phones write to the repository

```
federation/latest.json                        {"round": N}
federation/rounds/NNNN/updates/<client>.json  one phone's weights + sample counts for round N
federation/rounds/NNNN/global.json            FedAvg global model for round N
federation/typed/<client>.json                typed-word tap model (weights/statistics only)
results/baselines/<client>-local.json         each phone's independent local-only model
results/bindings/<client>.json                permanent phone -> slot claims
results/<client>/<timestamp>-<kind>.json      held-out metrics and confusion matrices
```

Raw sensor trials never leave the phones; `PrivacyGuard` rejects any upload whose keys are not on the
weights/counts/metrics allowlist.
