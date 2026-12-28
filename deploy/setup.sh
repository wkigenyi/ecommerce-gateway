#!/usr/bin/env bash
# First-time set-up on the VM: writes deploy/.env with fresh secrets, then builds and starts the gateway with HTTPS.
# Usage: ./setup.sh <domain name that points at this VM> [--behind-proxy] [--port 8180]
#   --behind-proxy: a web server on this VM (such as Nginx) already has ports 80 and 443 and will serve HTTPS
# Safe to run again: an existing .env is kept as it is.
set -euo pipefail
cd "$(dirname "$0")"

usage="Usage: ./setup.sh <domain name that points at this VM> [--behind-proxy] [--port 8180]"
domain='' profiles=caddy port=8180
while [ $# -gt 0 ]; do
  case $1 in
    --behind-proxy) profiles='' ;;
    --port) port=${2:?$usage}; shift ;;
    -*) echo "$usage" >&2; exit 1 ;;
    *) domain=$1 ;;
  esac
  shift
done

port_free() { # true when nothing listens on TCP port $1, or when it cannot be checked
  ! command -v ss >/dev/null || [ -z "$(ss -Hltn "sport = :$1")" ]
}

for tool in openssl curl; do
  command -v "$tool" >/dev/null || { echo "$tool is not installed" >&2; exit 1; }
done
docker compose version >/dev/null 2>&1 || { echo "Docker with the compose plugin is not installed" >&2; exit 1; }
docker info >/dev/null 2>&1 || { echo "Cannot reach Docker: is it running, and may this user use it?" >&2; exit 1; }

if [ -f .env ]; then
  echo "Keeping the existing .env"
else
  [ -n "$domain" ] || { echo "$usage" >&2; exit 1; }
  [[ $port =~ ^[0-9]+$ ]] || { echo "The port must be a number" >&2; exit 1; }
  [[ $domain =~ ^[A-Za-z0-9.-]+$ ]] || { echo "Give only the domain name, without https://" >&2; exit 1; }
  [[ ! $domain =~ ^[0-9.]+$ ]] || { echo "Give a domain name, not an IP address: see README.md" >&2; exit 1; }
  # Failed certificate requests count towards Let's Encrypt's limits, so check the name first.
  getent hosts "$domain" >/dev/null || { echo "$domain is not in DNS yet: point it at this VM first" >&2; exit 1; }
  needed=("$port")
  [ -z "$profiles" ] || needed+=(80 443)
  for p in "${needed[@]}"; do
    port_free "$p" || { echo "Port $p is already in use on this VM: see README.md" >&2; exit 1; }
  done
  # A new .env has a new database password, which an existing database would refuse.
  if docker volume inspect mobile-money-gateway_pgdata >/dev/null 2>&1; then
    echo "A gateway database already exists but .env is missing. Restore .env from your backup." >&2
    exit 1
  fi
  umask 077
  # The key is base64, which may hold "/" and "+", so "|" separates the sed parts.
  sed -e "s|@DOMAIN@|$domain|g" -e "s|@PROFILES@|$profiles|" -e "s|@PORT@|$port|" \
    -e "s|@ENCRYPTION_KEY@|$(openssl rand -base64 32)|" \
    -e "s|@DB_PASSWORD@|$(openssl rand -hex 24)|" \
    -e "s|@ADMIN_PASSWORD@|$(openssl rand -hex 12)|" \
    -e "s|@METRICS_SCRAPE_TOKEN@|$(openssl rand -hex 32)|" \
    -e "s|@MOCK_CARD_NOTIFICATION_SECRET@|$(openssl rand -hex 24)|" \
    -e "s|@UI_CLIENT_TOKEN@|$(openssl rand -hex 32)|" \
    env.template > .env.new
  mv .env.new .env
  echo "Wrote .env with new secrets"
fi

docker compose build
docker compose up -d --wait --wait-timeout 300

domain=$(sed -n 's/^DOMAIN=//p' .env)
port=$(sed -n 's/^GATEWAY_PORT=//p' .env)
password_note="The first admin's password is ADMIN_PASSWORD in $(pwd)/.env"
if ! grep -q '^COMPOSE_PROFILES=caddy$' .env; then
  curl -fsS -m 10 -o /dev/null "http://127.0.0.1:$port/actuator/health"
  echo "The gateway is up on 127.0.0.1:$port. Next, add $domain to this VM's web server: see README.md"
  echo "$password_note"
  exit 0
fi
echo "Waiting for https://$domain (the first certificate can take a minute)"
for _ in $(seq 24); do
  if curl -fsS -m 5 -o /dev/null "https://$domain/actuator/health" 2>/dev/null; then ok=1; break; fi
  sleep 5
done
if [ -z "${ok:-}" ]; then
  echo "The gateway runs, but https://$domain does not answer with a valid certificate." >&2
  echo "Check that the name points at this VM and that ports 80 and 443 are open to everyone. Caddy says:" >&2
  docker compose logs --tail 8 caddy >&2
  exit 1
fi
echo "The gateway is up at https://$domain"
echo "$password_note"
