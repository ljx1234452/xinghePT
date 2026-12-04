#!/usr/bin/env bash
set +x
set -euo pipefail
export LC_ALL=C
umask 077

fail() { printf 'release: %s\n' "$*" >&2; exit 1; }
sha256() {
  if command -v shasum >/dev/null 2>&1; then shasum -a 256 < "$1"
  else sha256sum < "$1"; fi | awk '{print $1}'
}

validate_destination() {
  local hosts="xinghe-prod ${XINGHE_ALLOWED_HOSTS:-}" dirs="/opt/xinghe-test ${XINGHE_ALLOWED_REMOTE_DIRS:-}"
  [[ $host =~ ^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$ && " $hosts " == *" $host "* ]] || fail "host is not allowed"
  [[ $remote_dir =~ ^(/[A-Za-z0-9][A-Za-z0-9._-]*)+$ && $remote_dir != *..* &&
    " $dirs " == *" $remote_dir "* ]] || fail "deployment directory is not allowed"
}

backup_name() {
  [[ $1 =~ ^commerceai-0[.]1[.]0-SNAPSHOT[.]jar[.][0-9]{8}-[0-9]{6}_[a-f0-9]{7,}_[a-f0-9]{8}(_[0-9]+)?_pre$ ]]
}

timestamp() {
  [[ $1 =~ ^[0-9]{4}-(0[1-9]|1[0-2])-(0[1-9]|[12][0-9]|3[01])T([01][0-9]|2[0-3]):[0-5][0-9]:[0-5][0-9]Z$ ]]
}

read_record() {
  local record=$1 keys=$2 expected=$3 count=0 line key value seen='|'
  [ -f "$record" ] && [ ! -L "$record" ] || return 1
  [ "$(wc -c < "$record")" -le 2048 ] || return 1
  LC_ALL=C tr -d '\000' < "$record" | cmp -s "$record" - || return 1
  while IFS= read -r line || [ -n "$line" ]; do
    key=${line%%=*}
    value=${line#*=}
    [[ $line == *=* && -n $value && $keys == *"|$key|"* && $seen != *"|$key|"* ]] || return 1
    printf -v "$key" '%s' "$value"
    seen="$seen$key|"
    count=$((count + 1))
  done < "$record"
  [ "$count" -eq "$expected" ]
}

deploy_main() {
  local host=xinghe-prod remote_dir=/opt/xinghe-test keep=5 non_main=false allow_skipped=false dry=false
  local SCHEMA_VERSION COMMIT_SHA JAR_FILENAME JAR_SHA256 BACKEND_TESTS_SKIPPED BUILT_AT SMOKE_STATUS
  local repo branch digest jar_path
  while [ "$#" -gt 0 ]; do
    case $1 in
      --host|--remote-dir|--keep-backups)
        [ "$#" -ge 2 ] && [ -n "$2" ] || fail "missing value for $1"
        case $1 in
          --host) host=$2 ;;
          --remote-dir) remote_dir=$2 ;;
          --keep-backups) keep=$2 ;;
        esac
        shift 2 ;;
      --allow-non-main) non_main=true; shift ;;
      --allow-skipped-backend-tests) allow_skipped=true; shift ;;
      --dry-run) dry=true; shift ;;
      --help)
        printf '%s\n' 'Usage: deploy-prod.sh [--host alias] [--remote-dir dir] [--keep-backups 1..50] [--allow-non-main] [--allow-skipped-backend-tests] [--dry-run]'
        return 0 ;;
      *) fail "unknown deployment option" ;;
    esac
  done
  validate_destination
  [[ $keep =~ ^[1-9][0-9]?$ ]] && [ "$keep" -le 50 ] || fail "keep-backups must be 1–50"
  repo=$(git -C "$(dirname "${BASH_SOURCE[0]}")" rev-parse --show-toplevel)
  cd "$repo"
  branch=$(git symbolic-ref --quiet --short HEAD) || fail "detached HEAD"
  [[ $branch == main || $non_main == true ]] || fail "deployment requires main"
  git diff --quiet && git diff --cached --quiet && [ -z "$(git status --porcelain --untracked-files=normal)" ] ||
    fail "deployment requires a clean worktree"
  [ -d mall/target ] && [ ! -L mall/target ] || fail "missing or unsafe release output directory"
  read_record mall/target/release-smoke.env '|SCHEMA_VERSION|COMMIT_SHA|JAR_FILENAME|JAR_SHA256|BACKEND_TESTS_SKIPPED|BUILT_AT|SMOKE_STATUS|' 7 ||
    fail "invalid or missing smoke proof"
  [[ $SCHEMA_VERSION == 1 && $SMOKE_STATUS == passed && $JAR_FILENAME == commerceai-0.1.0-SNAPSHOT.jar &&
    $COMMIT_SHA =~ ^[a-f0-9]{40}$ && $COMMIT_SHA == "$(git rev-parse HEAD)" &&
    $JAR_SHA256 =~ ^[a-f0-9]{64}$ && $BACKEND_TESTS_SKIPPED =~ ^(true|false)$ ]] &&
    timestamp "$BUILT_AT" || fail "smoke proof does not describe this commit and artifact"
  [[ $BACKEND_TESTS_SKIPPED == false || $allow_skipped == true ]] || fail "backend tests were skipped"
  jar_path="mall/target/$JAR_FILENAME"
  [ -f "$jar_path" ] && [ ! -L "$jar_path" ] || fail "missing or unsafe artifact"
  digest=$(sha256 "$jar_path") || fail "cannot hash artifact"
  [ "$digest" = "$JAR_SHA256" ] || fail "artifact digest differs from smoke proof"
  if [ "$dry" = true ]; then
    printf 'Dry run passed for %s on %s (%s).\n' "$COMMIT_SHA" "$host" "$remote_dir"
    return 0
  fi
  run_remote deploy "$remote_dir" "$COMMIT_SHA" "$JAR_SHA256" "$keep" < "$jar_path"
}

