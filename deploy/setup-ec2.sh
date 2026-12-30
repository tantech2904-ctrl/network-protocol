#!/usr/bin/env bash
set -euo pipefail

# NEXUS One-Shot Deployment Script for AWS EC2 (Amazon Linux 2023)
# Installs Java 21 + Apache HTTP Server (httpd), compiles NEXUS, publishes static UI
# to /var/www/html, configures reverse proxy + WebSocket tunnel, and starts services.

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
APP_DIR="/opt/nexus"
WEB_ROOT="/var/www/html"

echo "=== [1/6] Installing Java 21 and Apache HTTP Server (httpd) ==="
sudo dnf update -y
sudo dnf install -y java-21-amazon-corretto-headless httpd mod_ssl

echo "=== [2/6] Creating nexus system user and directories ==="
if ! id -u nexus >/dev/null 2>&1; then
    sudo useradd --system --home-dir "${APP_DIR}" --shell /sbin/nologin nexus
fi
sudo mkdir -p "${APP_DIR}/bin/static" "${APP_DIR}/data/messages" "${APP_DIR}/data/uploads" "${WEB_ROOT}"

echo "=== [3/6] Compiling NEXUS Java server (zero external dependencies) ==="
find "${REPO_ROOT}/nexus/src/main/java" -name "*.java" ! -name "ReliabilityDemoMain.java" > /tmp/nexus_sources.txt
sudo javac -encoding UTF-8 -d "${APP_DIR}/bin" @/tmp/nexus_sources.txt
rm -f /tmp/nexus_sources.txt

echo "=== [4/6] Publishing static frontend to ${WEB_ROOT} (and bin/static fallback) ==="
sudo cp -f "${REPO_ROOT}/nexus/src/main/resources/static/"* "${WEB_ROOT}/"
sudo cp -f "${REPO_ROOT}/nexus/src/main/resources/static/"* "${APP_DIR}/bin/static/"
sudo chown -R apache:apache "${WEB_ROOT}"
sudo chmod 644 "${WEB_ROOT}/"*.html "${WEB_ROOT}/"*.css "${WEB_ROOT}/"*.js
sudo chown -R nexus:nexus "${APP_DIR}"

echo "=== [5/6] Configuring Apache HTTP Server (mod_proxy + WebSocket) ==="
sudo cp -f "${SCRIPT_DIR}/httpd-nexus.conf" /etc/httpd/conf.d/nexus.conf

# Remove default welcome page so NEXUS index.html serves at /
if [ -f /etc/httpd/conf.d/welcome.conf ]; then
    sudo mv /etc/httpd/conf.d/welcome.conf /etc/httpd/conf.d/welcome.conf.disabled
fi

# Allow Apache to connect to 127.0.0.1:8080 if SELinux is enforcing
if command -v setsebool >/dev/null 2>&1; then
    sudo setsebool -P httpd_can_network_connect 1 || true
fi

sudo httpd -t

echo "=== [6/6] Installing and starting systemd services ==="
sudo cp -f "${SCRIPT_DIR}/nexus.service" /etc/systemd/system/nexus.service
sudo systemctl daemon-reload
sudo systemctl enable --now nexus
sudo systemctl enable --now httpd
sudo systemctl restart httpd

echo ""
echo "========================================================================"
echo " NEXUS Deployment Complete!"
echo "========================================================================"
echo " Check backend : sudo systemctl status nexus"
echo " Check Apache  : sudo systemctl status httpd"
echo " Health check  : curl http://127.0.0.1/api/status"
echo " Live logs     : sudo journalctl -u nexus -f"
echo ""
PUBLIC_IP="$(curl -s --max-time 3 http://169.254.169.254/latest/meta-data/public-ipv4 || true)"
if [ -n "${PUBLIC_IP}" ]; then
    echo " Open in any browser: http://${PUBLIC_IP}/"
else
    echo " Open in any browser: http://<YOUR-EC2-PUBLIC-IP>/"
fi
echo "========================================================================"
