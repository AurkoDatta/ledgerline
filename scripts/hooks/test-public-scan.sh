#!/usr/bin/env bash
# Checks scripts/hooks/public-scan.sh against throwaway repositories: each case must block or pass.
#   scripts/hooks/test-public-scan.sh
# Needs git and jq. The leaks it plants are built at run time, so this file passes the scan itself.
set -uo pipefail

scan="$(cd "$(dirname "$0")" && pwd)/public-scan.sh"
noreply='148306612+AurkoDatta@users.noreply.github.com'
home_path="$(printf '/%s/someone/notes.txt' Users)"
key_line="$(printf -- '-----BEGIN %s PRIVATE KEY-----' RSA)"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
failures=0

check() {
    local name="$1" want="$2" got="$3"
    if [[ "$got" == "$want" ]]; then echo "ok   $name"; else echo "FAIL $name: exit $got, want $want"; failures=$((failures + 1)); fi
}

# A fresh repository with one clean commit, a bare remote holding it, and the pre-push hook installed.
fresh() {
    repo="$work/$1"
    git init -q -b main "$repo"
    git init -q --bare "$repo.remote"
    cd "$repo" || exit 1
    git config user.name 'Test'
    git config user.email "$noreply"
    mkdir -p .claude hooks
    printf '#!/usr/bin/env bash\nexec "%s" --pre-push\n' "$scan" >hooks/pre-push
    chmod +x hooks/pre-push
    echo base >base.txt
    git add base.txt
    git commit -qm 'chore: base'
    git remote add origin "$repo.remote"
    git push -q origin main
    git config core.hooksPath hooks
}

hook() {
    jq -n --arg c "$1" '{tool_name: "Bash", tool_input: {command: $c}}' |
        CLAUDE_PROJECT_DIR="$repo" "$scan" >/dev/null 2>"$work/stderr"
    echo $?
}

push() { git push -q origin "$@" >/dev/null 2>&1; echo $?; }

fresh basic
printf '%s\n%s\n' "$home_path" "$key_line" >leak.txt
git add leak.txt
check "staged home path and private key block a commit" 2 "$(hook 'git commit -m "test: x"')"
git rm -q --cached leak.txt
check "untracked leak blocks git add && git commit" 2 "$(hook 'git add leak.txt && git commit -m "test: x"')"
rm leak.txt
echo clean >clean.txt
git add clean.txt
check "clean staged commit passes" 0 "$(hook 'git commit -m "test: clean"')"
git commit -qm 'test: clean'
check "an SSH remote is not an email address" 0 "$(hook 'git push git@github.com:owner/repo.git main')"
echo "$home_path" >>base.txt
check "git commit <path> with an unstaged tracked leak blocks" 2 "$(hook 'git commit -m "test: x" base.txt')"
git checkout -q -- base.txt
printf '++ %s\n' "$home_path" >plus.txt
git add plus.txt
check "an added line starting with ++ is scanned" 2 "$(hook 'git commit -m "test: x"')"
git rm -q --cached plus.txt
rm plus.txt
printf 'caf\xe9 %s\n' "$home_path" >latin1.txt
git add latin1.txt
check "a line with a non-UTF-8 byte is still scanned" 2 "$(LC_ALL=C.UTF-8 hook 'git commit -m "test: x"')"
check "and the scan prints no awk or grep error" 0 "$(grep -cvE '^(public-scan blocked|public-scan: warning: no pattern in |latin1.txt:1: absolute home path|Take the data)' "$work/stderr")"
git rm -q --cached latin1.txt
rm latin1.txt

