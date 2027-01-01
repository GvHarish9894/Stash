#!/usr/bin/env bash
# Opens the newest exploratory test report of a pull request as a map in the browser: the screens the testers
# reached, their paths, where they tapped and what they found.
#   scripts/testers-dashboard.sh <pull request number> [extra dashboard args, e.g. --port 8800]
# Needs gh (signed in) and Python 3.9 or later. Everything stays on this machine, in build/testers/. Ctrl+C stops it.
set -euo pipefail
cd "$(dirname "$0")/.."

pr="${1:?pull request number required, see the header of this script}"
shift
mkdir -p build/testers

branch="$(gh pr view "$pr" --json headRefName --jq .headRefName)"
read -r report run < <(BRANCH="$branch" gh api 'repos/{owner}/{repo}/actions/artifacts?name=tester-report&per_page=100' --jq \
  '[.artifacts[] | select((.expired | not) and .workflow_run.head_branch == env.BRANCH)][0] // empty | "\(.id) \(.workflow_run.id)"') ||
  { echo "No tester report for pull request $pr. Reports are kept for 7 days." >&2; exit 1; }

# Downloaded once: checks and comments added on the map are saved in this folder.
dir="build/testers/pr-$pr-$report"
if [[ ! -d "$dir" ]]; then
  rm -rf "$dir.part"
  gh run download "$run" --name tester-report --dir "$dir.part"
  mv "$dir.part" "$dir"
fi

# The same version of the tool as in CI.
ref="$(awk '/repository: pierridotite\/mobile-agent-testers/ { getline; print $2; exit }' .github/workflows/ci.yml)"
tool="build/testers/tool-$ref"
if [[ ! -d "$tool" ]]; then
  rm -rf "$tool.part"
  git init -q "$tool.part"
  git -C "$tool.part" fetch -q --depth 1 --filter=blob:none https://github.com/pierridotite/mobile-agent-testers "$ref"
  git -C "$tool.part" checkout -q FETCH_HEAD -- scripts dashboard/app.js dashboard/index.html dashboard/style.css
  mv "$tool.part" "$tool"
fi

exec python3 "$tool/scripts/dashboard.py" "$dir" "$@"
