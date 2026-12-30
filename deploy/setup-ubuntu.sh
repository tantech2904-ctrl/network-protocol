#!/usr/bin/env bash
set -euo pipefail

# NEXUS One-Shot Deployment Script for AWS EC2 (Ubuntu 22.04 / 24.04)
# Installs OpenJDK 21 + Apache2, compiles NEXUS, publishes static UI to
# /var/www/html, enables proxy/WebSocket modules, and starts both services.

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
APP_DIR="/opt/nexus"
WEB_ROOT="/var/www/html"

echo "=== [1/6] Installing OpenJDK 21 and Apache2 ==="
sudo apt-get update -y
sudo apt-get install -y openjdk-21-jdk-headless apache2

echo "=== [2/6] Creating nexus system user and directories ==="
if ! id -u nexus >/dev/null 2>&1; then
    sudo useradd --system --home-dir "${APP_DIR}" --shell /usr/sbin/nologin nexus
fi
sudo mkdir -p "${APP_DIR}/bin/static" "${APP_DIR}/data/messages" "${APP_DIR}/data/uploads" "${WEB_ROOT}"

echo "=== [3/6] Compiling NEXUS Java server (zero external dependencies) ==="
find "${REPO_ROOT}/nexus/src/main/java" -name "*.java" ! -name "ReliabilityDemoMain.java" > /tmp/nexus_sources.txt
sudo javac -encoding UTF-8 -d "${APP_DIR}/bin" @/tmp/nexus_sources.txt
rm -f /tmp/nexus_sources.txt

echo "=== [4/6] Publishing static frontend to ${WEB_ROOT} (and bin/static fallback) ==="
sudo cp -f "${REPO_ROOT}/nexus/src/main/resources/static/"* "${WEB_ROOT}/"
sudo cp -f "${REPO_ROOT}/nexus/src/main/resources/static/"* "${APP_DIR}/bin/static/"
sudo chown -R www-data:www-data "${WEB_ROOT}"
sudo chmod 644 "${WEB_ROOT}/"*.html "${WEB_ROOT}/"*.css "${WEB_ROOT}/"*.js
sudo chown -R nexus:nexus "${APP_DIR}"

echo "=== [5/6] Configuring Apache2 (mod_proxy + WebSocket + headers) ==="
sudo a2enmod proxy proxy_http proxy_wstunnel rewrite headers
sudo cp -f "${SCRIPT_DIR}/apache2-nexus.conf" /etc/apache2/sites-available/nexus.conf
sudo a2dissite 000-default.conf || true
sudo a2ensite nexus.conf
sudo apache2ctl configtest

echo "=== [6/6] Installing and starting systemd services ==="
sudo cp -f "${SCRIPT_DIR}/nexus.service" /etc/systemd/system/nexus.service
sudo systemctl daemon-reload
sudo systemctl enable --now nexus
sudo systemctl enable --now apache2
sudo systemctl reload apache2

echo ""
echo "========================================================================"
echo " NEXUS Ubuntu Apache2 Deployment Complete!"
echo "========================================================================"
echo " Check backend : sudo systemctl status nexus"
echo " Check Apache2 : sudo systemctl status apache2"
echo " Health check  : curl http://127.0.0.1/api/status"
echo " Live logs     : sudo journalctl -u nexus -f"
echo ""
TOKEN="$(curl -s --max-time 2 -X PUT "http://169.254.169.254/latest/api/token" -H "X-aws-ec2-metadata-token-ttl-seconds: 60" || true)"
if [ -n "${TOKEN}" ]; then
    PUBLIC_IP="$(curl -s --max-time 2 -H "X-aws-ec2-metadata-token: ${TOKEN}" http://169.254.169.254/latest/meta-data/public-ipv4 || true)"
else
    PUBLIC_IP="$(curl -s --max-time 2 http://169.254.169.254/latest/meta-data/public-ipv4 || true)"
fi
if [ -n "${PUBLIC_IP}" ]; then
    echo " Open in any browser: http://${PUBLIC_IP}/"
else
    echo " Open in any browser: http://<YOUR-EC2-PUBLIC-IP>/"
fi
echo "========================================================================"
