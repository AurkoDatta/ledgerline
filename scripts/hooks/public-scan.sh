#!/usr/bin/env bash
# Blocks a commit or push that would publish private data: absolute home paths, email addresses other
# than the project's noreply identity, private keys and access tokens, co-author trailers, and any
# pattern listed in the gitignored .claude/private-patterns.txt of this checkout and of the main working
# tree, so linked worktrees use the main clone's file (one extended regex per line, matched
# case-insensitively for ASCII letters only: a pattern with non-ASCII letters matches only their exact
# case, because the scan reads bytes). Only added lines and added file names are scanned. Findings
# name the file, line and rule, never the matched text.
#
# As a Claude Code PreToolUse hook it reads the tool call as JSON on stdin and exits 2 to block. That
# hook is best-effort: Claude Code decides from the command text whether it runs, and it scans this
# checkout, so a command that runs git elsewhere (git -C, cd) is not covered. The git pre-push hook in
# scripts/git-hooks/ (git config core.hooksPath scripts/git-hooks) checks every push, from any tool.
# By hand:
#   scripts/hooks/public-scan.sh --staged          the staged diff
#   scripts/hooks/public-scan.sh --range A..B      the commits in a range, with messages and identities
#   scripts/hooks/public-scan.sh --outgoing        commits on local branches that no remote has yet
#   scripts/hooks/public-scan.sh --pre-push        what git's pre-push hook passes on stdin
set -Euo pipefail
# Bytes, not characters: in a UTF-8 locale GNU grep treats a line with an invalid byte as binary and
# reports no match, and awk can stop on it.
export LC_ALL=C

NOREPLY='148306612+AurkoDatta@users.noreply.github.com'
EMAIL_RE='[A-Za-z0-9._%+-]+@[A-Za-z0-9-]+(\.[A-Za-z0-9-]+)*\.[A-Za-z]{2,}'
PRIVATE_FILE='.claude/private-patterns.txt'

fail_closed() { echo "public-scan: $1; blocked because the scan could not finish" >&2; exit 2; }
trap 'fail_closed "error on line $LINENO"' ERR

cd "${CLAUDE_PROJECT_DIR:-$(git rev-parse --show-toplevel 2>/dev/null || pwd)}" || fail_closed "no project directory"
git rev-parse --git-dir >/dev/null 2>&1 || fail_closed "not a git repository"

# The patterns file is gitignored, so a linked worktree (git worktree add) usually has none of its own:
# read the main working tree's file as well, found from the shared git directory. Both apply.
LOCAL_PATTERNS=''
PATTERNS_USED=0
MAIN_PATTERNS=''
[[ ! -f "$PRIVATE_FILE" ]] || LOCAL_PATTERNS="$PRIVATE_FILE"
common_dir="$(cd "$(git rev-parse --git-common-dir)" && pwd -P)" || fail_closed "no git common directory"
if [[ "${common_dir##*/}" == .git ]]; then
    main_tree="${common_dir%/.git}"
    if [[ "$main_tree" != "$(pwd -P)" && -f "$main_tree/$PRIVATE_FILE" ]]; then
        MAIN_PATTERNS="$main_tree/$PRIVATE_FILE"
    fi
fi
findings="$(mktemp)"
records="$(mktemp)"
texts="$(mktemp)"
hits="$(mktemp)"
trap 'rm -f "$findings" "$records" "$texts" "$hits"' EXIT

