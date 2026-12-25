#!/usr/bin/env bash
# Run inside the tag workflow, after the signed APK and the Play bundle were built. Signing keys remain exclusively in the sign job.
# A new release becomes public only with both files and one SHA256SUMS. A release that already exists is updated in place: if that
# upload breaks off, its files can be a mix until the job is run again, and its notes say so meanwhile.
set -euo pipefail
source_tag="${GITHUB_REF_NAME:?}"
release_tag="$source_tag"
hotfix=false
release_flags=(--latest)
release_repo="${GITHUB_REPOSITORY:?}"
release_commit="${GITHUB_SHA:?}"
if [[ "$source_tag" =~ ^([0-9]+\.[0-9]+(\.[0-9]+)?)-hotfix\.[1-9][0-9]*$ ]]; then
  release_tag="${BASH_REMATCH[1]}"
  hotfix=true
  # A hotfix updates an existing release; never change which release is marked latest.
  release_flags=()
elif [[ "$source_tag" =~ ^[0-9]+\.[0-9]+(\.[0-9]+)?-beta\.[1-9][0-9]*$ ]]; then
  release_flags=(--prerelease --latest=false)
elif [[ ! "$release_tag" =~ ^[0-9]+\.[0-9]+(\.[0-9]+)?$ ]]; then
  echo "Not a version tag; no release published."
  exit 0
fi
test "$(git rev-parse HEAD)" = "$release_commit"
test "$(git rev-parse "refs/tags/$source_tag^{commit}")" = "$release_commit"
if [ "$hotfix" = true ]; then
  git merge-base --is-ancestor "refs/tags/$release_tag^{commit}" "$release_commit"
fi
source_notes="docs/releases/$release_tag.md"
test -s "$source_notes"
if [[ "${APK_VERIFIED:-}" != true || "${MODEL_PACKAGED:-}" != true ]]; then
  echo "::error::There is no verified signed APK with the analysis model. Nothing was published."
  exit 1
fi
shopt -s nullglob
apks=(release-artifacts/*.apk)
bundles=(release-artifacts/*.aab)
if [[ "${#apks[@]}" != 1 || ! -s "${apks[0]:-}" || "${#bundles[@]}" != 1 || ! -s "${bundles[0]:-}" ]]; then
  echo "::error::A release needs exactly one signed APK and one Play bundle. Nothing was published."
  exit 1
fi
# Both files must be the ones their own jobs built: those jobs report the checksums, not the download.
for pair in "${APK_SHA256:-}|${apks[0]}" "${BUNDLE_SHA256:-}|${bundles[0]}"; do
  want="${pair%%|*}"
  if [[ ! "$want" =~ ^[0-9a-f]{64}$ || "$(sha256sum < "${pair#*|}" | cut -d' ' -f1)" != "$want" ]]; then
    echo "::error::${pair##*/} is not the file its build job reported. Nothing was published."
    exit 1
  fi
done
release_temp="$(mktemp -d "${RUNNER_TEMP:-/tmp}/ig-guard-release.XXXXXX")"
trap 'rm -rf "$release_temp"' EXIT
apk_name="Convoy-$release_tag.apk"
bundle_name="Convoy-$release_tag-play-unsigned.aab"
mv "${apks[0]}" "$release_temp/$apk_name"
mv "${bundles[0]}" "$release_temp/$bundle_name"
(cd "$release_temp" && sha256sum "$apk_name" "$bundle_name" > SHA256SUMS)
release_assets=("$release_temp/$apk_name" "$release_temp/$bundle_name" "$release_temp/SHA256SUMS")
release_notes="$release_temp/notes.md"
cp "$source_notes" "$release_notes"
if [ "$hotfix" = true ]; then
  printf '\nHotfix source: `%s` (tag `%s`). The original `%s` source tag is unchanged.\n' "$release_commit" "$source_tag" "$release_tag" >> "$release_notes"
fi
run_url="${GITHUB_SERVER_URL:-https://github.com}/$release_repo/actions/runs/${GITHUB_RUN_ID:?}"
{
  printf '\n## Files\n'
  printf -- '- `%s`: the app for both phones. Signed, and verified by the sign job. It includes the analysis model (about 1.1 GB). The source repository does not contain the model file.\n' "$apk_name"
  printf -- '- `%s`: for the developer only. The Google Play edition as an app bundle. It is unsigned and cannot be installed; it must be signed with the upload key before it goes to Google Play.\n' "$bundle_name"
  printf -- '- `SHA256SUMS`: the checksums of both files.\n\nWorkflow: %s\n' "$run_url"
} >> "$release_notes"
existing=false
if gh release view "$release_tag" --repo "$release_repo" >/dev/null 2>&1; then
  existing=true
elif [ "$hotfix" = true ]; then
  echo "::error::The original release must exist before publishing its hotfix."
  exit 1
else
  # A draft is visible to maintainers only. It becomes public below, once every file is in it.
  gh release create "$release_tag" --repo "$release_repo" --verify-tag --draft --title "Convoy $release_tag" --notes-file "$release_notes"
fi
if ! gh release upload "$release_tag" "${release_assets[@]}" --repo "$release_repo" --clobber; then
  if [ "$existing" = true ]; then
    cp "$source_notes" "$release_notes"
    printf '\n## Files\nThe last upload of the files was incomplete. Do not download them until this note is gone.\n\nWorkflow: %s\n' "$run_url" >> "$release_notes"
    gh release edit "$release_tag" --repo "$release_repo" --notes-file "$release_notes"
  fi
  echo "::error::The upload was incomplete. Run this job again; a new release stays an unpublished draft until then."
  exit 1
fi
gh release edit "$release_tag" --repo "$release_repo" --title "Convoy $release_tag" --notes-file "$release_notes" --draft=false "${release_flags[@]}"