# Stream the artifact over the same SSH connection that owns the remote lock.
# The remotely executed command contains only checked identifiers and this script's code.
run_remote() {
  local source
  source=$(declare -f fail sha256 backup_name timestamp read_record remote_main && printf '\nremote_main "$@"')
  source=${source//\'/\'\\\'\'}
  ssh -o BatchMode=yes -o StrictHostKeyChecking=yes "$host" \
    "bash -c '$source' xinghe-release $*"
}

remote_main() {
  set +x
  set -euo pipefail
  export LC_ALL=C
  umask 077
  # This function runs in its own SSH process. Retain cleanup state after Bash
  # unwinds the function frames on exit, including on Bash 3.2.
  operation=$1 remote_dir=$2 commit=$3 desired_sha=$4 keep=$5 selected=${6:-}
  jar=commerceai-0.1.0-SNAPSHOT.jar backups=backups lock_owned=false
  lock="$remote_dir/backups/.xinghe-deploy.lock"
  artifact_tmp= meta_tmp= backup_tmp= scratch= pending_meta= pending_backup= recovery=
  old_id= rank= version= prior_rank= prior_version=
  local JAR_SHA256 FLYWAY_RANK FLYWAY_VERSION CREATED_AT

  compose() {
    sudo -n docker compose -f compose.test.yaml --env-file .env "$@" < /dev/null
  }

  safe_file() {
    local writable
    [ -f "$1" ] && [ ! -L "$1" ] &&
      writable=$(find "$1" -prune \( -perm -020 -o -perm -002 \) -print) && [ -z "$writable" ]
  }

  safe_dir() {
    local writable
    [ -d "$1" ] && [ ! -L "$1" ] &&
      writable=$(find "$1" -prune \( -perm -020 -o -perm -002 \) -print) && [ -z "$writable" ]
  }

  container_id() {
    local id
    id=$(compose ps -q "$@" 2>/dev/null) && [[ $id =~ ^[a-f0-9]{64}$ ]] || return 1
    printf '%s\n' "$id"
  }

  remote_cleanup() {
    local code=$? current disk=unavailable state=unavailable running=unavailable
    trap - EXIT
    trap '' HUP INT TERM
    if [ "$lock_owned" = true ]; then
      if [ "$code" -ne 0 ] && [ "$operation" != list ]; then
        if safe_file "$jar"; then disk=$(sha256 "$jar" 2>/dev/null) || disk=unavailable; fi
        if current=$(container_id -a mall); then
          state=$(sudo -n docker inspect --format '{{.State.Status}}' "$current" 2>/dev/null) || state=unavailable
          [[ $state =~ ^(created|running|paused|restarting|removing|exited|dead)$ ]] || state=unavailable
          if [ "$state" = running ]; then running=$(running_sha "$current") || running=unavailable; fi
        fi
        printf 'Disk JAR %s. Mall container %s, JAR %s. Recovery backup %s.\n' \
          "$disk" "$state" "$running" "${recovery:-unavailable}" >&2
      fi
      if [[ -n $pending_meta && $pending_meta -ef $meta_tmp && ! $pending_backup -ef $backup_tmp ]]; then
        rm -f "$pending_meta"
      fi
      if [ -n "$artifact_tmp" ]; then rm -f "$artifact_tmp"; fi
      if [ -n "$meta_tmp" ]; then rm -f "$meta_tmp"; fi
      if [ -n "$backup_tmp" ]; then rm -f "$backup_tmp"; fi
      if [ -n "$scratch" ]; then rm -rf "$scratch"; fi
      rmdir "$lock" || code=1
    fi
    exit "$code"
  }

  check_ignore() {
    safe_file "$1" && awk '
      { sub(/\r$/, ""); gsub(/^[ \t]+|[ \t]+$/, "") }
      /^[[:space:]]*#/ || !length { next }
      /^!/ { unsafe=1 }
      /^(\/|\*\*\/)?[.]env\/?$/ { env=1 }
      /^(\/|\*\*\/)?backups\/?$/ { backups=1 }
      END { exit !(env && backups && !unsafe) }
    ' "$1"
  }

  check_context() {
    safe_file compose.test.yaml && safe_file Dockerfile.test && safe_file .env ||
      fail "deployment requires regular Compose, Dockerfile and environment files"
    check_ignore .dockerignore || fail "add .env and backups/ exclusions to .dockerignore without negations"
    if [ -e Dockerfile.test.dockerignore ] || [ -L Dockerfile.test.dockerignore ]; then
      check_ignore Dockerfile.test.dockerignore || fail "Dockerfile-specific ignore file must also exclude .env and backups/"
    fi
    # Consume only the fields needed for validation. Never print resolved Compose data.
    compose config --format json 2>/dev/null | python3 -c '
import json, sys
config = json.load(sys.stdin)
build = config["services"]["mall"]["build"]
ok = (build["context"] == sys.argv[1]
      and build.get("dockerfile") == "Dockerfile.test"
      and not build.get("dockerfile_inline")
      and not build.get("additional_contexts"))
raise SystemExit(0 if ok else 1)
' "$remote_dir" 2>/dev/null || fail "unexpected mall build context"
  }

  flyway() {
    local mysql result success failures extra
    mysql=$(container_id mysql) || return 1
    result=$(sudo -n docker exec "$mysql" bash -c '
      set +x
      set -eu
      umask 077
      config=$(mktemp /tmp/xinghe-flyway.XXXXXX)
      trap '\''rm -f "$config"'\'' EXIT
      trap "exit 1" HUP INT TERM
      chmod 600 "$config"
      # Quote option-file values without putting the password in argv.
      password=${MYSQL_PASSWORD//\\/\\\\}
      password=${password//\"/\\\"}
      password=${password//$'\''\n'\''/\\n}
      password=${password//$'\''\r'\''/\\r}
      password=${password//$'\''\t'\''/\\t}
      printf "[client]\nuser=\"%s\"\npassword=\"%s\"\n" "$MYSQL_USER" "$password" > "$config"
      mysql --defaults-file="$config" --protocol=TCP -h 127.0.0.1 --connect-timeout=5 -NB "$MYSQL_DATABASE" \
        -e "SELECT installed_rank, version, success, (SELECT COUNT(*) FROM flyway_schema_history WHERE success = 0) FROM flyway_schema_history ORDER BY installed_rank DESC LIMIT 1"
    ' </dev/null 2>/dev/null) || return 1
    [[ $result != *$'\n'* ]] || return 1
    IFS=$'\t' read -r rank version success failures extra <<< "$result"
    [[ $rank =~ ^[1-9][0-9]*$ && $version =~ ^[0-9]+([.][0-9]+)*$ && $success == 1 &&
      $failures == 0 && -z $extra ]]
  }

  check_dependencies() {
    local service id
    for service in mysql redis; do
      id=$(container_id "$service") || fail "missing $service container"
      [ "$(sudo -n docker inspect --format '{{if .State.Health}}{{.State.Health.Status}}{{end}}' "$id" 2>/dev/null)" = healthy ] ||
        fail "$service is not healthy"
    done
  }

  read_meta() {
    safe_file "$1" && read_record "$1" '|JAR_SHA256|FLYWAY_RANK|FLYWAY_VERSION|CREATED_AT|' 4 &&
      [[ $JAR_SHA256 =~ ^[a-f0-9]{64}$ && $FLYWAY_RANK =~ ^[1-9][0-9]*$ && $FLYWAY_VERSION =~ ^[0-9]+([.][0-9]+)*$ ]] &&
      timestamp "$CREATED_AT"
  }

  list_backups() {
    local path name stamp seq pattern
    pattern='^([0-9]{8}-[0-9]{6})_[a-f0-9]{7,}_[a-f0-9]{8}(_([0-9]+))?_pre$'
    for path in "$backups/$jar".*_pre; do
      name=${path##*/}
      if backup_name "$name" && safe_file "$path" && [[ ${name#"$jar."} =~ $pattern ]]; then
        stamp=${BASH_REMATCH[1]}
        seq=${BASH_REMATCH[3]:-0}
        printf '%s %s %s\n' "$stamp" "$seq" "$name"
      fi
    done | sort -k1,1r -k2,2nr -k3,3r | cut -d ' ' -f 3
  }

  backup() {
    local file=$1 expected=$2 stem=$3 kind=$4 n=0 path="$backups/${3}_${4}"
    backup_tmp=$(mktemp "$backups/.jar.XXXXXX")
    meta_tmp=$(mktemp "$backups/.meta.XXXXXX")
    cp "$file" "$backup_tmp" && chmod 0600 "$backup_tmp" &&
      [ "$(sha256 "$backup_tmp")" = "$expected" ] && [ "$(sha256 "$file")" = "$expected" ] ||
      fail "could not verify backup copy"
    printf 'JAR_SHA256=%s\nFLYWAY_RANK=%s\nFLYWAY_VERSION=%s\nCREATED_AT=%s\n' \
      "$expected" "$rank" "$version" "$(date -u '+%Y-%m-%dT%H:%M:%SZ')" > "$meta_tmp"
    read_meta "$meta_tmp" || fail "could not verify backup metadata"
    while [ -e "$path" ] || [ -L "$path" ] || [ -e "$path.meta" ] || [ -L "$path.meta" ]; do
      n=$((n + 1))
      path="$backups/${stem}_${n}_${kind}"
    done
    # The final JAR publishes the pair. Both links fail if their destination already exists.
    pending_backup=$path
    pending_meta="$path.meta"
    ln "$meta_tmp" "$pending_meta" || fail "could not publish backup metadata"
    ln "$backup_tmp" "$path" || fail "could not publish backup JAR"
    recovery=${path##*/}
    pending_meta=
    rm -f "$backup_tmp" "$meta_tmp"
    backup_tmp= meta_tmp=
    printf 'Recovery backup %s (Flyway %s, rank %s).\n' "$recovery" "$version" "$rank"
  }

  running_sha() {
    local output digest
    output=$(sudo -n docker exec "$1" sha256sum /app/mall.jar </dev/null 2>/dev/null) || return 1
    digest=${output%% *}
    [[ $digest =~ ^[a-f0-9]{64}$ ]] || return 1
    printf '%s\n' "$digest"
  }

  owns_http_port() {
    local ports
    ports=$(sudo -n docker port "$1" 8818/tcp </dev/null 2>/dev/null) || return 1
    printf '%s\n' "$ports" | grep -Eq '^(127\.0\.0\.1|0\.0\.0\.0):8818$'
  }

  health() {
    local path=$1 status
    status=$(curl -q --noproxy '*' --silent --max-time 4 --output "$scratch/body" \
      --write-out '%{http_code}' "http://127.0.0.1:8818/$path") && [ "$status" = 200 ] || return 1
    python3 - "$path" "$scratch/body" 2>/dev/null <<'PY'
import json
import re
import sys
from pathlib import Path

def reject_constant(value):
    raise ValueError(value)

body = Path(sys.argv[2]).read_text(encoding="utf-8")
if sys.argv[1] == "api/shops":
    ok = isinstance(json.loads(body, parse_constant=reject_constant), list)
else:
    ok = (re.search(r"<html(?:\s|>)", body, re.I) and re.search(r"<body(?:\s|>)", body, re.I)
          and re.search(r"</html\s*>", body, re.I))
raise SystemExit(0 if ok else 1)
PY
  }

  rotate() {
    local count=0 names name
    names=$(list_backups) || fail "could not enumerate backups"
    while IFS= read -r name; do
      [ -n "$name" ] || continue
      backup_name "$name" && safe_file "$backups/$name" && read_meta "$backups/$name.meta" || continue
      [ "$(sha256 "$backups/$name")" = "$JAR_SHA256" ] || continue
      count=$((count + 1))
      if [ "$count" -gt "$keep" ]; then
        rm -f "$backups/$name" "$backups/$name.meta" || fail "could not rotate $name"
      fi
    done <<< "$names"
  }

  trap remote_cleanup EXIT
  trap 'exit 129' HUP
  trap 'exit 130' INT
  trap 'exit 143' TERM
  cd "$remote_dir" 2>/dev/null && [ "$(pwd -P)" = "$remote_dir" ] &&
    safe_dir "$remote_dir" && safe_dir "$backups" || fail "unsafe deployment or backups directory"
  if [ "$operation" != list ]; then
    sudo -n true </dev/null >/dev/null 2>&1 || fail "non-interactive sudo failed"
  fi
  mkdir "$lock" 2>/dev/null || fail "release lock unavailable"
  lock_owned=true
  if [ "$operation" = list ]; then list_backups; exit 0; fi
  safe_file "$jar" || fail "unsafe deployment JAR"
  check_context
  check_dependencies
  flyway || fail "could not verify current Flyway state"
  prior_rank=$rank
  prior_version=$version
  scratch=$(mktemp -d "$backups/.release-work.XXXXXX")
  old_id=$(container_id -a mall) || fail "could not identify the current mall container"

  if [ "$operation" = deploy ]; then
    local old_sha
    old_sha=$(sha256 "$jar") || fail "could not hash previous disk JAR"
    backup "$jar" "$old_sha" "$jar.$(date -u '+%Y%m%d-%H%M%S')_${commit:0:12}_${old_sha:0:8}" pre
    artifact_tmp=$(mktemp "$remote_dir/.release-upload.XXXXXX")
    cat > "$artifact_tmp" || fail "upload failed"
  else
    if [ -z "$selected" ]; then
      local names
      names=$(list_backups) || fail "could not enumerate backups"
      selected=${names%%$'\n'*}
    fi
    backup_name "$selected" && safe_file "$backups/$selected" || fail "no eligible rollback backup"
    read_meta "$backups/$selected.meta" && [ "$FLYWAY_RANK" = "$rank" ] && [ "$FLYWAY_VERSION" = "$version" ] ||
      fail "rollback schema compatibility is unconfirmed; review Flyway and use a verified database backup or a forward fix"
    desired_sha=$JAR_SHA256
    [ "$(sha256 "$backups/$selected")" = "$desired_sha" ] || fail "rollback backup digest differs from metadata"
    local current_sha
    sudo -n docker cp "$old_id:/app/mall.jar" "$scratch/current.jar" </dev/null >/dev/null 2>&1 ||
      fail "could not capture the current container JAR"
    safe_file "$scratch/current.jar" || fail "unsafe current container JAR"
    current_sha=$(sha256 "$scratch/current.jar") || fail "could not hash current container JAR"
    backup "$scratch/current.jar" "$current_sha" "$jar.$(date -u '+%Y%m%d-%H%M%S')_${current_sha:0:8}" before_rollback
    artifact_tmp=$(mktemp "$remote_dir/.release-upload.XXXXXX")
    cp "$backups/$selected" "$artifact_tmp" || fail "could not stage rollback JAR"
  fi

  [[ $desired_sha =~ ^[a-f0-9]{64}$ ]] && safe_file "$artifact_tmp" &&
    [ "$(sha256 "$artifact_tmp")" = "$desired_sha" ] || fail "staged JAR digest differs from the expected digest"
  chmod 0644 "$artifact_tmp"
  [ "$(find "$artifact_tmp" -prune -type f -perm 0644 -print)" = "$artifact_tmp" ] && safe_file "$jar" ||
    fail "unexpected JAR permissions or target"
  # The temporary file is owned by the deployment user and readable by the image's UID.
  mv -f "$artifact_tmp" "$jar" || fail "atomic JAR replacement failed"
  artifact_tmp=
  compose up -d --build mall >/dev/null 2>&1 || fail "mall rebuild failed"
  local new_id deadline
  new_id=$(container_id mall) && [ "$new_id" != "$old_id" ] || fail "mall container was not recreated"
  [ "$(running_sha "$new_id")" = "$desired_sha" ] || fail "new container JAR digest does not match"
  owns_http_port "$new_id" || fail "new container does not own the local HTTP port"
  deadline=$((SECONDS + 90))
  until health live.html && health api/shops; do
    [ "$SECONDS" -lt "$deadline" ] || fail "mall HTTP health checks timed out"
    sleep 2
  done
  [ "$(container_id mall)" = "$new_id" ] && [ "$(running_sha "$new_id")" = "$desired_sha" ] && owns_http_port "$new_id" ||
    fail "mall container changed during health checks"
  flyway || fail "could not verify Flyway after rebuild"
  if [ "$operation" = rollback ] && { [ "$rank" != "$prior_rank" ] || [ "$version" != "$prior_version" ]; }; then
    fail "Flyway changed during rollback; review database state"
  fi
  if [ "$operation" = deploy ]; then rotate; fi
  printf 'Mall verified with JAR %s. Flyway %s succeeded (rank %s).\n' "$desired_sha" "$version" "$rank"
  exit 0
}

if [ "${BASH_SOURCE[0]}" = "$0" ]; then deploy_main "$@"; fi
