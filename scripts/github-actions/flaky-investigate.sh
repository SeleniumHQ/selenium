#!/usr/bin/env bash
# Show where and how targets flaked or failed in the scheduled runs, from the
# results.jsonl artifacts that scripts/github-actions/test-health-report.sh aggregates.
#
# Usage:
#   flaky-investigate.sh [--days N] [--os Linux|Windows|macOS] --list
#   flaky-investigate.sh [--days N] [--os Linux|Windows|macOS] [--full] <target-regex>
#
#   --list  every target that flaked or failed, and the same grouped by test with
#           the browser suffix removed
#   --full  print the whole output of each failed attempt, not just the summary

set -euo pipefail

DAYS=21
OS=""
FULL=false
LIST=false
PATTERN=""
while [ $# -gt 0 ]; do
  case "$1" in
    --days) DAYS="$2"; shift 2 ;;
    --os) OS="$2"; shift 2 ;;
    --full) FULL=true; shift ;;
    --list) LIST=true; shift ;;
    *) PATTERN="$1"; shift ;;
  esac
done
if [ "$LIST" = false ] && [ -z "$PATTERN" ]; then
  sed -n '2,12p' "$0" | sed 's/^# \{0,1\}//'
  exit 2
fi

REPO="${GITHUB_REPOSITORY:-SeleniumHQ/selenium}"
CACHE="${FLAKY_CACHE:-${TMPDIR:-/tmp}/flaky-investigate}"
mkdir -p "$CACHE/results" "$CACHE/jobs" "$CACHE/logs"

days_ago() {
  date -u -d "$1 days ago" +%Y-%m-%dT%H:%M:%SZ 2>/dev/null || date -u -v-"$1"d +%Y-%m-%dT%H:%M:%SZ
}
from=$(days_ago "$DAYS")

# Newest first, so stop at the first page outside the window. Pages are fetched
# singly with retries: `--paginate` over the whole list dies intermittently.
list_artifacts() {
  local page=1 rows
  while :; do
    # The last column keeps only trunk runs in this repository, since a fork PR's workflow can upload
    # artifacts with these names. It is applied after paging so a page of excluded rows does not end the list.
    rows=$(for attempt in 1 2 3; do
      gh api "repos/$REPO/actions/artifacts?per_page=100&page=$page" \
        --jq '.artifacts[] | [.id, .created_at, .workflow_run.id, .name,
                              .expired == false and .workflow_run.head_branch == "trunk"
                              and .workflow_run.head_repository_id == .workflow_run.repository_id] | @tsv' && exit 0
      sleep $((attempt * 2))
    done; exit 1) || return 1
    [ -n "$rows" ] || break
    printf '%s\n' "$rows"
    [[ "$(printf '%s\n' "$rows" | tail -1 | cut -f2)" > "$from" ]] || break
    page=$((page + 1))
  done
}

# Same selection as test-health-report.sh: a run's merged file when it has one,
# otherwise the artifacts its jobs uploaded.
list_artifacts \
  | awk -F'\t' -v OFS='\t' '$5 == "true" { print $1, $2, $3, $4 }' \
  | { grep -E $'\t(merged-)?(test-health|flaky)-' || true; } \
  | awk -F'\t' -v from="$from" '
      $2 > from { row[++n] = $0; if ($4 ~ /^merged-(test-health|flaky)-/) merged[$3] = 1 }
      END {
        for (i = 1; i <= n; i++) {
          split(row[i], f, "\t")
          if (f[4] ~ /^merged-(test-health|flaky)-/ || !(f[3] in merged)) print f[1] "\t" f[3]
        }
      }' > "$CACHE/wanted.tsv"

: > "$CACHE/all.jsonl"
while IFS=$'\t' read -r id run; do
  out="$CACHE/results/$id.jsonl"
  if [ ! -f "$out" ]; then
    gh api "repos/$REPO/actions/artifacts/$id/zip" > "$CACHE/artifact.zip" < /dev/null || continue
    # Records written before the run was recorded get it from the artifact.
    unzip -p "$CACHE/artifact.zip" results.jsonl \
      | jq -c --arg run "$run" 'if (.run // "") == "" then . + {run: $run} else . end' > "$out" \
      || { rm -f "$out"; continue; }
  fi
  cat "$out" >> "$CACHE/all.jsonl"
done < "$CACHE/wanted.tsv"

jq -c --arg p "$PATTERN" --arg os "$OS" --arg from "$from" \
  'select(.timestamp >= $from and (.target | test($p)) and ($os == "" or .os == $os))' \
  "$CACHE/all.jsonl" > "$CACHE/matches.jsonl"

echo "## Targets"
echo
echo "| target | os | ran | flaked | failed | last | latest |"
echo "|---|---|---|---|---|---|---|"
jq -rs 'group_by([.target, .os])
  | map({target: .[0].target, os: .[0].os, ran: length,
         flaked: ([.[] | select(.status | endswith("-recovered"))] | length),
         failed: ([.[] | select(.status == "failed")] | length),
         last: ([.[] | select(.status != "passed") | .timestamp] | max),
         latest: (max_by(.timestamp) | .status)})
  | map(select(.flaked + .failed > 0)) | sort_by(-(.flaked + .failed), .target)
  | .[] | "| `\(.target)` | \(.os) | \(.ran) | \(.flaked) | \(.failed) | \(.last[0:10]) | \(.latest) |"' "$CACHE/matches.jsonl"

