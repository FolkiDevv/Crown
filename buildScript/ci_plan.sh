#!/usr/bin/env bash
# What the "Unit tests and debug build" job of ci.yml has to do for the checked out commit (needs its parent commits).
# Prints build=<value> for $GITHUB_OUTPUT; the reason goes to stderr.
#   full   run the tests and the build
#   cache  this exact tree already passed them in its pull request: only fill the caches of the default branch, which
#          pull requests read (they cannot read each other's)
#   none   nothing to do: the pull request changes nothing the app or its tests read, or the tree is tested and this
#          is not the default branch
# Anything unclear, a failed API call included, is full.
# Environment: GITHUB_EVENT_NAME, GITHUB_REPOSITORY, GITHUB_SHA, GITHUB_REF_NAME, DEFAULT_BRANCH, GH_TOKEN.
set -euo pipefail

plan() {
  echo "$1: $2" >&2
  echo "build=$1"
  exit 0
}

# Files neither the app nor its unit tests read. A new kind of file is built until it is listed here. Not all of
# openspec/ is: TelemetryContractTest reads openapi.yaml there.
is_unbuilt() {
  case "$1" in
    app/* | buildSrc/*) return 1 ;;
    *.md | docs/* | .agents/* | .claude/* | .roo/* | .macroscope/* | .coderabbit.yaml) return 0 ;;
    .github/ISSUE_TEMPLATE/* | .github/images/* | .github/workflows/pr-review.yml) return 0 ;;
    *) return 1 ;;
  esac
}

# The merged pull request of this commit whose head has the same tree and a successful CI run that really built it.
tested_head() {
  local tree head run built
  tree=$(git rev-parse 'HEAD^{tree}')
  for head in $(gh api "repos/$GITHUB_REPOSITORY/commits/$GITHUB_SHA/pulls" \
    --jq ".[] | select(.merged_at != null and .merge_commit_sha == \"$GITHUB_SHA\") | .head.sha"); do
    [ "$(gh api "repos/$GITHUB_REPOSITORY/git/commits/$head" --jq .tree.sha)" = "$tree" ] || continue
    for run in $(gh api "repos/$GITHUB_REPOSITORY/actions/workflows/ci.yml/runs?head_sha=$head&event=pull_request&status=success" \
      --jq '.workflow_runs[].id'); do
      # Job and step names of ci.yml: a run that skipped the build does not count.
      built=$(gh api "repos/$GITHUB_REPOSITORY/actions/runs/$run/jobs" --jq '
        [.jobs[] | select(.name == "Unit tests and debug build") | .steps[]
          | select(.name == "Build" and .conclusion == "success")] | length')
      if [ "$built" = 1 ]; then
        echo "$head (run $run)"
        return 0
      fi
    done
  done
  return 1
}

case "$GITHUB_EVENT_NAME" in
  pull_request)
    # HEAD is the merge of the pull request into its base, the first parent.
    CHANGED=$(git -c core.quotePath=false diff --no-renames --name-only HEAD^1 HEAD)
    [ -n "$CHANGED" ] || plan full "no changed files found"
    while IFS= read -r file; do
      is_unbuilt "$file" || plan full "$file changed"
    done <<< "$CHANGED"
    plan none "no changed file reaches the app or its tests"
    ;;
  push)
    if TESTED=$(tested_head) && [ -n "$TESTED" ]; then
      [ "$GITHUB_REF_NAME" = "$DEFAULT_BRANCH" ] && plan cache "same tree as the tested $TESTED"
      plan none "same tree as the tested $TESTED"
    fi
    plan full "no pull request run tested this tree"
    ;;
  *) plan full "$GITHUB_EVENT_NAME" ;;
esac