fresh patterns
echo 'acme (corp' >.claude/private-patterns.txt
echo 'built for ACME Corp' >clean.txt
git add clean.txt
check "an invalid private pattern fails closed" 2 "$(hook 'git commit -m "test: x"')"
grep -q 'line 1 of .claude/private-patterns.txt is not a valid' "$work/stderr"
check "the invalid pattern is named by line" 0 "$?"
printf 'acme corp\r\n' >.claude/private-patterns.txt
check "a CRLF private pattern still matches" 2 "$(hook 'git commit -m "test: x"')"
git rm -q --cached clean.txt
printf 'acme[- ]corp\n' >.claude/private-patterns.txt
touch acme-corp-notes.txt
git add acme-corp-notes.txt
check "a private pattern in a file name blocks" 2 "$(hook 'git commit -m "test: x"')"
git -c core.hooksPath=/dev/null commit -qm 'test: bad name'
git rm -q acme-corp-notes.txt
check "deleting a file whose name matches a private pattern passes" 0 "$(hook 'git commit -m "test: x"')"
git commit -qm 'test: remove bad name'
git mv base.txt acme-corp-base.txt
check "renaming to a matching name blocks" 2 "$(hook 'git commit -m "test: x"')"
git mv acme-corp-base.txt base.txt
echo clean >'secret notes.txt'
git add 'secret notes.txt'
git commit -qm 'test: a name with a space'
printf '^secret notes\\.txt$\n' >.claude/private-patterns.txt
echo "$home_path" >>'secret notes.txt'
git add 'secret notes.txt'
hook 'git commit -m "test: x"' >/dev/null
grep -q '^secret notes.txt:2: absolute home path$' "$work/stderr"
check "a finding in a file whose name has a space keeps its line number" 0 "$?"
grep -q '^a changed file name:0: a pattern from' "$work/stderr"
check "an anchored pattern matches a changed file name with a space" 0 "$?"
git reset -q --hard
accented="$(printf 'jos\303\251')"
echo "$accented" >.claude/private-patterns.txt
touch "$accented-notes.txt"
git add "$accented-notes.txt"
check "a non-ASCII pattern matches a non-ASCII file name" 2 "$(hook 'git commit -m "test: x"')"
git rm -q --cached "$accented-notes.txt"
rm "$accented-notes.txt"
printf 'acme[- ]corp\n' >.claude/private-patterns.txt

fresh nopatterns
echo clean >clean.txt
git add clean.txt
check "with no patterns file anywhere a clean commit still passes" 0 "$(hook 'git commit -m "test: clean"')"
grep -q '^public-scan: warning: no pattern in .claude/private-patterns.txt .*so private patterns were not checked$' "$work/stderr"
check "and the scan warns that private patterns were not checked" 0 "$?"
printf '# only a comment\r\n\r\n\n' >.claude/private-patterns.txt
CLAUDE_PROJECT_DIR='' "$scan" --staged >/dev/null 2>"$work/stderr"
check "a patterns file with only comments and blank lines also warns" 1 "$(grep -c '^public-scan: warning: no pattern in' "$work/stderr")"

fresh worktree
printf 'acme[- ]corp\n' >.claude/private-patterns.txt
git worktree add -q -b wt "$work/worktree-linked"
repo="$work/worktree-linked"
cd "$repo" || exit 1
echo 'built for ACME Corp' >clean.txt
git add clean.txt
check "a linked worktree applies the main working tree's patterns" 2 "$(hook 'git commit -m "test: x"')"
grep -q "a pattern from the main working tree's .claude/private-patterns.txt" "$work/stderr"
check "and names where the pattern came from" 0 "$?"
check "and does not warn" 0 "$(grep -c 'public-scan: warning' "$work/stderr")"
check "--staged run by hand in a linked worktree applies them too" 2 "$(CLAUDE_PROJECT_DIR='' "$scan" --staged >/dev/null 2>&1; echo $?)"
git rm -q --cached clean.txt
mkdir -p .claude
printf 'globex\n' >.claude/private-patterns.txt
echo 'built for Globex' >own.txt
git add own.txt
check "the worktree's own patterns file applies as well" 2 "$(hook 'git commit -m "test: x"')"
git rm -q --cached own.txt
git add clean.txt
check "and the main tree's patterns still apply beside it" 2 "$(hook 'git commit -m "test: x"')"
git -c core.hooksPath=/dev/null commit -qm 'test: main tree pattern'
git config core.hooksPath "$work/worktree/hooks"
check "pre-push from a linked worktree applies the main tree's patterns" 1 "$(push wt)"

fresh merge
git checkout -q -b side
echo side >base.txt
git commit -qam 'test: side'
git checkout -q main
echo main >base.txt
git commit -qam 'test: main'
git merge -q side >/dev/null 2>&1
echo "$home_path" >base.txt
git add base.txt
git commit -qm 'merge: side'
check "pre-push blocks a leak added in a conflict resolution" 1 "$(push main)"

fresh tag
git tag -a v1 -m "see $home_path"
check "pre-push blocks a leak in an annotated tag message" 1 "$(push v1)"

fresh detached
git checkout -q --detach
echo "$home_path" >detached.txt
git add detached.txt
git commit -qm 'test: detached'
check "the Claude hook scans a push from a detached HEAD" 2 "$(hook 'git push origin HEAD:refs/heads/x')"
check "pre-push blocks the same push" 1 "$(push HEAD:refs/heads/x)"

if ((failures > 0)); then
    echo "$failures check(s) failed"
    exit 1
fi
echo "all checks passed"
