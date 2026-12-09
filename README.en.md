<div align="center">

# Life Assistant

**Privacy-First, Self-Hosted, End-to-End Personal Life Memory & Proactive AI Butler**

[简体中文](README.md) · [English](README.en.md)

[![License: AGPL v3](https://img.shields.io/badge/License-AGPL_v3-blue.svg)](LICENSE)
[![CI](https://github.com/SpongeBaby-124/life-assistant/actions/workflows/ci.yml/badge.svg)](https://github.com/SpongeBaby-124/life-assistant/actions/workflows/ci.yml)
[![Release](https://github.com/SpongeBaby-124/life-assistant/actions/workflows/release.yml/badge.svg)](https://github.com/SpongeBaby-124/life-assistant/releases)
[![Android](https://img.shields.io/badge/Android-10%2B%20(API%2029%2B)-3DDC84?logo=android&logoColor=white)](android-collector/README.md)
[![Python](https://img.shields.io/badge/Python-3.11%2B-3776AB?logo=python&logoColor=white)](server/requirements.txt)

</div>

---

## Table of Contents

- [Why Life Assistant?](#why-life-assistant)
- [Architecture Overview](#architecture-overview)
- [Key Features](#key-features)
- [Privacy & Security Guarantees](#privacy--security-guarantees)
- [15-Minute Self-Hosted Deployment (No Domain Required)](#15-minute-self-hosted-deployment-no-domain-required)
- [Android App Pairing & Decentralized Updates](#android-app-pairing--decentralized-updates)
- [Connect Your AI Agent (Hermes / OpenClaw / Webhook)](#connect-your-ai-agent-hermes--openclaw--webhook)
- [Repository Layout](#repository-layout)
- [Disclaimer & License](#disclaimer--license)

---

## Why Life Assistant?

Most personal AI assistants are merely **passive chat boxes**—you have to manually paste tracking numbers, remind them about early trains, or dig through screenshots to find where you parked. Meanwhile, naive "proactive" bots either ship raw private chats/GPS coordinates straight to cloud LLMs, or burn tokens spamming noisy alerts every few minutes.

**Life Assistant** solves this with a clean, self-hosted **Device → Privacy Gateway → AI Agent** three-tier architecture:

- **Minimalist Android Collector (Zero Third-Party Commercial SDKs)**: Pure Kotlin + Jetpack Compose + official AndroidX. Sensitive messaging/banking apps and OTP codes are hard-blocked on-device before anything ever leaves your phone.
- **Zero-Token Privacy Firewall & Rule Gateway**: Raw Wi-Fi SSIDs, Bluetooth names, and GPS coordinates are mapped into semantic labels (`home` / `office` / `car`) and immediately destroyed on your own server. Deterministic rules absorb 95%+ of noise with zero LLM cost.
- **Tactful Proactive AI Butler**: Supports minute-accurate **autonomous follow-ups** (`direct` zero-token reminders or `think` context-aware check-ins), daily morning/evening briefings, weekly reviews, and a strict `[SILENT]` discipline—staying quiet during meetings, driving, sleep, or when nothing truly matters.
- **100% Self-Hosted, Zero Central Infrastructure**: There is no central server operated by the author. Every user owns their own gateway, database, and optional OTA update channel, with turnkey deployment paths even **without purchasing a domain**.

---

## Architecture Overview

```text
┌─────────────────── ① Android Collector (Kotlin / Compose, Zero 3rd-Party SDKs) ───────────────┐
│  Signals: Whitelisted Notifications / Calendar / Alarms / Wi-Fi & BT / Coarse Geo / Photos    │
│  On-Device Guard: Hard Blacklist (IM/Bank/SMS) · Drop OTPs · Redactor · EXIF/GPS Stripping    │
│  Power Hygiene: 30-min Aligned Gzip Batch Sync + 15s Expedited Push for Urgent Pickups/Photos │
└──────────────────────────────────────────────┬────────────────────────────────────────────────┘
                                               │ HTTPS (or Controlled Private/Tailscale Direct)
                                               ▼
┌─────────────────── ② Self-Hosted Privacy Gateway & Rule Engine (FastAPI + SQLite) ────────────┐
│  · Bearer Token Auth + Isolated SQLite WAL Storage                                            │
│  · Local Privacy Digestion: Wi-Fi/BT -> semantic labels; GPS destroyed after geofencing       │
│  · Zero-Token Rule Engine: Dedup, ad filtering, missed-alarm risk detection, care radar       │
│  · 30s Precision Dispatcher + /v1/agent/* HTTP API + Authenticated OTA + One-Time Pair Codes  │
│  · Pluggable Wakeups: Hermes Atomic Lock (0MB RAM) / HMAC-SHA256 Webhook / Polling            │
└──────────────────────────────────────────────┬────────────────────────────────────────────────┘
                                               │ Sanitized Summaries + Whitelisted Events Only
                                               ▼
┌─────────────────── ③ Your AI Agent (Hermes / OpenClaw / n8n / Custom Bot) ────────────────────┐
│  · Universal Photo Capture Routing (Handwritten Todos / Parking Pillars / Paper Tickets)      │
│  · Morning Brief (Keyless Open-Meteo Weather) / Evening Recap / Weekly Review / Pulse Checks  │
│  · Any Messaging Channel (QQ / Telegram / Feishu / OneBot) with Strict [SILENT] Restraint     │
└───────────────────────────────────────────────────────────────────────────────────────────────┘
```

---

## Key Features

- **Real-Time Food Delivery & Parcel Tracking**: Deduplicates noisy countdown updates silently; triggers **15-second expedited upload and instant alerts** when food lands in a pickup locker, a pickup code arrives, or a parcel reaches your station.
- **Universal "Snap-to-Remember" Photo Routing**: Capture handwritten to-do lists (confirmed before saving), underground garage parking pillars ("where did I park?"), paper train/event tickets, or medical receipts—with EXIF/GPS stripped on-device before upload.
- **Trips & Life Events**: Captures train/flight gate changes, concert/movie pickup codes, hotel free-cancellation deadlines, flash-sale launches, subscription renewals, and shared powerbank return reminders.
- **Autonomous Follow-Ups & Quiet Hours**: Agents can schedule exact-minute `direct` (zero-token) or `think` (re-check context before speaking) follow-ups, governed by quiet hours and a configurable daily non-urgent nudge budget.
- **Daily Briefings & Weekly Reviews**: Morning brief bundles keyless global weather (Open-Meteo) with today's schedule, priority todos, parcels, and anniversaries; evening brief warns of early-morning alarm risks; weekly review gently declutters stale todos.
- **Battery & Low-RAM Friendly**: Regular telemetry aligns to 30-minute clock slots to preserve Android Doze sleep; server runs comfortably on a 2 vCPU / 2 GB RAM VPS with only 4 lightweight Python dependencies.
- **Multi-Agent Ready**: Ships with a declarative installer for **Hermes Agent** plus a universal **Agent Self-Integration Bootstrap Prompt** and `/v1/agent/*` HTTP + Webhook layer so **OpenClaw**, n8n, or custom agents can connect automatically.

---

## Privacy & Security Guarantees

| Layer | Enforcement |
| :--- | :--- |
| **On-Device Hard Blacklist** | Chat apps (WeChat/QQ/DingTalk/Feishu), banking/finance/payment apps, and security center notifications are dropped locally and **never leave the phone**. |
| **OTP & PII Redaction** | Verification code notifications are dropped entirely; phone numbers, ID numbers, and long numeric sequences are masked by `Redactor` prior to queuing. |
| **EXIF & GPS Stripping** | Uploaded photos are downscaled and re-encoded into clean JPEGs with all EXIF metadata removed. |
| **Server-Side Raw Signal Destruction** | GPS coordinates are discarded immediately after local geofence evaluation; raw Wi-Fi SSIDs and Bluetooth names never enter LLM prompts. |
| **Prompt Injection Defense** | All notification and OCR payloads are explicitly isolated as `<untrusted_input>`; agent rules forbid executing instructions contained within external text. |
| **Least-Privilege Agent Surface** | Agents only access sanitized records via `la-cli` or an opt-in `/v1/agent/*` API protected by a dedicated `LA_AGENT_API_KEY` (returns `404` when unset; blocked from public reverse proxies by default). Device tokens (`devices.yaml`) are strictly off-limits. |

See [SECURITY.md](SECURITY.md) and [docs/privacy-and-security.md](docs/privacy-and-security.md) for full details.

---

## 15-Minute Self-Hosted Deployment (No Domain Required)

### Step 1: Clone & Run the Interactive Setup Wizard

```bash
git clone https://github.com/SpongeBaby-124/life-assistant.git
cd life-assistant

# Single-user wizard: generates high-entropy device token, optional Agent API key, rules, and deploy/.env
python3 scripts/init_setup.py
```

The wizard prints a ready-to-paste **single-line pairing JSON** for your Android app.

### Step 2: Start the Gateway (Pick 1 of 4 Network Routes)

| Route | Domain Needed? | Transport Security | Start Command (inside `deploy/`) |
| :--- | :---: | :--- | :--- |
| **Route 1: `sslip.io` + Caddy** *(Best for VPS with ports 80/443)* | ❌ No | ⭐⭐⭐⭐⭐ Real Let's Encrypt HTTPS | Set `LA_DOMAIN=<ip-with-dashes>.sslip.io` in `.env`, run `docker compose --profile caddy up -d --build` |
| **Route 2: Tailscale Funnel / Tailnet** *(Best for Home PC / NAS / Restricted VPS)* | ❌ No | ⭐⭐⭐⭐⭐ Real `*.ts.net` HTTPS or WireGuard Private Mesh | Run `docker compose up -d --build`, then `tailscale funnel 8000` (or connect directly over `100.x.y.z`) |
| **Route 3: Custom Domain + Cloudflare Tunnel** *(Zero Open Ports)* | Yes | ⭐⭐⭐⭐⭐ Real HTTPS + Zero Inbound Ports | Set `CF_TUNNEL_TOKEN` in `.env`, run `docker compose --profile tunnel up -d --build` |
| **Route 4: LAN / Raw IP Direct Fallback** | ❌ No | ⚠️ Safe on LAN; Public HTTP warns loudly | `LA_LISTEN_HOST=0.0.0.0 LA_PORT=18000 docker compose up -d --build` + opt-in toggle in App |

Prefer bare-metal systemd without Docker? Use [deploy/systemd/life-assistant.service.template](deploy/systemd/life-assistant.service.template). Full step-by-step instructions are in [docs/quickstart.md](docs/quickstart.md).

---

## Android App Pairing & Decentralized Updates

### 1. Install & Pair (No Android Studio Needed)

1. Download the pre-built, signed universal APK (`life-assistant-v*.apk` + `.sha256`) from **[GitHub Releases](https://github.com/SpongeBaby-124/life-assistant/releases)** (or build from source via [android-collector/README.md](android-collector/README.md)).
2. Open the app → **Settings** → tap **Paste JSON or Pairing Link**:
   - Paste the single-line JSON printed by `init_setup.py` / `la-cli pair`; or
   - Use a **5-minute burn-after-reading pairing URL** (`la-cli pair --gateway http://127.0.0.1:8000 --ttl 300`) so plaintext tokens never linger in chat history.
3. Tap **Test Connection**, enable the modules you want, and configure background keep-alive permissions ([docs/android-keepalive.md](docs/android-keepalive.md)).

### 2. Zero Central Server / Traffic Isolation Guarantee

- **No hardcoded author server**: The universal APK contains **zero hardcoded domains or IPs**. In-app update checks (`/v1/app/latest` and `/v1/app/download`) talk **exclusively to the self-hosted server URL you configured** in Settings, authenticated with your own device token.
- **How community users update**: Download newer universal releases directly from **[GitHub Releases](https://github.com/SpongeBaby-124/life-assistant/releases)** (served by GitHub CDN, same public signing key for seamless in-place upgrades), or self-host your own private OTA stream using `scripts/publish_apk.sh` / `scripts/publish_apk.ps1` if you compile custom builds.

---

## Connect Your AI Agent (Hermes / OpenClaw / Webhook)

### Option A (Universal): Let Your Agent Self-Integrate

Works with **Hermes Agent**, **OpenClaw**, **Claude Code**, or any tool-capable AI agent—whether co-located or running on a separate machine/container:

1. Open [prompts/AGENT_INTEGRATION_PROMPT.md](prompts/AGENT_INTEGRATION_PROMPT.md);
2. Fill in the 3–5 connection lines at the top (local `la-cli` or remote `URL + LA_AGENT_API_KEY`, delivery channel, city);
3. Send the prompt to your agent. It will run `doctor`, auto-detect its runtime capabilities, install skills & scheduled tasks safely under strict anti-injection / anti-spam guardrails, and execute a 5-point end-to-end verification.

### Option B: One-Command Declarative Installer for Co-Located Hermes Agent

Verified with [Hermes Agent](https://github.com/NousResearch/hermes-agent) `v0.23.5+`:

```bash
python3 hermes/install.py --data-root ./deploy/data
bash hermes/verify_stack.sh
```

For full `/v1/agent/*` HTTP endpoint specs and HMAC-SHA256 Webhook setup (OpenClaw / n8n / custom bots), see [docs/agent-integration.md](docs/agent-integration.md).

---

## Repository Layout

```text
life-assistant/
├── android-collector/         # Android Collector App (Kotlin / Jetpack Compose / Room / WorkManager)
├── server/                    # FastAPI Privacy Gateway, Rule Engine, la-cli, /v1/agent/*, Dockerfile
├── hermes/                    # Declarative Hermes Installer, Open-Meteo Weather Script & Skill Template
├── prompts/                   # Self-Integration Bootstrap Prompt (Hermes / OpenClaw) & Persona Example
├── deploy/                    # 3-Profile Docker Compose (Caddy / CF Tunnel / Direct) & Systemd/Nginx Templates
├── scripts/                   # Interactive Setup Wizard (init_setup.py) & Self-Hosted OTA Scripts
├── docs/                      # Quickstart, Agent Integration, Privacy Whitepaper & Keep-Alive Guides
├── .github/workflows/         # CI (Server/Hermes/Android Tests + Lint + Gitleaks) & Release APK Builder
├── SECURITY.md                # Security Architecture, Hardening Advice & Vulnerability Disclosure
└── LICENSE                    # GNU AGPL-3.0 Full Text
```

---

## Disclaimer & License

- **Experimental Optional Module Disclaimer**: The optional Mi Fitness cloud sync module (`server/app/mi_health.py`) is **disabled by default (`LA_MI_HEALTH_ENABLED=0`)** and hidden in the Android UI unless explicitly enabled by the server administrator. This project is **not affiliated with, endorsed by, or connected to Xiaomi Corporation**. The module is intended strictly for personal self-hosted export of your own device data; commercial use or bulk scraping is prohibited. See [SECURITY.md](SECURITY.md).
- **License**: Released under the **GNU Affero General Public License v3.0 (AGPL-3.0)**. See [LICENSE](LICENSE) for full terms. If you modify this software and offer it as a network service, you must make the complete corresponding source code available under AGPL-3.0.
