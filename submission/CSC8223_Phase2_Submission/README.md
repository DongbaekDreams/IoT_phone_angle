# CSC 8223 Phase 2 Submission: Federated Learning with Smartphone Sensors

**Team:** Carter Tierney and Jacob Cartwright, Georgia State University (CSC 8223 Internet of Things)

## Package contents

| Path | What it is |
|------|------------|
| `CartwrightJ_TierneyC_ProjectReport_IoT.pdf` | Phase 2 project report |
| `README.md` | This file: package overview and GitHub sync-repository setup |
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

## Setting up the GitHub sync repository

The app has two ways to share model weights between phones: a LAN server (both phones on the same Wi-Fi as a
laptop; see `Sources/README.md`) and a **GitHub repository used as a shared mailbox**. In Git mode there is no
server at all: each phone reads and writes small JSON files (model weights, sample counts, metrics, never raw
sensor data) in a private repository through the
[GitHub REST API "repository contents" endpoints](https://docs.github.com/en/rest/repos/contents).
Aggregation (FedAvg) runs on whichever phone presses **Aggregate**, or on a laptop with
`tools/aggregate_from_git.py`. Phones never need to be online at the same time.

### 1. Create a private repository

1. Sign in to GitHub and create a new repository
   ([GitHub Docs: Creating a new repository](https://docs.github.com/en/repositories/creating-and-managing-repositories/creating-a-new-repository)).
2. Set visibility to **Private**. The weights are model data; keep them private unless you are fine sharing them
   ([GitHub Docs: Setting repository visibility](https://docs.github.com/en/repositories/managing-your-repositorys-settings-and-features/managing-repository-settings/setting-repository-visibility)).
3. Tick **Add a README file** so the repository has an initial commit and a `main` branch. The app syncs with
   `main` by default (the branch can be changed on the Sync tab).
4. Note the repository's `owner/name`, e.g. `your-user/phone-federation`. This is the value that replaces
   the dummy `YOUR_GITHUB_USER/YOUR_SYNC_REPO`.

The repository can be empty apart from that README. The phones create `federation/` and `results/` on first
use. You can also push the contents of `Sources/` to it if you want the code and the sync files in one place
(that is how we ran it); the app only touches `federation/` and `results/`.

### 2. Create a fine-grained personal access token

1. GitHub → your profile picture → **Settings** → **Developer settings** → **Personal access tokens** →
   **Fine-grained tokens** → **Generate new token**
   ([GitHub Docs: Creating a fine-grained personal access token](https://docs.github.com/en/authentication/keeping-your-account-and-data-secure/managing-your-personal-access-tokens#creating-a-fine-grained-personal-access-token)).
2. **Resource owner:** the account (or organization) that owns the sync repository.
3. **Repository access:** *Only select repositories* → pick the sync repository only.
4. **Repository permissions:** **Contents → Read and write**. (Metadata → Read-only is added automatically.)
   No other permissions are needed
   ([GitHub Docs: Permissions required for fine-grained tokens](https://docs.github.com/en/rest/authentication/permissions-required-for-fine-grained-personal-access-tokens)).
5. Choose an expiration date, generate the token, and copy it. GitHub shows it only once.

Fine-grained tokens can only target repositories owned by the token's account or by an organization it
belongs to. The simplest setup for two people is therefore that the repository owner creates **one** token and
it is entered on both phones. Alternatively, put the repository in a GitHub organization and let each member
create their own token
([GitHub Docs: Managing your personal access tokens](https://docs.github.com/en/authentication/keeping-your-account-and-data-secure/managing-your-personal-access-tokens)).
If a teammate also needs to push from a laptop, invite them as a collaborator
([GitHub Docs: Inviting collaborators to a personal repository](https://docs.github.com/en/account-and-profile/setting-up-and-managing-your-personal-account-on-github/managing-access-to-your-personal-repositories/inviting-collaborators-to-a-personal-repository)).

Never commit the token. The project `.gitignore` already excludes `*.token`, `.env` and `github_token*` files.

### 3. Connect each phone

1. Install and open the app (see `Sources/README.md`).
2. **Home** → claim a slot for this phone (e.g. Canada / Class on one phone, Peru / Class on the other).
3. **Sync** tab → mode **Git** → enter the repository as `owner/name` (a pasted `https://github.com/...` URL is
   also accepted) → branch `main` → paste the token → **Test connection**. A working setup reports
   "Connected to owner/name@main (write access)".
4. Run federated rounds from the Sync tab: **1 Train from global** → **2 Send update** on both phones →
   **Aggregate round now** on one phone → **3 Get new global** on both phones. Repeat for more rounds.

### 4. (Optional) Aggregate from a laptop instead of a phone

```bash
git clone https://github.com/<owner>/<name>.git
cd <name>
# copy Sources/tools and Sources/server into the clone if the sync repo does not already contain them
git pull
python tools/aggregate_from_git.py            # FedAvg for round latest+1, writes global.json + latest.json
python tools/aggregate_from_git.py --commit   # ...and git add/commit/push the result
```

Cloning a private repository needs your normal Git credentials
([GitHub Docs: Cloning a repository](https://docs.github.com/en/repositories/creating-and-cloning-repositories/cloning-a-repository)).

### What appears in the sync repository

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