# Records are "where<TAB>line<TAB>text", one per added line, plus one per file name a diff adds (new,
# renamed, copied or changed, never deleted, so a leaked file can be removed). A "+++" line is a file
# header only between "diff --git" and the first hunk, so an added line that starts with "++" is
# still scanned.
record_diff() {
    awk '
        function add_name(n) { if (!named) printf "a changed file name\t0\t%s\n", n; named = 1 }
        /^diff --git / { header = 1; named = 0; name = $0; sub(/^diff --git a\/.* b\//, "", name); next }
        header && /^new file mode / { add_name(name); next }
        header && /^(rename|copy) to / { add_name(substr($0, index($0, " to ") + 4)); next }
        header && /^\+\+\+ / { file = substr($0, 5); sub(/^b\//, "", file); sub(/\t$/, "", file); if (file != "/dev/null") add_name(file); next }
        /^@@ / { header = 0; split($3, a, ","); line = substr(a[1], 2) + 0; next }
        !header && /^\+/ { printf "%s\t%d\t%s\n", file, line, substr($0, 2); line++ }
    ' >>"$records"
}

record_lines() { awk -v where="$1" '{ printf "%s\t%d\t%s\n", where, NR, $0 }' >>"$records"; }

# Reads record numbers on stdin and appends "where:line: rule" for each.
report() {
    awk -F'\t' -v rule="$1" 'NR == FNR { want[$1] = 1; next } FNR in want { printf "%s:%s: %s\n", $1, $2, rule }' \
        - "$records" >>"$findings"
}

# Runs grep over the record texts into $hits. Exit 1 is "no match"; anything else (a bad regex) fails closed.
grep_texts() {
    local status=0
    grep -a "$@" "$texts" >"$hits" || status=$?
    ((status <= 1)) || fail_closed "$GREP_WHAT is not a valid extended regular expression"
}

rule() {
    local name="$1" regex="$2"
    shift 2
    GREP_WHAT="the $name rule" grep_texts -nE "$@" -e "$regex"
    cut -d: -f1 "$hits" | report "$name"
}

scan_records() {
    cut -f3- "$records" >"$texts"
    rule "absolute home path" '/(Users|home)/[A-Za-z0-9._-]'
    # git@host is how SSH remotes are named, not a person's address.
    GREP_WHAT="the email rule" grep_texts -noE -e "$EMAIL_RE"
    awk -F: -v ok="$NOREPLY" '$2 != ok && $2 !~ /^git@/ { print $1 }' "$hits" |
        report "email address other than the noreply identity"
    rule "private key" '-----BEGIN [A-Z ]*PRIVATE KEY'
    rule "GitHub token" 'gh[pousr]_[A-Za-z0-9]{36}|github_pat_[A-Za-z0-9_]{22,}'
    rule "AWS access key" 'AKIA[0-9A-Z]{16}'
    rule "Slack token" 'xox[abprs]-[A-Za-z0-9-]{10,}'
    rule "API secret key" 'sk-(ant-|proj-)?[A-Za-z0-9_-]{32,}'
    rule "Google API key" 'AIza[0-9A-Za-z_-]{35}'
    rule "co-author trailer" 'co-authored-by[:]' -i
    [[ -z "$LOCAL_PATTERNS" ]] || scan_patterns "$LOCAL_PATTERNS" "$PRIVATE_FILE"
    [[ -z "$MAIN_PATTERNS" ]] || scan_patterns "$MAIN_PATTERNS" "the main working tree's $PRIVATE_FILE"
}

scan_patterns() {
    local file="$1" label="$2" pattern n=0
    while IFS= read -r pattern || [[ -n "$pattern" ]]; do
        n=$((n + 1))
        pattern="${pattern%$'\r'}"
        [[ -z "$pattern" || "$pattern" == \#* ]] && continue
        PATTERNS_USED=$((PATTERNS_USED + 1))
        GREP_WHAT="line $n of $label" grep_texts -niE -e "$pattern"
        cut -d: -f1 "$hits" | report "a pattern from $label"
    done <"$file"
}

scan_staged() { git -c core.quotePath=false diff --cached --no-color --no-ext-diff -U0 | record_diff; }

# Tracked changes not yet staged: what `git commit -a` or `git commit <path>` would add.
scan_tracked() { git -c core.quotePath=false diff HEAD --no-color --no-ext-diff -U0 | record_diff; }

# Untracked files, which `git add ... && git commit` would add.
scan_untracked() {
    local f
    while IFS= read -r -d '' f; do
        [[ -f "$f" ]] && grep -Iq . -- "$f" && record_lines "$f" <"$f"
    done < <(git ls-files -z --others --exclude-standard)
    return 0
}

scan_commits() {
    local sha author committer
    # first-parent diffs show what a merge commit adds, including a conflict resolution.
    git -c core.quotePath=false log --no-color --no-ext-diff -U0 --format='' -p --diff-merges=first-parent "$@" | record_diff
    for sha in $(git rev-list "$@"); do
        git log -1 --format=%B "$sha" | record_lines "commit ${sha:0:12} message"
        read -r author committer < <(git log -1 --format='%ae %ce' "$sha")
        [[ "$author" == "$NOREPLY" ]] || echo "commit ${sha:0:12}: author email is not the noreply identity" >>"$findings"
        [[ "$committer" == "$NOREPLY" ]] || echo "commit ${sha:0:12}: committer email is not the noreply identity" >>"$findings"
    done
}

# The email a commit will carry: a -c user.email=... in the command, else the git config.
check_commit_identity() {
    local email
    email="$(sed -n "s/.*user\.email=[\"']\{0,1\}\([^\"' ]*\).*/\1/p" <<<"$1")"
    [[ -n "$email" ]] || email="$(git config user.email || true)"
    [[ "$email" == "$NOREPLY" ]] || echo "commit identity: user.email is not the noreply identity" >>"$findings"
}

# True when the command mentions git and the word given. Deliberately loose: quoted options, a path to
# git or bash -c "..." must not hide a commit or push, and a needless scan costs little.
runs_git() {
    grep -qE "(^|[^[:alnum:]_.-])git([^[:alnum:]_.-]|\$)" <<<"$2" &&
        grep -qE "(^|[^[:alnum:]_.-])$1([^[:alnum:]_.-]|\$)" <<<"$2"
}

# A message file given with -F or --file, read relative to the project directory.
record_message_file() {
    local f
    f="$(sed -nE "s/.*(-F|--file)[[:space:]=]+[\"']?([^\"' ]+).*/\2/p" <<<"$1")"
    [[ -n "$f" && -f "$f" ]] && record_lines "commit message file $f" <"$f"
    return 0
}

case "${1:-hook}" in
    --staged) scan_staged ;;
    --range) [[ -n "${2:-}" ]] || fail_closed "--range needs A..B"; scan_commits "$2" ;;
    --outgoing) scan_commits --branches --not --remotes ;;
    --pre-push)
        # Each stdin line is "<local ref> <local sha> <remote ref> <remote sha>".
        zero='^0+$'
        while read -r _ local_sha _ remote_sha; do
            [[ "$local_sha" =~ $zero ]] && continue
            if [[ "$(git cat-file -t "$local_sha")" == tag ]]; then
                git cat-file tag "$local_sha" | record_lines "tag ${local_sha:0:12}"
            fi
            if [[ "$remote_sha" =~ $zero ]]; then
                scan_commits "$local_sha" --not --remotes
            else
                scan_commits "$remote_sha..$local_sha"
            fi
        done
        ;;
    hook)
        command -v jq >/dev/null || fail_closed "jq is not installed"
        cmd="$(jq -r '.tool_input.command // empty')" || fail_closed "could not read the tool call"
        is_commit=false
        is_push=false
        runs_git commit "$cmd" && is_commit=true
        runs_git push "$cmd" && is_push=true
        $is_commit || $is_push || exit 0
        tr '\n' ' ' <<<"$cmd" | record_lines "the git command"
        if $is_commit; then
            scan_staged
            scan_tracked
            if runs_git add "$cmd"; then scan_untracked; fi
            check_commit_identity "$cmd"
            record_message_file "$cmd"
        fi
        # HEAD covers a push from a detached HEAD; a push of another named commit is left to pre-push.
        if $is_push; then scan_commits HEAD --branches --not --remotes; fi
        ;;
    *) echo "usage: scripts/hooks/public-scan.sh [--staged | --range A..B | --outgoing | --pre-push]" >&2; exit 2 ;;
esac

scan_records
# The Claude hook exits 0 on a pass, and Claude Code does not show Claude that stderr: this line is for
# pre-push and by-hand runs.
if ((PATTERNS_USED == 0)); then
    echo "public-scan: warning: no pattern in $PRIVATE_FILE (missing, empty or only comments, in this checkout and the main working tree), so private patterns were not checked" >&2
fi
if [[ -s "$findings" ]]; then
    {
        echo "public-scan blocked this: it would publish private data."
        sort -u "$findings" | head -20
        echo "Take the data out of the change; do not weaken the rule."
    } >&2
    exit 2
fi
exit 0
