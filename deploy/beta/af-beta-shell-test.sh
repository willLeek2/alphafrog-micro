#!/usr/bin/env bash
# 覆盖 af-beta-shell 的入口判断。测试只调用脚本里的函数，并替换 af_beta_shell_launch，
# 因此不会执行 /opt/alphafrog-beta/bin/af-beta。
set -euo pipefail

SCRIPT_DIR=$(cd "$(dirname "$0")" && pwd)
# shellcheck source=af-beta-shell
source "$SCRIPT_DIR/af-beta-shell"

PASSED=0
FAILED=0

pass() {
  PASSED=$((PASSED + 1))
  printf '%s\n' "通过: $1"
}

fail() {
  FAILED=$((FAILED + 1))
  printf '%s\n' "失败: $1" >&2
}

EVAL_RC=0
EVAL_ERR=""

run_eval() {
  local err_file
  err_file=$(mktemp)
  set +e
  af_beta_shell_evaluate "$1" 2>"$err_file"
  EVAL_RC=$?
  set -e
  EVAL_ERR=$(cat "$err_file")
  rm -f "$err_file"
}

# 期望转发数组与「从子命令起的原始词」一致。这就是改前的转发内容。
assert_forward_unchanged() {
  local title="$1"
  local raw="$2"
  run_eval "$raw"
  if [[ "$EVAL_RC" -ne 0 ]]; then
    fail "$title（退出码 ${EVAL_RC}，标准错误: ${EVAL_ERR}）"
    return 0
  fi
  af_beta_shell_split_words "$raw"
  local -a expected=()
  if [[ ${#AF_BETA_SHELL_WORDS[@]} -gt 1 ]]; then
    expected=("${AF_BETA_SHELL_WORDS[@]:1}")
  fi
  if [[ ${#expected[@]} -ne ${#AF_BETA_SHELL_FORWARD[@]} ]]; then
    fail "$title（转发词数 ${#AF_BETA_SHELL_FORWARD[@]}，期望 ${#expected[@]}）"
    return 0
  fi
  local i=0
  for i in "${!expected[@]}"; do
    if [[ "${AF_BETA_SHELL_FORWARD[$i]}" != "${expected[$i]}" ]]; then
      fail "$title（第 $((i + 1)) 个词是 ${AF_BETA_SHELL_FORWARD[$i]}，期望 ${expected[$i]}）"
      return 0
    fi
  done
  pass "$title"
}

assert_reject() {
  local title="$1"
  local raw="$2"
  local needle="$3"
  run_eval "$raw"
  if [[ "$EVAL_RC" -ne 111 ]]; then
    fail "$title（退出码 ${EVAL_RC}，期望 111）"
    return 0
  fi
  if [[ ${#AF_BETA_SHELL_FORWARD[@]} -ne 0 ]]; then
    fail "$title（拒绝后仍有转发参数）"
    return 0
  fi
  case "$EVAL_ERR" in
    *"$needle"*) ;;
    *)
      fail "$title（标准错误缺少「${needle}」: ${EVAL_ERR}）"
      return 0
      ;;
  esac
  pass "$title"
}

assert_stderr_lacks() {
  local title="$1"
  local needle="$2"
  case "$EVAL_ERR" in
    *"$needle"*)
      fail "$title（标准错误不该含有「${needle}」: ${EVAL_ERR}）"
      ;;
    *)
      pass "$title"
      ;;
  esac
}

launch_body=$(declare -f af_beta_shell_launch)
case "$launch_body" in
  *"exec /opt/alphafrog-beta/bin/af-beta"*)
    pass "正式启动函数仍指向 /opt/alphafrog-beta/bin/af-beta"
    ;;
  *)
    fail "正式启动函数没有指向 /opt/alphafrog-beta/bin/af-beta"
    ;;
esac

# 测试进程里替换启动函数。后面的 main 用例即使判断通过，也停在记录参数。
LAUNCH_COUNT=0
LAUNCH_LOG=""
af_beta_shell_launch() {
  LAUNCH_COUNT=$((LAUNCH_COUNT + 1))
  LAUNCH_LOG=""
  local arg
  for arg in "${AF_BETA_SHELL_FORWARD[@]}"; do
    LAUNCH_LOG="${LAUNCH_LOG}${arg}"$'\n'
  done
  return 0
}

if af_beta_shell_subcommand_allowed "status" \
  && af_beta_shell_subcommand_allowed "retry" \
  && af_beta_shell_subcommand_allowed "how-to-test" \
  && af_beta_shell_subcommand_allowed "lane" \
  && af_beta_shell_subcommand_allowed "main" \
  && af_beta_shell_subcommand_allowed "configs" \
  && af_beta_shell_subcommand_allowed "file-config" \
  && af_beta_shell_subcommand_allowed "git" \
  && af_beta_shell_subcommand_allowed "records" \
  && af_beta_shell_subcommand_allowed "allowlists" \
  && af_beta_shell_subcommand_allowed "preset" \
  && af_beta_shell_subcommand_allowed "mounts"; then
  pass "白名单 12 个子命令都保留"
else
  fail "白名单子命令有缺失"
fi

if af_beta_shell_subcommand_allowed "--project" || af_beta_shell_subcommand_allowed ""; then
  fail "--project 或空名字被当成了子命令"
else
  pass "--project 和空名字都不是子命令"
fi

if af_beta_shell_project_allowed "alphafrog" \
  && af_beta_shell_project_allowed "datafrog" \
  && af_beta_shell_project_allowed "racing" \
  && ! af_beta_shell_project_allowed "other" \
  && ! af_beta_shell_project_allowed "*"; then
  pass "项目名只接受 alphafrog、datafrog、racing"
else
  fail "项目名判断与允许名单不一致"
fi

for sub in status retry how-to-test lane main configs file-config git records allowlists preset mounts; do
  assert_forward_unchanged "不带项目参数时原样转发: af-beta ${sub}" "af-beta ${sub}"
done

assert_forward_unchanged \
  "不带项目参数时，子命令后面的其他参数保持原样" \
  "af-beta status --name beta-main-001"
assert_forward_unchanged \
  "不带项目参数时，带空格的多参数保持原样" \
  "af-beta git fetch --branch feat/demo"
assert_forward_unchanged \
  "不带项目参数时，竖线按普通词转发，不交给 shell" \
  "af-beta status | cat"

assert_forward_unchanged \
  "转发 --project datafrog" \
  "af-beta status --project datafrog"
assert_forward_unchanged \
  "转发 --project racing" \
  "af-beta lane ls --project racing"
assert_forward_unchanged \
  "转发写在其他参数中间的 --project datafrog" \
  "af-beta git fetch --branch feat/demo --project datafrog"
assert_forward_unchanged \
  "显式 --project alphafrog 也原样转发" \
  "af-beta mounts --project alphafrog"
assert_forward_unchanged \
  "等号形式的 --project=racing 原样转发" \
  "af-beta preset ls --project=racing"
assert_forward_unchanged \
  "等号形式的 --project=datafrog 原样转发" \
  "af-beta records --project=datafrog"

marker=$(mktemp -u "${TMPDIR:-/tmp}/af-beta-shell-injection-XXXX")
injection_raw="af-beta status --note \$(touch ${marker})"
assert_forward_unchanged \
  "命令替换按字面词转发，不在入口执行" \
  "$injection_raw"
if [[ -e "$marker" ]]; then
  fail "入口执行了命令替换，生成了 ${marker}"
  rm -f "$marker"
else
  pass "命令替换没有在入口执行"
fi

assert_reject \
  "--project 占据子命令位置时拒绝" \
  "af-beta --project datafrog status" \
  "子命令不在白名单: --project"
assert_stderr_lacks \
  "--project 占据子命令位置时，原因是命令名不在允许名单，而不是项目参数" \
  "项目参数不合法"

assert_reject \
  "--project racing 占据子命令位置时拒绝" \
  "af-beta --project racing lane ls" \
  "子命令不在白名单: --project"
assert_reject \
  "只有 --project、没有子命令时按白名单拒绝" \
  "af-beta --project" \
  "子命令不在白名单: --project"
assert_reject \
  "等号形式占据子命令位置时按白名单拒绝" \
  "af-beta --project=datafrog status" \
  "子命令不在白名单: --project=datafrog"

assert_reject \
  "缺少项目名时拒绝" \
  "af-beta status --project" \
  "项目参数不合法"
assert_reject \
  "未知项目名拒绝" \
  "af-beta status --project other" \
  "项目参数不合法"
assert_reject \
  "大小写不同的项目名拒绝" \
  "af-beta lane --project Datafrog" \
  "项目参数不合法"
assert_reject \
  "通配符项目名拒绝" \
  "af-beta status --project *" \
  "项目参数不合法"
assert_reject \
  "重复的 --project 拒绝" \
  "af-beta status --project datafrog --project racing" \
  "项目参数不合法"
assert_reject \
  "同一个项目名写两次也拒绝" \
  "af-beta git fetch --project racing --project racing" \
  "项目参数不合法"
assert_reject \
  "两种写法叠在一起算重复" \
  "af-beta records --project=datafrog --project alphafrog" \
  "项目参数不合法"
assert_reject \
  "等号后面没有项目名时拒绝" \
  "af-beta preset --project=" \
  "项目参数不合法"
assert_reject \
  "等号形式的未知项目名拒绝" \
  "af-beta mounts --project=other" \
  "项目参数不合法"

assert_reject \
  "空命令仍拒绝" \
  "" \
  "只允许执行 af-beta 子命令，收到: <空>"
assert_reject \
  "不是 af-beta 的命令仍拒绝" \
  "bash -lc id" \
  "只允许执行 af-beta 子命令"

# main 的通过路径会调用被替换的 launch，参数应与判断函数给出的转发词一致。
# launch 已被替换为普通函数，这里直接调用 main，进程不会换成真正的 af-beta。
before_launch=$LAUNCH_COUNT
main_err=$(mktemp)
set +e
SSH_ORIGINAL_COMMAND="af-beta lane ls --project racing" af_beta_shell_main 2>"$main_err"
main_rc=$?
set -e
if [[ "$main_rc" -eq 0 && "$LAUNCH_COUNT" -eq $((before_launch + 1)) && "$LAUNCH_LOG" == $'lane\nls\n--project\nracing\n' ]]; then
  pass "main 在项目参数合法时把 --project racing 交给启动函数"
else
  fail "main 转发 --project racing 失败（退出码 ${main_rc}，启动次数 ${LAUNCH_COUNT}，参数 ${LAUNCH_LOG}）"
fi
rm -f "$main_err"

# main 的拒绝路径必须 exit 111，并且不能调用启动函数。
reject_flag=$(mktemp -u "${TMPDIR:-/tmp}/af-beta-shell-launch-XXXX")
set +e
(
  af_beta_shell_launch() {
    printf '%s\n' "launched" >"$reject_flag"
  }
  SSH_ORIGINAL_COMMAND="af-beta --project datafrog status" af_beta_shell_main
) >/tmp/af-beta-shell-main-reject-out.$$ 2>/tmp/af-beta-shell-main-reject-err.$$
reject_rc=$?
set -e
reject_err=$(cat /tmp/af-beta-shell-main-reject-err.$$)
rm -f /tmp/af-beta-shell-main-reject-out.$$ /tmp/af-beta-shell-main-reject-err.$$
if [[ "$reject_rc" -eq 111 && ! -e "$reject_flag" && "$reject_err" == *"子命令不在白名单: --project"* ]]; then
  pass "main 在 --project 占据子命令位置时以 111 退出，且不启动 af-beta"
else
  fail "main 拒绝 --project 占据子命令位置失败（退出码 ${reject_rc}，标准错误: ${reject_err}）"
fi

illegal_flag=$(mktemp -u "${TMPDIR:-/tmp}/af-beta-shell-launch-XXXX")
set +e
(
  af_beta_shell_launch() {
    printf '%s\n' "launched" >"$illegal_flag"
  }
  SSH_ORIGINAL_COMMAND="af-beta status --project other" af_beta_shell_main
) >/tmp/af-beta-shell-main-illegal-out.$$ 2>/tmp/af-beta-shell-main-illegal-err.$$
illegal_rc=$?
set -e
illegal_err=$(cat /tmp/af-beta-shell-main-illegal-err.$$)
rm -f /tmp/af-beta-shell-main-illegal-out.$$ /tmp/af-beta-shell-main-illegal-err.$$
if [[ "$illegal_rc" -eq 111 && ! -e "$illegal_flag" && "$illegal_err" == *"项目参数不合法"* ]]; then
  pass "main 在项目名不合法时以 111 退出，且不启动 af-beta"
else
  fail "main 拒绝非法项目名失败（退出码 ${illegal_rc}，标准错误: ${illegal_err}）"
fi

printf '%s\n' "合计: ${PASSED} 通过, ${FAILED} 失败"
if [[ "$FAILED" -ne 0 ]]; then
  exit 1
fi
