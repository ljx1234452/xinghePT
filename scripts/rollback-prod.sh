#!/usr/bin/env bash
set +x
set -euo pipefail

# Load the versioned implementation shared with deployment, never the proof or metadata.
. "$(dirname "$0")/deploy-prod.sh"

rollback_main() {
  local host=xinghe-prod remote_dir=/opt/xinghe-test selected= list=false yes=false dry=false reply
  while [ "$#" -gt 0 ]; do
    case $1 in
      --host|--remote-dir|--backup)
        [ "$#" -ge 2 ] && [ -n "$2" ] || fail "missing value for $1"
        case $1 in
          --host) host=$2 ;;
          --remote-dir) remote_dir=$2 ;;
          --backup) selected=$2 ;;
        esac
        shift 2 ;;
      --list) list=true; shift ;;
      --yes) yes=true; shift ;;
      --dry-run) dry=true; shift ;;
      --help)
        printf '%s\n' 'Usage: rollback-prod.sh [--host alias] [--remote-dir dir] [--list | --backup filename] [--yes] [--dry-run]'
        return 0 ;;
      *) fail "unknown rollback option" ;;
    esac
  done
  validate_destination
  [ -z "$selected" ] || backup_name "$selected" || fail "invalid rollback backup name"
  if [ "$list" = true ] && { [ -n "$selected" ] || [ "$yes" = true ]; }; then
    fail "--list cannot be combined with --backup or --yes"
  fi
  if [ "$dry" = true ]; then
    printf 'Dry run passed for %s (%s). Selection: %s.\n' "$host" "$remote_dir" "${selected:-latest _pre}"
    return 0
  fi
  if [ "$list" = true ]; then
    run_remote list "$remote_dir" - - 5 </dev/null
    return
  fi
  if [ "$yes" = false ]; then
    [ -t 0 ] || fail "interactive confirmation requires a terminal or --yes"
    printf 'Roll back %s (%s) to %s? Type yes to continue: ' "$host" "$remote_dir" "${selected:-the latest _pre backup}"
    IFS= read -r reply
    [ "$reply" = yes ] || fail "rollback cancelled"
  fi
  run_remote rollback "$remote_dir" - - 5 "$selected" </dev/null
}

rollback_main "$@"
