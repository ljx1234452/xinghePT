#!/usr/bin/env bash
set +x
set -euo pipefail
export LC_ALL=C
umask 077

fail() { printf 'build-release: %s\n' "$*" >&2; exit 1; }
sha256() {
  if command -v shasum >/dev/null 2>&1; then shasum -a 256 < "$1"
  else sha256sum < "$1"; fi | awk '{print $1}'
}

repo=$(git -C "$(dirname "$0")" rev-parse --show-toplevel)
ref=HEAD
port=18818
output="$repo/mall/target"
skip=false
jar=commerceai-0.1.0-SNAPSHOT.jar

while [ "$#" -gt 0 ]; do
  case $1 in
    --commit|--smoke-port|--output-dir)
      [ "$#" -ge 2 ] && [ -n "$2" ] || fail "missing value for $1"
      case $1 in
        --commit) ref=$2 ;;
        --smoke-port) port=$2 ;;
        --output-dir) output=$2 ;;
      esac
      shift 2 ;;
    --skip-backend-tests) skip=true; shift ;;
    --help) printf '%s\n' 'Usage: build-release.sh [--commit ref] [--skip-backend-tests] [--smoke-port port] [--output-dir dir]'; exit 0 ;;
    *) fail "unknown option" ;;
  esac
done
[[ $port =~ ^[1-9][0-9]{3,4}$ ]] && [ "$port" -ge 1024 ] && [ "$port" -le 65535 ] || fail "smoke port must be 1024–65535"
case $output in /*) ;; *) output="$PWD/$output" ;; esac

scratch=
output_lock=
jar_tmp=
proof_tmp=
creating=
cleanup() {
  local code=$? receipt id
  trap - EXIT
  trap '' INT TERM
  if [ -n "$creating" ]; then wait "$creating" 2>/dev/null || :; fi
  if [ -n "$scratch" ]; then
    for receipt in app mysql maven node; do
      if [ -s "$scratch/$receipt.cid" ]; then
        id=$(cat "$scratch/$receipt.cid")
        if [[ $id =~ ^[a-f0-9]{64}$ ]]; then
          docker rm -fv "$id" >/dev/null 2>&1 || code=1
        fi
      fi
    done
    if [ -s "$scratch/network.id" ]; then
      id=$(cat "$scratch/network.id")
      if [[ $id =~ ^[a-f0-9]{64}$ ]]; then
        docker network rm "$id" >/dev/null 2>&1 || code=1
      fi
    fi
    rm -rf "$scratch"
  fi
  if [ -n "$jar_tmp" ]; then rm -f "$jar_tmp"; fi
  if [ -n "$proof_tmp" ]; then rm -f "$proof_tmp"; fi
  if [ "$code" -ne 0 ] && [ -n "$output_lock" ]; then rm -f "$output/release-smoke.env"; fi
  if [ -n "$output_lock" ]; then rmdir "$output_lock" || code=1; fi
  exit "$code"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

mkdir -p "$output"
mkdir "$output/.release-build.lock" 2>/dev/null || fail "another build owns the output directory"
output_lock="$output/.release-build.lock"
[ ! -d "$output/release-smoke.env" ] || fail "proof path is a directory"
rm -f "$output/release-smoke.env"
commit=$(git -C "$repo" rev-parse --verify --end-of-options "$ref^{commit}") || fail "unknown commit"
[[ $commit =~ ^[0-9a-f]{40}$ ]] || fail "expected a full Git SHA-1 commit"
for tool in docker curl python3 openssl; do
  command -v "$tool" >/dev/null 2>&1 || fail "required command: $tool"
done

scratch=$(mktemp -d "${TMPDIR:-/tmp}/xinghe-release.XXXXXX")
scratch=$(cd "$scratch" && pwd -P)
build="$scratch/build"
mkdir "$build"
git -C "$repo" archive "$commit" | tar -xf - -C "$build"

# Wait for resource creation to return its ID before handling cancellation.
create() {
  (trap '' INT TERM; docker "$@") &
  creating=$!
  wait "$creating" || fail "Docker resource creation failed"
  creating=
}

attached() {
  docker start -a "$1" &
  wait "$!"
}

create create --cidfile "$scratch/node.cid" --mount "type=bind,source=$build/mall/frontend,target=/work" -w /work \
  node:22-alpine sh -ec 'npm ci --no-audit --no-fund && npm test && npm run build && test -s dist/live.html' >/dev/null
attached "$(cat "$scratch/node.cid")" || fail "frontend build or tests failed"
[ -s "$build/mall/frontend/dist/live.html" ] || fail "frontend live.html missing"

maven_args=()
if [ "$skip" = true ]; then maven_args=(-DskipTests); fi
# Bash 3.2 with nounset needs the expansion guard for an empty array.
create create --cidfile "$scratch/maven.cid" --mount "type=bind,source=$build/mall,target=/work" -w /work \
  maven:3.9-eclipse-temurin-21 mvn -B clean test package ${maven_args[@]+"${maven_args[@]}"} >/dev/null
attached "$(cat "$scratch/maven.cid")" || fail "Maven build or tests failed"
artifact="$build/mall/target/$jar"
python3 - "$artifact" <<'PY'
import sys
from zipfile import ZipFile
with ZipFile(sys.argv[1]) as jar:
    if not jar.getinfo("BOOT-INF/classes/static/live.html").file_size:
        raise SystemExit("live.html is empty inside the JAR")
PY
[ ! -L "$artifact" ] && [ -f "$artifact" ] || fail "expected a regular JAR"
digest=$(sha256 "$artifact")
[[ $digest =~ ^[a-f0-9]{64}$ ]] || fail "could not hash artifact"

network="xinghe-smoke-$(openssl rand -hex 12)"
create network create "$network" > "$scratch/network.id"
network_id=$(cat "$scratch/network.id")
[[ $network_id =~ ^[a-f0-9]{64}$ ]] || fail "unexpected network ID"
root_password=$(openssl rand -hex 32)
app_password=$(openssl rand -hex 32)
[ "$root_password" != "$app_password" ] || fail "credential generation failed"
printf 'MYSQL_ROOT_PASSWORD=%s\nMYSQL_PASSWORD=%s\nMYSQL_DATABASE=xinghe_mall\nMYSQL_USER=xinghe_app\n' \
  "$root_password" "$app_password" > "$scratch/mysql.env"
printf 'XINGHE_DB_PASSWORD=%s\nXINGHE_DB_HOST=mysql\nXINGHE_DB_NAME=xinghe_mall\nXINGHE_DB_USER=xinghe_app\nSERVER_ADDRESS=0.0.0.0\nXINGHE_UPSTREAM_ENABLED=false\nXINGHE_MONITOR_WEBHOOK_ENABLED=false\n' \
  "$app_password" > "$scratch/app.env"
unset root_password app_password
create create --cidfile "$scratch/mysql.cid" --network "$network_id" --network-alias mysql \
  --env-file "$scratch/mysql.env" mysql:8.4 >/dev/null
rm -f "$scratch/mysql.env"
mysql=$(cat "$scratch/mysql.cid")
docker start "$mysql" >/dev/null 2>&1 || fail "MySQL start failed"

mysql_ready() {
  local response
  response=$(docker exec "$mysql" sh -ec '
    umask 077
    f=$(mktemp /tmp/xinghe-client.XXXXXX)
    trap '\''rm -f "$f"'\'' EXIT
    trap "exit 1" INT TERM HUP
    printf "[client]\nuser=%s\npassword=%s\n" "$MYSQL_USER" "$MYSQL_PASSWORD" > "$f"
    mysql --defaults-file="$f" --protocol=TCP -h mysql --connect-timeout=3 "$MYSQL_DATABASE" -NBe "SELECT 1"
  ' 2>/dev/null) && [ "$response" = 1 ]
}
deadline=$((SECONDS + 120))
until mysql_ready; do
  [ "$(docker inspect --format '{{.State.Running}}' "$mysql" 2>/dev/null)" = true ] && \
    [ "$SECONDS" -lt "$deadline" ] || fail "MySQL application account failed TCP readiness"
  sleep 1
done

create create --cidfile "$scratch/app.cid" --network "$network_id" -p "127.0.0.1:$port:8818" \
  --env-file "$scratch/app.env" --mount "type=bind,source=$artifact,target=/app/mall.jar,readonly" \
  eclipse-temurin:21-jre java -jar /app/mall.jar >/dev/null
rm -f "$scratch/app.env"
app=$(cat "$scratch/app.cid")
docker start "$app" >/dev/null 2>&1 || fail "application start failed (check the smoke port)"

port_owned() {
  [ "$(docker inspect --format '{{.State.Running}}' "$app" 2>/dev/null)" = true ] &&
    [ "$(docker port "$app" 8818/tcp 2>/dev/null)" = "127.0.0.1:$port" ]
}

http_check() {
  local path=$1 status
  status=$(curl -q --noproxy '*' --silent --max-time 4 --output "$scratch/body" \
    --write-out '%{http_code}' "http://127.0.0.1:$port/$path") && [ "$status" = 200 ] || return 1
  python3 - "$path" "$scratch/body" <<'PY'
import json
import re
import sys
from pathlib import Path

def reject_constant(value):
    raise ValueError(value)

try:
    body = Path(sys.argv[2]).read_text(encoding="utf-8")
    if sys.argv[1] == "api/shops":
        valid = isinstance(json.loads(body, parse_constant=reject_constant), list)
    else:
        valid = (re.search(r"<html(?:\s|>)", body, re.I) and re.search(r"<body(?:\s|>)", body, re.I)
                 and re.search(r"</html\s*>", body, re.I))
except (ValueError, OSError, RecursionError):
    valid = False
raise SystemExit(0 if valid else 1)
PY
}

deadline=$((SECONDS + 120))
while :; do
  port_owned || fail "smoke application no longer owns the loopback port"
  if http_check live.html && http_check digital.html && http_check orders.html && http_check api/shops; then
    break
  fi
  [ "$SECONDS" -lt "$deadline" ] || fail "HTML and /api/shops smoke checks timed out"
  sleep 1
done
port_owned || fail "smoke application stopped during HTTP checks"
docker logs "$app" > "$scratch/app.log" 2>&1 || fail "cannot read smoke startup status"
grep -q 'Started CommerceAiApplication' "$scratch/app.log" || fail "startup completion missing"
if grep -Eq '(^|[^[:alnum:]_])(ERROR|[[:alnum:]_.]*Exception)([^[:alnum:]_]|$)' "$scratch/app.log"; then
  fail "smoke application reported a startup error"
fi

[ ! -d "$output/$jar" ] || fail "output JAR path is a directory"
jar_tmp=$(mktemp "$output/.jar.XXXXXX")
proof_tmp=$(mktemp "$output/.release-smoke.XXXXXX")
cp "$artifact" "$jar_tmp"
[ "$(sha256 "$jar_tmp")" = "$digest" ] || fail "output JAR copy has the wrong digest"
chmod 0644 "$jar_tmp"
printf 'SCHEMA_VERSION=1\nCOMMIT_SHA=%s\nJAR_FILENAME=%s\nJAR_SHA256=%s\nBACKEND_TESTS_SKIPPED=%s\nBUILT_AT=%s\nSMOKE_STATUS=passed\n' \
  "$commit" "$jar" "$digest" "$skip" "$(date -u '+%Y-%m-%dT%H:%M:%SZ')" > "$proof_tmp"
mv -f "$jar_tmp" "$output/$jar"
jar_tmp=
mv -f "$proof_tmp" "$output/release-smoke.env"
proof_tmp=
printf 'Smoke passed for %s (backend tests skipped: %s)\n' "$commit" "$skip"
