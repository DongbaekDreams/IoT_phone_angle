# Sources: Federated Learning with Smartphone Sensors

CSC 8223 Phase 2, Carter Tierney and Jacob Cartwright.

An Android app that classifies six phone poses from motion sensors, trains a softmax model on each phone, and
combines the phones' models with Federated Averaging (FedAvg). Raw sensor data never leaves the phone; only
weights, sample counts and metrics are shared, either through a small Python LAN server or through a private
GitHub repository. The extra-credit extension spots typed search queries (`google` / `yahoo`) from tap motion
alone and can also be federated.

> **Dummy value:** `app/src/main/java/edu/iot/phoneangle/ProjectSettings.kt` contains
> `DEFAULT_GITHUB_REPO = "YOUR_GITHUB_USER/YOUR_SYNC_REPO"`. This is a placeholder for our private sync
> repository. Replace it with your own `owner/repo` before building, or enter the repository on the app's
> **Sync** tab at run time. Setup of that repository is described in the top-level `../README.md`.

## 1. Required systems and software

| Component | Minimum required | Version we built and tested with | Notes |
|-----------|------------------|----------------------------------|-------|
| Build machine OS | Windows 10/11, macOS or Linux | Windows 11 Pro | Anything that runs Android Studio and Python |
| [Android Studio](https://developer.android.com/studio) | Ladybug 2024.2.1 or newer | 2026.1 series (build AI-261.25134.95) | Required by Android Gradle Plugin 8.7; includes the JDK, SDK Manager and emulator |
| JDK | 17 | OpenJDK 17.0.19 | Android Studio's bundled JDK is fine |
| Android SDK Platform | API 35 (Android 15) | API 35 | `compileSdk = 35`, `targetSdk = 35`; install via Android Studio → SDK Manager |
| Android SDK Build-Tools | 34.0.0 | 34.0.0 | Default for AGP 8.7; Gradle downloads it automatically if missing |
| Android SDK Platform-Tools (`adb`) | any recent | 37.0.0 (adb 1.0.41) | Only needed to install the APK from the command line |
| Gradle | 8.9 | 8.9 | Downloaded automatically by the included wrapper (`gradlew` / `gradlew.bat`) |
| Android Gradle Plugin | 8.7.3 | 8.7.3 | Declared in `build.gradle.kts`; downloaded automatically |
| Kotlin | 2.0.21 | 2.0.21 | Declared in `build.gradle.kts`; downloaded automatically |
| AndroidX / Material | core-ktx 1.15.0, appcompat 1.7.0, material 1.12.0, constraintlayout 2.2.0, activity-ktx 1.9.3, fragment-ktx 1.8.5 | same | Downloaded automatically from Google Maven / Maven Central |
| Test libraries | JUnit 4.13.2, org.json 20240303 | same | JVM unit tests only |
| Phones (clients) | Two Android phones, **Android 8.0 (API 26) or newer** | Two physical Android phones | Need accelerometer and gyroscope; gravity and rotation-vector sensors are used when present. An emulator works only for synthetic-data dry runs |
| [Python](https://www.python.org/downloads/) (server + evaluation scripts) | **3.10** | 3.14.6 | Standard library only, no `pip install` needed |
| [Git](https://git-scm.com/downloads) | any 2.x | 2.55.0 | Only for laptop-side aggregation (`tools/aggregate_from_git.py --commit`) |
| GitHub account | free plan | free plan | Only for Git-mode federation; see `../README.md` |
| [TeX Live](https://tug.org/texlive/) (optional) | 2023 | TeX Live 2025 (pdfTeX 1.40.28) | Only to rebuild the report PDF from `report/` |
| Network | Phones and laptop on the same Wi-Fi (LAN mode) **or** internet access (Git mode) | | |

## 2. Folder layout

```
Sources/
  PhoneAngle-debug.apk     prebuilt client app (built from this folder with the dummy repo value)
  app/                     Android client (Kotlin)
    src/main/java/edu/iot/phoneangle/
      ui/                  Home / Collect / Model / Sync / Ablations tabs
      sensors/, collection/, store/   sensor capture, trial recording, on-device storage
      ml/                  Preprocessor (22 features), SoftmaxClassifier, LocalTrainer, FedAvg, ModelStore, PoseWorkflow
      ml/typed/            extra credit: tap detector, tap position model, word spotter (Viterbi), typed federation
      federation/          LanServerTransport, GitHubTransport, PrivacyGuard, Aggregator
    src/test/              JVM unit tests (models, FedAvg, privacy guard, LAN + GitHub round trips)
  server/                  Python FedAvg LAN server (fedavg_server.py, fedlib.py) + tests
  tools/aggregate_from_git.py   FedAvg over the Git sync files from a laptop
  federation/, results/    the model weights and metrics from our actual runs (no raw sensor data)
  report/                  LaTeX source of the report (the PDF is in the package root)
  docs/                    Phase 1 report, typed-word pipeline notes
  CSC8223_Project2026.md   assignment requirements and our project plan
  OVERVIEW.md, ROADMAP.md  short project overview and development checklist
```

## 3. Client app (Android)

### Option A: install the prebuilt APK

1. On each phone enable **Developer options** and **USB debugging**
   ([Android Docs: Configure on-device developer options](https://developer.android.com/studio/debug/dev-options)).
2. Connect the phone by USB and run, from this folder:
   ```bash
   adb install -r PhoneAngle-debug.apk
   ```
   `adb` ships with the Android SDK Platform-Tools
   ([Android Docs: Android Debug Bridge](https://developer.android.com/tools/adb)).
   Alternatively copy the APK to the phone and open it (allow "install unknown apps" when asked).

### Option B: build from source

1. Install Android Studio, then in **SDK Manager** install *Android SDK Platform 35* (API 35).
2. **File → Open** this `Sources` folder. Android Studio creates `local.properties` (path to your SDK) and runs
   Gradle sync; the first sync downloads Gradle 8.9 and all dependencies.
3. (Optional) Replace the dummy `DEFAULT_GITHUB_REPO` in `ProjectSettings.kt` with your sync repository.
4. Connect a phone with USB debugging on
   ([Android Docs: Run apps on a hardware device](https://developer.android.com/studio/run/device))
   and press **Run ▶** with the `app` configuration selected.

Command-line build (needs `ANDROID_HOME` set, or a `local.properties` containing `sdk.dir=<path to SDK>`):

```bash
# Windows
gradlew.bat :app:assembleDebug
gradlew.bat :app:installDebug          # installs on the connected phone

# macOS / Linux
./gradlew :app:assembleDebug
./gradlew :app:installDebug
```

The APK is written to `app/build/outputs/apk/debug/app-debug.apk`.

### Running the app on each phone

The app has five tabs: **Home** (checklist and next step), **Collect**, **Model**, **Sync**, **Ablations**
(local-only vs federated comparison). The **⋮** menu holds **Extra credit** and **Dev tools** (experiments,
synthetic data, resets).

1. **Home** → claim a slot: nationality (Canada / Peru) × Class / Personal. The pose split is non-IID:
   Peru phones train on *screen up, screen down, portrait up*; Canada phones train on *portrait down,
   landscape left, landscape right*. Use one Canada and one Peru phone so the pair covers all six poses.
   Claiming permanently binds this phone to that slot.
2. **Sync** → choose a transport and press **Test connection**:
   - **LAN:** start the server (section 4) and enter `http://<laptop LAN IP>:8080`.
   - **Git:** enter the sync repository `owner/name`, branch `main` and token (see `../README.md`).
3. **Collect** → record trials: tap a pose, get into position during the countdown, hold still for 2 s.
   Record at least 10 trials of each ★ primary pose and at least 4 of each other pose. Every 4th trial of each
   pose is held out for testing automatically.
4. **Model** → **Train local baseline**. Shows held-out accuracy and a live test.
5. **Sync** → one federated round: **1 Train from global** → **Train** (warm-starts from the current global model)
   → **2 Send update** on both phones → **Aggregate round now** on one phone → **3 Get new global** on both
   phones. Repeat for more rounds (we used three).
6. **Ablations** tab → **Get peer baseline and federated global** to compare this phone's local model, the
   other phone's local model and the federated model on this phone's held-out trials (accuracy and confusion
   matrices). **Share my results** uploads the metrics.

Dry run without real sensors: **⋮ → Dev tools → Experiments and synthetic data → Seed synthetic pose trials**,
then continue from step 4.

### Extra credit: typed search-query spotting

**⋮ → Extra credit:**

1. **Search queries** → **Start search queries**: type the prompted queries on the in-app training keyboard and tap search
   (about 20 `google`, 20 `yahoo` and 60 other queries). Set your grip in the top-right corner.
2. **Record idle** a few times without typing, so false taps can be measured.
3. **Train tap model**: shows held-out tap detection, key/row accuracy and the query confusion matrix.
4. **Live flagging**: type in the search box with the phone's normal keyboard. After a pause, `google` and
   `yahoo` searches are flagged from motion alone.
5. **Share & average with other phones** (Git mode only): uploads only weights/statistics to `federation/typed/<client>.json`; the
   average is weighted by training taps.

## 4. Server

### LAN FedAvg server

The server is plain standard-library Python, so there is nothing to build or install.

1. Check Python: `python --version` must print 3.10 or newer (on macOS/Linux use `python3`).
2. From this `Sources` folder start the server:
   ```bash
   python server/fedavg_server.py --port 8080 --root .
   ```
3. Check that it is up: open `http://localhost:8080/health` in a browser on the laptop. It should return a
   small JSON reply; `http://localhost:8080/status` shows the current round and which phones have sent updates.
4. Point both phones at it (Sync tab → **LAN** → `http://<laptop LAN IP>:8080` → **Test connection**) and run
   rounds as in section 3. Stop the server with Ctrl+C.

Details:

- Listens on `0.0.0.0:8080` (`--host` to change). It stores state in `federation/` and `results/` under
  `--root`, using the same file layout as Git mode.
- Find the laptop's LAN IP (`ipconfig` on Windows, `ip addr` / `ifconfig` on Linux/macOS) and enter
  `http://<ip>:8080` on each phone's Sync tab (LAN mode). From the Android emulator use `http://10.0.2.2:8080`.
- On Windows allow Python through the firewall for private networks when prompted.
- Endpoints: `GET /health`, `/status`, `/global`, `/baselines`; `POST /update`, `/aggregate`, `/baseline`,
  `/results`, `/reset`. Full description in `server/README.md`.
- The typed-word model federates over Git only.

To start over, either `POST /reset` (archives `federation/` to `federation.old-<timestamp>/`) or delete
`federation/` and `results/`. The copies shipped here contain our own runs.

### Git mode (no server)

The phones talk to the GitHub Contents API directly; aggregation runs on a phone (**Aggregate round now**) or
on a laptop clone of the sync repository:

```bash
python tools/aggregate_from_git.py            # FedAvg for round latest+1
python tools/aggregate_from_git.py --commit   # ...and commit + push
```

Repository and token setup, with links to GitHub's documentation: see `../README.md`.

## 5. Evaluation code

The evaluation code runs inside the app on each phone, because the held-out trials never leave the phone.
It needs the app installed on two phones, one claimed as a Canada slot and one as a Peru slot, and a working
transport (LAN server or Git repository). The steps below reproduce the experiments in the report.

### Experiment 1: local-only vs federated pose models (report Tables 2 and 4)

1. On both phones, collect trials (**Collect** tab: at least 10 per ★ primary pose, at least 4 per other pose).
2. On both phones, **Model** tab → **Train local baseline**. The held-out accuracy of this phone's local model
   is shown immediately. The baseline is shared with the other phone automatically when this phone sends its
   first federated update.
3. Run three federated rounds from the **Sync** tab (section 3, step 5).
4. On both phones, **Ablations** tab → **Get peer baseline and federated global**. The screen scores this
   phone's local model, the other phone's local model and the federated model on this phone's held-out trials
   and shows overall accuracy, per-pose results and a confusion matrix for each.
5. Tap **Share my results** to upload the metrics as `results/<client>/<timestamp>-<kind>.json`.

### Experiment 2: sensor ablation, the technical contribution (report Table 5)

1. On a phone that already has collected trials, open **⋮ → Dev tools → Experiments and synthetic data**.
2. Tap **Run all sensor ablations**. The app retrains the local model once per sensor combination (all
   sensors, gravity only, gravity + rotation, accelerometer only, accelerometer + gyroscope, gyroscope only)
   on the same training trials and scores each on the same held-out trials.
3. Results for each configuration appear on the screen and in the saved-experiments list below it.
   To test a single combination, pick the sensors and tap **Run experiment (selected sensors)** instead.
4. Repeat on the second phone.

### Experiment 3: typed search-query spotting, extra credit (report Tables 6 to 8)

1. On each phone, collect search queries and idle recordings (section 3, "Extra credit", steps 1 and 2).
2. **⋮ → Extra credit → Train tap model**. The screen reports query accuracy, macro-F1, the false-flag rate,
   the query confusion matrix (google / yahoo / other) and tap-level diagnostics on held-out queries.
3. Optional live test: **Live flagging** and type searches on the phone's normal keyboard.
4. Federated model (Git mode): tap **Share & average with other phones** on both phones, then once more on
   the first phone so its average also includes the second phone's model. Switch the Extra credit screen to the
   federated model to see it scored on this phone's queries, and compare with the local model's numbers.

### Laptop-side evaluation scripts

Run from a clone of the sync repository (or this folder):

```bash
# FedAvg the updates for round latest+1 in federation/rounds/, weighted by each phone's sample count.
# Writes federation/rounds/NNNN/global.json and federation/latest.json and prints the contributors.
python tools/aggregate_from_git.py

# Same, then git add/commit/push the new global model
python tools/aggregate_from_git.py --commit
```

The JSON files under `results/` (ours are included) hold the held-out metrics and confusion matrices that the
app uploaded, and `federation/rounds/` holds every round's per-phone updates and global models.

### Automated tests

```bash
# Android/Kotlin JVM unit tests: softmax + FedAvg math, stable holdout split, privacy guard,
# payload codecs, typed-word model, a LAN round trip against the real Python server
# (skipped if Python is not on PATH), and a GitHub round trip against a fake API.
gradlew.bat :app:testDebugUnitTest          # Windows
./gradlew :app:testDebugUnitTest            # macOS / Linux

# Python server tests
python -m unittest server/test_federation.py
```

The Kotlin test report is written to `app/build/reports/tests/testDebugUnitTest/index.html`.

Optional: `RealDataReplayTest` replays exported typed-word recordings when the environment variables
`TYPED_DATA_DIR` (folder of exported trials) and `TYPED_MODEL` (exported model JSON) are set; otherwise it is
skipped. Raw recordings are not included in this package because they never leave the phones.

## 6. Rebuilding the report (optional)

The submitted PDF is in the package root. To rebuild it from `report/` (needs TeX Live with the IEEEtran
class, which a full TeX Live install includes):

```bash
cd report
pdflatex Phase2_Report.tex
bibtex Phase2_Report
pdflatex Phase2_Report.tex
pdflatex Phase2_Report.tex
```

## 7. Privacy

Trials stay in the app's private storage. Upload payload types can only hold weights, counts and metrics, and
`PrivacyGuard` (Kotlin and Python) rejects any upload with unexpected keys or keys that look like raw sensor
data. GitHub tokens are entered on the phone only and never written to the repository.
