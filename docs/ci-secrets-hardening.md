# Protecting the signing key and the Cloudflare token (owner checklist)

**Read this first.** The workflow signs only on `main` and on release tags, and deploys the relay only from `main`. That alone is **not a security boundary**. While a secret is still a *repository* secret, anyone who can push a branch can edit `.github/workflows/build-apk.yml` on that branch so that it reads the secret and sends it somewhere. GitHub runs the workflow file from the pushed branch. The boundary only exists once you finish the steps below in the GitHub and Cloudflare websites. Code cannot do them for you.

**State on 25 December 2026.** Both environments exist. `relay-prod` has a deployment branch policy and no other protection rule. `release` has no protection rules yet. The repository has no rulesets. Still to do, in this order: the reviewer and bypass settings of both environments and the branch and tag policy of `release` (Step 1), the check that each secret is stored in its environment, and no longer in the repository once Step 2 allows its deletion there, and the two rulesets (Step 3). Update this paragraph when a step is done.

Replace `OWNER/REPO` below with `Derek317/Parent-Child-Protection-System`.

## What the workflow does now

| Ref pushed | Relay deploy | APK | Artifacts |
| --- | --- | --- | --- |
| Any other branch | No | Built and tested, **never signed**, no secrets in any step | `ig-guard-unsigned-apk`, kept 7 days |
| `main` | Yes, in environment `relay-prod` | Built without secrets, then signed in environment `release` | the unsigned one and `ig-guard-signed-apk`, kept 7 days |
| Release tag (`6.2`, `6.2.1`, `6.2-beta.N`, `6.2-hotfix.N`) | **Never** | Built without secrets, signed in environment `release`, then published with the unsigned Play bundle and `SHA256SUMS` | as above, plus `ig-guard-release-apk` (3 days), `convoy-play-bundle-unsigned` (7 days) and the GitHub release |

- **Build and signing are separate jobs.** The `build` and `play-bundle` jobs run Gradle and its plugins and never see a secret. The `sign` job sees the signing key and runs only `apksigner` and this repository's own packaging script.
- **Gradle is checked.** Its download must match the SHA-256 written in the workflow, and every library it loads must match `gradle/verification-metadata.xml`. Only the test jobs use a shared Gradle cache.
- **The tag must match the app.** The app's version is set once, as `VER_NAME` at the top of the workflow. A version tag that does not match it stops at the first job. So does a version tag without its release notes (`docs/releases/<version>.md`).
- **The release takes only the files that were checked.** The `sign` and `play-bundle` jobs report the SHA-256 of the APK and of the bundle, and the release job refuses any other file.
- **A new release is complete or it is not public.** If a test, the build, the signing, its approval or the Play bundle fails, nothing is published. A release that already exists (a hotfix, or a second run of the same tag) is updated in place: if that upload breaks off, its files can be a mix of old and new until the job is run again, and its notes say so meanwhile.
- **No version tag checks or deploys the live relay.** The relay is deployed and checked only by a push to `main`; see that run before tagging.
- Other tag names (for example `foo`) are treated like a branch: unsigned, nothing published. The tag patterns are the ones in `scripts/publish-release.sh`.

## Step 1. Set up the two environments

1. In the repository open **Settings → Environments → relay-prod** (or **New environment** with that name).
   - **Deployment branches and tags → Selected branches and tags**: keep the branch `main` and remove the tag pattern `*-hotfix.*` (the bin icon beside it). No tag needs this environment any more.
   - Tick **Required reviewers**, add yourself (and one other trusted person if you have one). Tick **Prevent self-review** only if there are two reviewers: alone, you could no longer approve anything.
   - Untick **Allow administrators to bypass configured protection rules**, then **Save protection rules**.
2. Open **Settings → Environments → release** (or create it).
   - **Selected branches and tags**: branch `main` and tag `[0-9]*.[0-9]*`. GitHub tag patterns are simple globs, so the workflow, not this pattern, enforces the exact format.
   - The same reviewer and bypass settings as above, then **Save protection rules**.
