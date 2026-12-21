#!/usr/bin/env bash
# Example hook for a file-based blog. Copy to the blog repository and adapt.
# Optional environment variables:
#   BLOG_TEST_COMMAND, BLOG_BUILD_COMMAND, BLOG_DEPLOY_COMMAND, BLOG_VERIFY_COMMAND
set -Eeuo pipefail

remote="${PLATFORM_GIT_REMOTE_NAME:-origin}"
branch="${PLATFORM_GIT_BRANCH:-main}"
mode="${1:-publish}"

run_optional() {
  local label="$1"
  local command="$2"
  if [[ -n "$command" ]]; then
    printf '\n== %s ==\n' "$label"
    bash -lc "$command"
  fi
}

case "$mode" in
  --verify)
    if [[ -n "${BLOG_VERIFY_COMMAND:-}" ]]; then
      run_optional "Verify live site" "$BLOG_VERIFY_COMMAND"
    elif [[ -n "${PLATFORM_SITE_URL:-}" ]]; then
      curl --fail --silent --show-error --location "${PLATFORM_SITE_URL%/}/" >/dev/null
      echo "Site responded successfully: ${PLATFORM_SITE_URL}"
    else
      echo "Set BLOG_VERIFY_COMMAND or PLATFORM_SITE_URL to configure verification." >&2
      exit 2
    fi
    exit 0
    ;;
  --dry-run)
    run_optional "Tests" "${BLOG_TEST_COMMAND:-}"
    run_optional "Build" "${BLOG_BUILD_COMMAND:-}"
    echo "Dry run complete; no Git push was made."
    exit 0
    ;;
  --fast)
    run_optional "Tests" "${BLOG_TEST_COMMAND:-}"
    ;;
  publish)
    run_optional "Tests" "${BLOG_TEST_COMMAND:-}"
    run_optional "Build" "${BLOG_BUILD_COMMAND:-}"
    ;;
  *)
    echo "Usage: $0 [--fast|--dry-run|--verify]" >&2
    exit 2
    ;;
esac

git add --all
if ! git diff --cached --quiet; then
  git commit -m "Publish blog updates"
fi
git push "$remote" "HEAD:$branch"
run_optional "Hosting deployment" "${BLOG_DEPLOY_COMMAND:-}"
echo "Pushed to $remote/$branch."
