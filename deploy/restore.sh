#!/usr/bin/env bash
# Replaces the gateway database with a dump made by backup.sh. Everything written since that dump is lost.
# Usage: ./restore.sh backups/momo-<time>.dump --yes
set -euo pipefail
dump=$(realpath "${1:?Usage: ./restore.sh <dump> --yes}")
cd "$(dirname "$0")"
[ -s "$dump" ] || { echo "No such dump: $dump" >&2; exit 1; }
[ "${2:-}" = --yes ] || { echo "This replaces the current database. Run again with --yes." >&2; exit 1; }
# Check the file before anything is dropped.
docker compose exec -T postgres pg_restore --list < "$dump" > /dev/null
docker compose stop gateway
docker compose exec -T postgres dropdb -U momo --force momo
docker compose exec -T postgres createdb -U momo momo
docker compose exec -T postgres pg_restore -U momo -d momo --exit-on-error < "$dump"
docker compose up -d --wait --wait-timeout 300
echo "Restored $dump"
