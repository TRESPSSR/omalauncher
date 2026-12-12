#!/bin/bash
set -u
inbox=${OMALAUNCHER_AGENT_INBOX:-/run/user/0/agent-status}
if [ ! -d "$inbox" ]; then
  [ "${1:-}" = agy ] && printf '{}\n'
  exit 0
fi
[ $# -ge 1 ] || exit 2
token=$(head -c 16 /dev/urandom 2>/dev/null | od -An -tx1 2>/dev/null | tr -d ' \n' || true)
id="${EPOCHREALTIME/[.,]/}-$$-${token:-$RANDOM$RANDOM}"
id=${id:0:64}

if [ "$1" = answer ]; then
  echo "omalauncher-agent-status: answers are only accepted from Android notifications" >&2
  exit 2
fi

agent=$1
if [ $# -ge 2 ]; then
  payload=${!#}
else
  IFS= read -r -d '' payload || true
fi

pids=$$
p=$PPID
for ((i = 0; i < 32 && p > 1; i++)); do
  pids+=" $p"
  { read -r stat <"/proc/$p/stat"; } 2>/dev/null || break
  stat=${stat##*) }
  read -r _ p _ <<<"$stat"
done

wait=-
[[ $payload =~ \"hook_event_name\"[[:space:]]*:[[:space:]]*\"PermissionRequest\" ]] && wait=wait

replies=${OMALAUNCHER_AGENT_REPLIES:-${inbox}-replies}
ans="$replies/$id.ans"

printf 'report\n%s\n%s\n%s\n%s' "$agent" "$pids" "$wait" "$payload" >"$inbox/$id.req"
chmod 644 "$inbox/$id.req" 2>/dev/null || true
if [ $wait != wait ]; then
  [ "$agent" = agy ] && printf '{}\n'
  exit 0
fi

enable -f /usr/lib/bash/sleep sleep 2>/dev/null || true
answer=
waited=0
while [ $waited -lt 1500 ]; do
  if [ -r "$ans" ]; then
    IFS= read -r answer <"$ans" 2>/dev/null || answer=
    break
  fi
  sleep 0.2
  waited=$((waited + 1))
done
case $answer in
  allow)
    printf '{"hookSpecificOutput":{"hookEventName":"PermissionRequest","decision":{"behavior":"allow"}}}\n'
    ;;
  deny)
    printf '{"hookSpecificOutput":{"hookEventName":"PermissionRequest","decision":{"behavior":"deny","message":"The user denied this from their phone."}}}\n'
    ;;
esac
exit 0
