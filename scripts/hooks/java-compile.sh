#!/usr/bin/env bash
# Claude Code PostToolUse hook: after an Edit or Write of a .java file, compiles the module that holds
# it, offline and quietly, and reports the first compiler error (exit 2 shows it to Claude).
# It stays silent when the build cannot run here: no JDK 21, dependencies not yet downloaded, or a
# compile that takes longer than LEDGERLINE_HOOK_COMPILE_SECONDS (default 20).
set -uo pipefail

limit="${LEDGERLINE_HOOK_COMPILE_SECONDS:-20}"
root="${CLAUDE_PROJECT_DIR:-$(git rev-parse --show-toplevel 2>/dev/null || pwd)}"
cd "$root" || exit 0
command -v jq >/dev/null || exit 0

file="$(jq -r '.tool_input.file_path // empty' 2>/dev/null)"
[[ "$file" == *.java ]] || exit 0
relative="${file#"$root"/}"
module="${relative%%/*}"
[[ "$relative" != "$file" && -f "$module/pom.xml" && "$module" != "$relative" ]] || exit 0

goal=compile
[[ "$relative" == */src/test/* ]] && goal=test-compile

# The enforcer refuses any JDK but 21, so a build on another JDK says nothing about this edit.
java="${JAVA_HOME:+$JAVA_HOME/bin/}java"
"$java" -version 2>&1 | grep -qE 'version "21[."]' || exit 0

# -am compiles the modules it depends on too, so a fresh clone does not compile against stale jars.
output="$(perl -e 'alarm shift; exec @ARGV' "$limit" ./mvnw -q -B -o -pl "$module" -am "$goal" 2>&1)"
status=$?
[[ $status -eq 0 ]] && exit 0
error="$(grep -m1 -E '^\[ERROR\] .*\.java:\[[0-9]+,[0-9]+\]' <<<"$output" | sed "s|$root/||")"
[[ -n "$error" ]] || exit 0
echo "Compile failed in $module after editing $relative:" >&2
echo "${error#\[ERROR\] }" >&2
exit 2
