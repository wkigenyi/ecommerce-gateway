#!/usr/bin/env bash
# Dumps the gateway database to deploy/backups and removes dumps older than KEEP_DAYS (default 14).
# Copy the dumps off this VM too, and keep ENCRYPTION_KEY with your other secrets: a dump is no use without it.
set -euo pipefail
cd "$(dirname "$0")"
umask 077
mkdir -p backups
file=backups/momo-$(date -u +%Y%m%dT%H%M%SZ).dump
trap 'rm -f "$file.part"' EXIT
docker compose exec -T postgres pg_dump -U momo -d momo -Fc > "$file.part"
mv "$file.part" "$file"
find backups -name 'momo-*.dump' -mtime +"${KEEP_DAYS:-14}" -delete
echo "$(date -u +%FT%TZ) wrote $file"