3. Once reviewers are set, **every push to `main` needs two approvals**: one for `relay-prod` (the deploy) and one for `release` (the signing). A release tag needs one (`release`). Approving is the point: nothing signs or deploys unless a person says yes. Open the run under **Actions**, then **Review deployments**, tick the environment, **Approve and deploy**.
4. A rejected approval on a release tag fails the `sign` job, and nothing is published.
5. A release-looking tag on any commit runs the workflow file from that commit. The tag ruleset in Step 3 and the environment reviewer are the only defence; read the workflow at the tagged commit before approving.
6. The workflow no longer uses the environment `ci-unprotected`. If it is listed under **Settings → Environments**, delete it with the bin icon.

## Step 2. Move the secrets into the environments

Do this in order: new token, environments, one test run, and only then the deletions. If the old copies go first, the next deploy or signing fails. The signing secrets need one more thing before their deletion: a tested backup of the key outside GitHub (item 6). GitHub never shows a stored secret again, so a copy there is not a backup.

1. **New Cloudflare token.** In the Cloudflare dashboard open the profile icon → **My Profile → API Tokens → Create Token → Create Custom Token → Get started**. Name it for its use, for example `convoy-relay-deploy`. Permissions: **Account · Workers Scripts · Edit** and **Account · Account Settings · Read**, nothing else. **Account Resources: Include**, your own account only. **Continue to summary → Create Token**, and copy it straight into the next step; Cloudflare shows it once.
2. In GitHub **Settings → Environments → relay-prod → Add environment secret**: `CLOUDFLARE_API_TOKEN` with that new token. Then **Add environment variable**: `CLOUDFLARE_ACCOUNT_ID`. The repository variable `RELAY_BASE_URL` can stay a normal repository variable.
3. In **Settings → Environments → release → Add environment secret** add the four secrets `APK_KEYSTORE_BASE64`, `APK_KEYSTORE_PASSWORD`, `APK_KEY_ALIAS`, `APK_KEY_PASSWORD` (see [signing.md](signing.md); `gh secret set NAME --env release --repo OWNER/REPO` also works).
4. **Test run.** **Actions → Build Convoy APK → Run workflow → branch `main`**, approve both environments, and check that `relay-deploy` and `sign` are green. In the log of `relay-deploy` there must be no "Cloudflare deploy skipped" warning, and the run must have the artifact `ig-guard-signed-apk`.
5. **Delete the Cloudflare names from Settings → Secrets and variables → Actions → Repository secrets** (`CLOUDFLARE_API_TOKEN`, and `CLOUDFLARE_ACCOUNT_ID` if it is there). If you skip this deletion, they stay readable from any branch.
6. **Delete the repository copies of the four `APK_…` secrets only when both of these are done:**
   - **A tested backup of the key exists outside GitHub**: the keystore file with its alias and both passwords, stored encrypted. Tested means that a copy restored from the backup shows the certificate that signed the released app, and that its private key can be used with the backed-up key password. [signing.md](signing.md#check-a-keystore-and-both-passwords) has a `keytool` command for each; the first one alone does not test the key password. A lost key cannot be replaced: phones with the released app could no longer be updated.
   - **A signing run with the environment copies has passed**: all four names are listed under the environment `release`, and the test run of item 4 was made after they were added there.

   Until both are done, keep the repository copies. Until a secret is deleted from the repository secrets, it stays readable from any branch, so do not leave this step open for longer than needed.
7. **Delete the old token.** Cloudflare → **My Profile → API Tokens** → the old token → **⋯ → Delete**. Any branch pusher could have read it while it was a repository secret.
8. Once the repository copies are deleted: if the `release` environment has no secrets when `main` builds, the `sign` job signs nothing and says so in the run summary; on a release tag it fails. Until then the job uses the repository copy of every name that the environment does not have, so a green `sign` job alone does not show that the environment copies work.

## Step 3. Protect `main` and the release tags

1. **Settings → Rules → Rulesets → New branch ruleset**: target `main`; enable **Restrict deletions**, **Block force pushes**, **Require a pull request before merging** (at least 1 approval if there is a second person; otherwise at least require the PR) and **Require status checks** (`relay-test`, `app-test`, `app-test-play`, `build`). List both app test jobs themselves: a skipped `build` counts as passed, so failed app tests could otherwise still merge. Add yourself as the only bypass actor if needed.
2. **New tag ruleset**: target the patterns `[0-9]*.[0-9]*`; enable **Restrict creations**, **Restrict updates** and **Restrict deletions**, with only you as bypass actor. This is what stops other contributors from creating a release or hotfix tag, which would sign and publish once approved.
3. Restrict who has **write** access under **Settings → Collaborators and teams**. Anyone with write access can push branches and edit the workflow on them.
4. Settings → Actions → General: set **Fork pull request workflows** to require approval, and **Workflow permissions** to read-only (the workflow already declares `contents: read` and only the release job gets write).

## Step 4. Delete signed artifacts from non-release branches

Older runs on experimental branches may have uploaded `ig-guard-signed-apk`, kept 90 days, with a version code that can install over a family's production app. List them:

```sh
gh api --paginate "repos/OWNER/REPO/actions/artifacts?name=ig-guard-signed-apk&per_page=100" \
  --jq '.artifacts[] | [.id, (.workflow_run.head_branch // ""), .created_at, .expired] | @tsv'
```

Delete every one whose branch is not `main` and not a version-like tag name. First collect the ids into a file and read the list; nothing is deleted yet:

```sh
gh api --paginate "repos/OWNER/REPO/actions/artifacts?name=ig-guard-signed-apk&per_page=100" \
  --jq '.artifacts[] | select(.expired | not) | select((.workflow_run.head_branch // "") != "main") | select((.workflow_run.head_branch // "") | test("^[0-9]+\\.[0-9]+") | not) | [.id, (.workflow_run.head_branch // ""), .created_at] | @tsv' > to-delete.tsv
cat to-delete.tsv
```

Only when the list contains nothing you want to keep, delete from the file (never while still paginating), then list again and repeat until the file is empty:

```sh
cut -f1 to-delete.tsv | while read -r id; do gh api -X DELETE "repos/OWNER/REPO/actions/artifacts/$id" && echo "deleted $id"; done
```

If any experimental branch build was ever installed on a real family's phone, treat that phone as running an untrusted build and reinstall the verified release APK.

## Step 5. Consider rotating secrets

- **Cloudflare token.** Step 2 replaces it. Do the same again whenever the token may have been seen by someone else.
- **Signing key.** If you have reason to think the keystore secrets were read, a new key means family phones must reinstall (see [signing.md](signing.md)); weigh this before rotating. At minimum review **Settings → Actions** run history for branches you do not recognise.

## Step 6. Rate limiting in front of the relay (owner action)

The relay now stores nothing for unauthenticated requests and limits what each connection and room can write, but every request, including a rejected one, still counts against the Cloudflare Workers Free quotas (requests per day, Durable Object requests). Anyone who knows the public `workers.dev` address can exhaust them, and the relay then stops serving every family until the next 00:00 UTC reset. Code in this repository does not stop that: Cloudflare's per-IP Rate Limiting binding was **not** added, because the current documentation page for the binding does not say it is available on the Workers Free plan, and a deploy that failed because of it would stop production releases.

> **Warning: do not turn off `workers.dev`.** The address `https://parent-child-protection-system.dere2005317.workers.dev` (from `relay/endpoint.json`) is built into every installed APK. Disabling it, or deleting that Worker route, stops every installed app from reaching the relay. A custom domain with a WAF rule protects **only builds that point at the new domain**. Both addresses reach the same Worker and the same rooms, so the two phones of a family can be updated at different times. Keep `workers.dev` on until every phone has the update; as long as it is on, it stays unprotected.

This remaining risk is accepted for 6.2 and must be closed before the app is promoted. The options are on your side of Cloudflare: monitor request counts in the dashboard and react; or attach a custom domain you own to the Worker, add a WAF rate-limiting rule for `/v1/rooms/*` in that domain's dashboard (needs a domain on Cloudflare, not a paid Workers plan), ship an app version using the new domain, and turn `workers.dev` off once every phone has it. Moving to a paid plan removes the daily cut-off, but heavy use then costs money.
