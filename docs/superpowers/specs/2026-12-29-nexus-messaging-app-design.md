# NEXUS Multi-User Messaging App Design

**Date:** 2026-12-29
**Status:** Approved

## Goal
Transform NEXUS from a local single-host UDP demo into a full multi-user web messaging app that anyone can join when hosted on an AWS EC2 instance behind Apache HTTP Server (`httpd`), extending [ex 1_AWS.md](../../../ex%201_AWS.md).

## Agreed Requirements
- **Chat model:** Shared global lobby (`lobby`) plus private 1-on-1 direct messages (`dm:<minId>:<maxId>`).
- **Identity & presence:** No-password join using display name, avatar color, and persistent device ID (`localStorage`). Server tracks every known user as **Online** (live WebSocket connection + heartbeat) or **Offline** (with `lastSeen` timestamp). Multi-tab connections for the same device keep the user Online until all tabs disconnect.
- **Protocol engine:** Retain the zero-dependency Java `NXUS` binary UDP protocol engine (`NexusEndpoint`, CRC32, sequence numbers, ACKs, retransmission, telemetry). Add `--mode server` for real multi-user chat with no fake Alice/Bob/Sensor demo bots or auto-echoes. Existing `--mode A` and `--mode B` remain intact.
- **Media & persistence:** Zero-dependency local disk storage in `data/` (`users.json`, `messages/*.ndjson`, `uploads/`). Real binary uploads up to **5 MB** for images (`png`, `jpg`, `jpeg`, `webp`, `gif` with inline preview, lightbox, and optional ephemeral self-destruct TTL) and general files (`pdf`, `txt`, `zip`, `csv`, `docx`, etc., served with safe download headers).
- **Hosting:** Apache HTTP Server (`httpd`) serves static files from `/var/www/html`, enforces upload limit, and reverse-proxies `/api/*` and WebSocket `/ws` to Java listening on `127.0.0.1:8080`. Local direct execution on `http://localhost:8080/` continues to work without Apache.

## Architecture Overview
```
Browser (Desktop / Mobile)
   │  HTTP(S) :80/:443  &  WS(S) /ws
   ▼
Apache HTTP Server (httpd)
   ├── /, /styles.css, /app.js  ──► /var/www/html
   ├── /api/*                   ──► proxy http://127.0.0.1:8080/api/*
   └── /ws                      ──► proxy ws://127.0.0.1:8080/ws
                                     │
                                     ▼
                          Java NEXUS (--mode server)
                            ├── WebGateway (raw-byte HTTP + RFC 6455 WS)
                            ├── SimpleJson (zero-dep JSON parser/writer)
                            ├── UserRegistry (Online/Offline + lastSeen)
                            ├── DataStore (users.json + room NDJSON logs)
                            ├── FileStore (5 MB uploads + TTL sweep)
                            ├── MessageService (lobby, DMs, typing, receipts)
                            └── NexusEndpoint (NXUS binary UDP relay + telemetry)
```

## Security & Reliability
- Strict `fileId` UUID validation to block path traversal.
- Safe filename sanitization and `Content-Disposition: attachment` + `X-Content-Type-Options: nosniff` on downloads.
- DM room access verified against requesting `userId` on both REST history fetches and WebSocket delivery.
- XSS-safe DOM rendering (`textContent` for all user-supplied strings).
- Server-side WebSocket ping keepalive (20s interval, 45s stale timeout) to detect silent disconnects and update Offline status promptly.
- Atomic temp-file rename writes for `users.json` and read/write synchronization for NDJSON logs.
- Messages exceeding `ProtocolConfig.MAX_PAYLOAD_SIZE` (1400 bytes UTF-8) travel over `NXUS` UDP as a compact CRC32-verified envelope referencing the message ID so full text is never truncated and UDP reliability/telemetry always runs.