echo
echo "## Tests, browser suffix removed"
echo
echo "| test | os | variants | flaked | failed | last |"
echo "|---|---|---|---|---|---|"
jq -rs 'map(select(.status != "passed")
      | . + {test: (.target | sub("-(chrome|firefox|edge|safari|ie|remote)(-[a-z]+)*$"; ""))})
  | group_by([.test, .os])
  | map({test: .[0].test, os: .[0].os, variants: (map(.target) | unique | length),
         flaked: ([.[] | select(.status | endswith("-recovered"))] | length),
         failed: ([.[] | select(.status == "failed")] | length),
         last: (map(.timestamp) | max)})
  | sort_by(-(.flaked + .failed), .test)
  | .[] | "| `\(.test)` | \(.os) | \(.variants) | \(.flaked) | \(.failed) | \(.last[0:10]) |"' "$CACHE/matches.jsonl"

[ "$LIST" = true ] && exit 0

fetch_log() {
  local run="$1" job="$2" log="$CACHE/logs/$2.log"
  [ -s "$log" ] && return 0
  # gh prints colour codes as literal ^[ text, and RBE prefixes lines with the time.
  gh run view "$run" --repo "$REPO" --job "$job" --log 2>/dev/null < /dev/null \
    | cut -f3- | perl -pe 's/^\S+Z //; s/(\e|\^\[)\[[0-9;]*m//g; s/^\(\d\d:\d\d:\d\d\) //' > "$log" || true
  [ -s "$log" ]
}

# Records written before the job was recorded do not say which job ran the
# target, so look for the log with bazel's FAIL line, likeliest job names first.
find_job() {
  local run="$1" target="$2" os="$3" lang hint
  [ -f "$CACHE/jobs/$run.tsv" ] || gh api "repos/$REPO/actions/runs/$run/jobs?per_page=100" --paginate \
    --jq '.jobs[] | [.id, .name] | @tsv' > "$CACHE/jobs/$run.tsv" < /dev/null
  case "$target" in
    //py*) lang="Python" ;; //rb*) lang="Ruby" ;; //java/*) lang="Java" ;;
    //dotnet*) lang=".NET" ;; //javascript*) lang="JavaScript" ;; //rust*) lang="Rust" ;;
    *) lang="" ;;
  esac
  case "$os" in Windows) hint="windows" ;; macOS) hint="macos" ;; *) hint="ubuntu" ;; esac
  {
    grep -F "$lang" "$CACHE/jobs/$run.tsv" | grep -i "$hint" || true
    grep -F "$lang" "$CACHE/jobs/$run.tsv" || true
    cat "$CACHE/jobs/$run.tsv"
  } | awk -F'\t' '!seen[$1]++' | while IFS=$'\t' read -r job _; do
    fetch_log "$run" "$job" || continue
    if grep -qF "FAIL: $target " "$CACHE/logs/$job.log"; then
      echo "$job"
      break
    fi
  done
}

echo
echo "## Occurrences"
jq -r 'select(.status != "passed")
       | [.timestamp, .os, .status, .failed, .attempts, .run,
          (if (.job // "") == "" then "-" else .job end), .target] | @tsv' \
  "$CACHE/matches.jsonl" | sort -r | while IFS=$'\t' read -r ts os status failed attempts run job target; do
  echo
  echo "### $target ($os) $ts"
  echo "$status, failed $failed of $attempts attempts"
  if [ "$job" != "-" ]; then
    fetch_log "$run" "$job" < /dev/null || job=""
  else
    job=$(find_job "$run" "$target" "$os" < /dev/null)
  fi
  if [ -z "$job" ]; then
    echo "https://github.com/$REPO/actions/runs/$run (job log not available)"
    continue
  fi
  echo "https://github.com/$REPO/actions/runs/$run/job/$job"
  # A rerun-recovered target's debug rerun passed, so its output is not evidence of the failure
  awk -v start="Test output for $target:" -v first_run="$([ "$status" = rerun-recovered ] && echo 1)" '
    BEGIN { end = sprintf("%80s", ""); gsub(/ /, "=", end) }
    first_run && /^Rerunning tests: / { exit }
    index($0, start) { inside = 1; next }
    inside && $0 == end { inside = 0; print "--"; next }
    inside { print }
  ' "$CACHE/logs/$job.log" > "$CACHE/output.txt"
  echo '```'
  if [ "$FULL" = true ]; then
    cat "$CACHE/output.txt"
  else
    echo "cases:"
    awk -v target="$target" '
      { found = 0 }
      target ~ /^\/\/py/ && /^(FAILED|ERROR) [^ ]+::/ { sub(/^[A-Z]+ /, ""); found = 1 }
      target ~ /^\/\/rb/ && /^rspec \.\// { sub(/^rspec /, ""); found = 1 }
      target ~ /^\/\/java\// && /^[0-9]+\) [^ ]+\(.*\) \(.*\)$/ { sub(/^[0-9]+\) /, ""); found = 1 }
      target ~ /^\/\/dotnet/ && /^failed [^ ]+ \(/ { sub(/^failed /, ""); sub(/ \(.*$/, ""); found = 1 }
      target ~ /^\/\/rust/ && /^test .* \.\.\. FAILED$/ { sub(/^test /, ""); sub(/ \.\.\. FAILED$/, ""); found = 1 }
      target ~ /^\/\/javascript/ && /^    +[0-9]+\) / { sub(/^ +[0-9]+\) /, ""); found = 1 }
      found { print "  " substr($0, 1, 300) }
    ' "$CACHE/output.txt" | sort | uniq -c | sort -rn | head -20
    echo "errors:"
    grep -E '(Error|Exception|Timeout|panicked at|expected: |but was: |Expected: |But was: )' "$CACHE/output.txt" \
      | grep -v -E ' (INFO|DEBUG|WARN|TRACE|FINE|FINER|FINEST)[] ]|^ *Caps: |^\s+at ' \
      | sed -E 's/^[[:space:]]+//' | cut -c1-300 | sort | uniq -c | sort -rn | head -10 || true
  fi
  echo '```'
done
