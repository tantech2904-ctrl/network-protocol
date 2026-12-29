# Deploying NEXUS on AWS EC2 with Apache HTTP Server (`httpd`)

This guide continues directly from [ex 1_AWS.md](../ex%201_AWS.md) (Amazon Linux 2023, `t3.micro`, Apache HTTP Server).

## How It Works
- **Apache HTTP Server (`httpd`)** listens on port **80** (and optional **443** for HTTPS).
  - Serves `index.html`, `styles.css`, and `app.js` directly from `/var/www/html`.
  - Reverse-proxies `/api/*` (REST + real binary image/file uploads up to **5 MB**) to `127.0.0.1:8080`.
  - Upgrades WebSocket connections at `/ws` to `ws://127.0.0.1:8080/ws`.
- **NEXUS Java Server (`nexus.service`)** runs quietly on `127.0.0.1:8080` in `--mode server`:
  - Tracks **Online / Offline** presence and `lastSeen` timestamps for every PC/phone that joins.
  - Hosts the **Global Lobby** and private **1-on-1 Direct Messages (DMs)**.
  - Persists users, room histories, and uploaded images/files to `/opt/nexus/data/`.
  - Routes messages through the `NXUS` binary UDP relay (ports `5001 <-> 5000` on loopback) with CRC32 + ACK + telemetry.

---

## Step 1: EC2 Security Group Rules
In your EC2 Instance → **Security** → **Security Groups** → **Edit inbound rules**:

| Type | Port | Source | Purpose |
|---|---|---|---|
| SSH | `22` | Your IP (or `0.0.0.0/0` for lab) | Connect via SSH / EC2 Connect |
| HTTP | `80` | `0.0.0.0/0` | Apache HTTP Server (public chat URL) |
| HTTPS | `443` | `0.0.0.0/0` | Optional TLS (`wss://` + `https://`) |

> Keep port `8080` and UDP ports `5000`/`5001` **closed** to the internet — Apache proxies traffic safely over loopback (`127.0.0.1`).

---

## Step 2: Upload the Project to EC2
Connect to your EC2 instance (SSH or EC2 Instance Connect), then copy or clone this repository onto the instance.

Option A — From your local PC (PowerShell / Command Prompt):
```powershell
scp -i "path\to\your-key.pem" -r c:\Users\tanis\Desktop\network-protocol ec2-user@<EC2-PUBLIC-IP>:~/nexus-app
```

Option B — On EC2 if pushed to Git:
```bash
git clone <your-repo-url> ~/nexus-app
```

---

## Step 3: Run the One-Shot Setup Script
On EC2:
```bash
cd ~/nexus-app
chmod +x deploy/setup-ec2.sh
sudo ./deploy/setup-ec2.sh
```

This script:
1. Installs `java-21-amazon-corretto-headless` and `httpd` (Apache HTTP Server).
2. Compiles the zero-dependency Java server into `/opt/nexus/bin`.
3. Copies the frontend files (`index.html`, `styles.css`, `app.js`) into `/var/www/html`.
4. Installs `/etc/httpd/conf.d/nexus.conf` with `mod_proxy` + WebSocket upgrade rules and a 6 MB `LimitRequestBody`.
5. Installs and enables `nexus.service` (auto-restarts on reboot/crash) and `httpd`.

---

## Step 4: Verify Everything Is Live
```bash
# Check both services
sudo systemctl status nexus
sudo systemctl status httpd

# Confirm Apache is proxying to Java
curl http://127.0.0.1/api/status

# Watch live backend logs
sudo journalctl -u nexus -f
```

Now open `http://<EC2-PUBLIC-IP>/` from **two different PCs or phones**:
1. Pick a display name and avatar color on each device (no password needed).
2. Each device instantly appears in the **Online** sidebar on the other device.
3. Send messages in **Global Lobby**, click the other person to send a private **1-on-1 DM**, and attach/paste/drag real images (with optional auto-delete timer) or files up to **5 MB**.
4. Close one browser tab — within seconds (immediately on clean tab close, or ~45s on sudden Wi-Fi drop) the other PC sees that user move to **Offline · Last seen just now**.

---

## Optional: Add HTTPS (`https://` & `wss://`)
If you point a domain name (e.g. `chat.yourdomain.com`) to your EC2 public IP:
```bash
sudo dnf install -y certbot python3-certbot-apache
sudo certbot --apache -d chat.yourdomain.com
```
The frontend automatically switches from `ws://` to `wss://` when loaded over HTTPS.

---

## Troubleshooting
- **502 Bad Gateway:** `sudo systemctl status nexus` and `sudo journalctl -u nexus -n 50`
- **WebSocket not connecting:** confirm `httpd -M | grep -E "proxy|rewrite"` shows `proxy_module`, `proxy_http_module`, `proxy_wstunnel_module`, and `rewrite_module`.
- **Upload rejected (413):** confirm `LimitRequestBody 6291456` is active in `/etc/httpd/conf.d/nexus.conf` and restart `httpd`.
- **Apache error log:** `sudo tail -f /var/log/httpd/nexus_error.log`
