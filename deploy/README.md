# Installing the gateway on a VM

Installs the gateway and its own Postgres with Docker on Ubuntu or Debian. HTTPS comes from Caddy, which gets and
renews its certificate itself (Let's Encrypt, free), or from [a web server the VM already
has](#on-a-vm-that-already-has-nginx). Fineract and the web console are installed separately and
connect over the network.

A new install has the payment simulator on and no real provider connected. Before real payments, work through the
production checklist in the [main README](../README.md#production-checklist).

## What the VM needs

- 2 CPUs, 4 GB RAM and 20 GB disk are a comfortable start for the gateway alone. Fineract on the same VM needs
  about 2 GB more.
- Outbound internet access: the image is built on the VM, which downloads the base images, Gradle and libraries.
- **A domain name** for the gateway, for example `pay.example.com`: a DNS A record with the VM's public IP. Leave out
  an AAAA (IPv6) record. A certificate needs a name, not a bare IP. For a trial without a domain,
  `203-0-113-10.sslip.io` (your IP, with dashes) is a free public name that points at that IP.
- Inbound: TCP 80 and 443 from everyone (the providers call back, and port 80 is used to check the certificate), and
  SSH from your address only. Nothing else.

Set the port rules in the cloud provider's firewall: ports that Docker publishes bypass `ufw`.

Check which ports are taken with `sudo ss -ltnp`. **If something already has 80 or 443, use the Nginx section
below**, not the plain `setup.sh` command.

## Install

```bash
sudo apt-get update && sudo apt-get install -y git curl openssl
curl -fsSL https://get.docker.com | sudo sh      # Docker's own install script, with the compose plugin
sudo usermod -aG docker "$USER"                  # then sign out and in again. This gives root-level access.

git clone https://github.com/wkigenyi/ecommerce-gateway.git   # a private repo needs a deploy key or a token
cd ecommerce-gateway/deploy
./setup.sh pay.example.com                       # your domain name
```

`setup.sh` writes `.env` with new secrets, builds the image, starts everything and waits until HTTPS answers.
If a download fails, run it again: it keeps `.env`.

Then:

1. Check it from your own computer: `curl https://pay.example.com/actuator/health` returns `UP`.
2. Copy `ENCRYPTION_KEY` from `.env` to where you keep secrets. Without it a backup cannot be used.
3. Sign in as `admin` with `ADMIN_PASSWORD` from `.env` once the console is connected, change the password, empty
   `ADMIN_PASSWORD` in `.env` and run `docker compose up -d --wait`.
4. Set up the nightly backup (below).

The containers start again by themselves after a reboot.

## On a VM that already has Nginx

Nginx keeps ports 80 and 443 and serves HTTPS for the gateway too. Our Caddy stays off, and the gateway listens on
`127.0.0.1:8180` only. In the steps above, replace the `setup.sh` line with:

```bash
./setup.sh pay.example.com --behind-proxy        # --port <n> if 8180 is taken
```

Then add the site. Nginx's other sites are not touched, and `nginx -t` checks everything before the reload:

```bash
sudo cp nginx-site.conf /etc/nginx/conf.d/mobile-money-gateway.conf
sudo nano /etc/nginx/conf.d/mobile-money-gateway.conf      # server_name; the port if not 8180
sudo nginx -t && sudo systemctl reload nginx
sudo certbot --nginx -d pay.example.com --redirect         # certificate, HTTPS and the redirect from HTTP
```

If `nginx -T` shows no `include /etc/nginx/conf.d/*.conf`, put the file where the other sites are. If the VM's
certificates do not come from certbot (a wildcard, for example), add `listen 443 ssl;`, `ssl_certificate` and
`ssl_certificate_key` to the file as the other sites have them.

Where this guide mentions Caddy or `CONSOLE_IP`, use Nginx instead: `set_real_ip_from` in the site file is the
console server's IP, and a console on the same VM is one more Nginx site.

## Connecting the other parts

Edit `.env`, then run `docker compose up -d --wait`.

| Part | In the gateway's `.env` | On the other side |
|---|---|---|
| Web console | `CHECKOUT_PUBLIC_BASE_URL` = the console's address plus `/pay`; `CONSOLE_IP` = the console server's public IP | `GATEWAY_URL=https://pay.example.com` and the same `UI_CLIENT_TOKEN` |
| Fineract | `FINERACT_ENABLED=true`, `FINERACT_BASE_URL`, `FINERACT_TENANT`, `FINERACT_USERNAME`, `FINERACT_PASSWORD` | A tenant in the `Africa/Kampala` time zone and a service user. Not the development defaults in `docs/fineract.md` |
| MTN, Airtel | `MTN_*`, `AIRTEL_*` | Airtel: register `https://pay.example.com/callbacks/airtel` in its portal. MTN gets the address with each request |

- **The console needs HTTPS too:** its sign-in cookie is HTTPS-only, so over plain HTTP sign-in does not hold.
- **Console on the same VM:** Caddy already holds ports 80 and 443, so let it serve the console as well. Create
  `sites/console.caddy`, then `docker compose restart caddy`:

  ```
  console.example.com {
  	reverse_proxy host.docker.internal:3100
  }
  ```

  The console must then listen on the VM's Docker address, not only on `127.0.0.1`. Keep port 3100 closed in the
  cloud firewall.
- **Fineract on the same VM:** use `http://host.docker.internal:<port>/fineract-provider/api/v1`. `localhost` inside
  the gateway's container is the container itself.
- **The accountant creates the ledger accounts in Fineract.** The console lists them under Settings > Fineract.
  Until the required ones are there, payments work and bookings queue; they go out by themselves afterwards.
- Until Fineract is connected, payments work but nothing is booked and there are no balances to pay out.

### Trying everything before go-live

By default TEST payments stay out of the books, so merchants see no statements or balances for them. On a test
installation, set `BOOK_TEST_PAYMENTS=true` in `.env` and run `docker compose up -d --wait`. TEST payments, those
already made included, then count like LIVE ones:

- **Statement and balance:** at once.
- **Fineract:** after midnight (Kampala), one booking per merchant, provider and day.
- **Payouts:** from what Fineract has, so the day after the payment. Minimum `PAYOUT_MINIMUM` (UGX 50,000); a second
  admin approves the batch unless `PAYOUT_SECOND_APPROVER=false`. Pay nobody: the money is not real.
- **Card money:** released to the settlement balance after the holdback (2 days), less a 10% reserve.
- **Invoices for direct merchants:** on the 1st, for the month before.

The gateway refuses to start with it once a provider that moves real money is configured.

**Go live on a new installation, or at least a new gateway database and new books.** The gateway's own database holds
the test balances too; a new Fineract alone does not clear them.

## Running it

From the `deploy` folder:

```bash
docker compose ps                                # state
docker compose logs -f gateway                   # logs, JSON lines
docker compose logs caddy                        # certificate problems show here
docker compose restart gateway
./backup.sh                                      # a dump in deploy/backups
./restore.sh backups/momo-<time>.dump --yes      # REPLACES the database with that dump
```

**Nightly backup** (`crontab -e`), at 02:00, keeping 14 days:

```
0 2 * * * /home/<user>/ecommerce-gateway/deploy/backup.sh >> /home/<user>/gateway-backup.log 2>&1
```

Copy `deploy/backups` off the VM as well: a backup on the same disk is lost with it.

**Upgrade:**

```bash
./backup.sh
docker tag mobile-money-gateway:local mobile-money-gateway:previous
git pull
docker compose build && docker compose up -d --wait
docker compose restart caddy                     # only when Caddy is used
```

To go back, `git checkout <the commit before>`, build and start again. If the new version changed the database
(new files in `src/main/resources/db/migration`), also restore the backup you just made.

**Never run `docker compose down -v`:** `-v` deletes the database and the certificates.
