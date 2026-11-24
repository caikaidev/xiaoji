# AI Dev Hub spike: downloadable APK with build provenance

The `Build and Sign Android Prod` workflow (`.github/workflows/android-prod.yml`)
now publishes, for every run:

| Artifact | Form | Contents |
| --- | --- | --- |
| `xiaoji-v{version}-{time}-prod-{sha7}-run{run_id}-attempt{n}.apk` | raw file (`archive: false`), 3 days | The Prod APK, byte-for-byte as Gradle produced it |
| `xiaoji-v{version}-{time}-prod-aab` | ZIP (unchanged) | The Prod AAB |
| `build-info-{sha7}-run{run_id}-attempt{n}` | ZIP, 3 days | `build-info.json` |

`{sha7}` is the first 7 characters of the commit that was actually checked out
(`git rev-parse HEAD`). On `pull_request` runs that is GitHub's merge commit, not the PR head.

Staging and provenance are done by `.github/scripts/apk_provenance.py`, which fails the job if
the APK output directory holds zero or more than one `*.apk`.

## 1. Find and download the APK

1. Open the PR's **Checks** tab (or **Actions** → the run).
2. The run's **Summary** page shows the *APK 构建溯源* table with the APK filename, SHA-256,
   artifact ID and a link to the artifact.
3. Under **Artifacts**, download the `.apk` entry. Because it is uploaded with `archive: false`,
   the browser saves the `.apk` itself, not a ZIP. Downloading requires being signed in to GitHub
   with access to the repository.

With the GitHub CLI:

```sh
gh run download <run_id> -R caikaidev/xiaoji -n '<apk filename>'          # APK
gh run download <run_id> -R caikaidev/xiaoji -n 'build-info-<sha7>-run<run_id>-attempt<n>'
```

Older `gh` versions may expect every artifact to be a ZIP; if the APK download fails there, use
the web UI or `gh api repos/caikaidev/xiaoji/actions/artifacts/<apk_artifact_id>/zip`
(follows a redirect to the raw file).

## 2. Compare the APK SHA-256 with build-info.json

```sh
sha256sum xiaoji-*.apk                     # macOS: shasum -a 256 xiaoji-*.apk
jq -r '.apk_sha256, .apk_filename, .apk_size_bytes' build-info.json
```

The hash must equal `apk_sha256`, and the filename and byte size must match. `apk_sha256` is the
hash of the APK bytes, not of any artifact ZIP, so it is directly comparable with the downloaded file.
`apk_artifact_id` must equal the artifact ID shown in the Summary / artifact URL.

## 3. PR head versus checkout SHA

```sh
jq '{event_name, pr_number, pr_head_sha, pr_base_sha, checkout_sha, github_sha}' build-info.json
```

- `pr_head_sha` / `pr_base_sha` / `pr_number` come from the event payload of this run (the PR as it
  was when the run was triggered), and are `null` for `push`, tag and `workflow_dispatch` runs.
- `checkout_sha` is what was actually built. For `pull_request` runs it is the merge of
  `pr_head_sha` into the base branch, so it normally differs from `pr_head_sha`; the Summary says
  so explicitly. To confirm the merge commit's parents:
  `git fetch origin <checkout_sha> && git log -1 --format=%P <checkout_sha>` should list the base
  and `pr_head_sha`.
- For `push` runs, `checkout_sha` equals `github_sha` (the pushed commit).

## 4. Repeat after another PR commit

1. Push a new commit to the PR branch, then manually run `Build and Sign Android Prod` on that branch. Merging the PR into `main` triggers the next automatic build.
2. Open the new run. Its APK filename carries a new `{sha7}` and `run_id`; re-running the same
   run instead keeps `run_id` and increments `attempt`.
3. For the manual run, check that `checkout_sha` equals the branch commit you selected and that
   the hash of the downloaded APK matches the new `build-info.json`.

## 5. Still requires manual verification

Upload success does not prove the following. Each stays unverified until someone does it:

- The real Android build on Actions produces exactly one Prod APK and the staged artifact
  appears as a raw `.apk` (first observed on this PR's own run).
- Downloading the APK on a phone (browser signed in to GitHub, or another path) and installing it.
- Verify the Prod signing certificate with `apksigner verify --print-certs <apk>` and compare
  its SHA-256 fingerprint with the expected release certificate.
- The future AI Dev Hub / Worker download path, which needs its own authenticated download via the
  GitHub artifacts API. `apk_artifact_url` only works for signed-in GitHub users; no temporary signed
  URL is stored in `build-info.json`.
