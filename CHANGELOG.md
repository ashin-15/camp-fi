# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.0.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]
### Added
- **Doctor Diagnostic Command & Live Daemon State Persistence**: Added `camp-fi doctor` for one-shot diagnostics (environment, systemd service liveness, network connectivity, live backoff/retry state, and login history) with `--json` support, plus atomic live state persistence (`daemon_live_state.json`).
- **Login History**: Added private JSONL history persistence for captive portal detections and login attempts, plus a `camp-fi history` command for recent diagnostics.
- **Native Android one-shot captive-portal app**: Added the `android/` Kotlin application with secure profile/credential storage, Wi-Fi suggestions, post-connection login events, network-bound portal adapters, bounded retries, history, Compose setup UI, and captive-portal/manual fallbacks.

### Changed
- **Faster captive portal sign-in**: The daemon checks for a configured Wi-Fi network every 3 seconds (was 10 to 30), reads the current SSID without triggering a Wi-Fi scan, and rechecks a just-joined offline network after 2 seconds, slowing to 10. Silent connectivity probes now overlap instead of each waiting for the previous timeout. After submitting a login, connectivity is rechecked for up to about 3 seconds before the attempt counts as failed, so a slow gateway no longer causes a backoff and a second submission.

### Fixed
- **Portal name not found**: When the system DNS cannot find the portal's host name, login and keepalive requests ask the DNS servers provided by the Wi-Fi network (via NetworkManager). TLS certificates are still checked against the portal's original name.
- **Android sign-in verification**: Report already-online and inconclusive connectivity results distinctly, reject blank portal redirects, and retry network-bound verification without resubmitting a possibly applied login.
- **Android captive-portal detection and login**: Run portal network requests off the main thread, resolve relative probe redirects, allow HTTP to the approved IIITK portal IP, and require the connected Wi-Fi SSID to match the profile. Fixed a Wi-Fi permission result edge case, surfaced early detection failures in status, and corrected one-shot service shutdown after duplicate starts.
- **Service startup and diagnostics**: Generate the user service from the invoking `camp-fi` executable, protect against rapid restart loops, and improve service, profile, and keyring diagnostics.
- **Dynamic Config Ingestion & Comprehensive Daemon/Service Logging**: Fixed daemon running with stale configuration by reloading `load_config()` in each loop iteration. Added global CLI logging initialization with `--verbose` support, credential passing logs during captive portal authentication, keyring credential storage/deletion logs, and systemd service lifecycle logs with automated secret redaction.
- **Instant Daemon Shutdown**: Replaced blocking `time.sleep` system calls with `threading.Event.wait` in daemon loop, eliminating the up to 15–60s shutdown latency on `SIGINT` (Ctrl+C) and `SIGTERM`.
## [0.2.0] - 2026-08-09
### Added
- **Structured Login Contracts**: Added typed `LoginResult`, `LoginStatus`, and `KeepaliveSpec` models.
- **GenericFormAdapter**: Registered generic HTML form adapter as a safe fallback for unhandled captive portal forms.
- **Centralized TLS & Session Store**: Centralized HTTP client construction with TLS validation enabled by default and atomic `0600` cookie persistence (`write_private_json`).
- **Expanded Probe Specifications**: Connectivity checks now cycle through Google, Cloudflare, Apple, Microsoft, and Mozilla probes.
- **Daemon State Transitions**: Refactored daemon execution using `DaemonState` and added `SIGINT`/`SIGTERM` signal handlers.
- **Expanded Operational CLI**: Added `profile` management commands (`list`, `add`, `show`), `creds delete`, `login` one-shot command, `status`, `init` diagnostics, and `inspect-har`.
- **Hardened Systemd Integration**: Unit generation now uses `sys.executable -m camp_fi`, `wants/after network-online.target`, subprocess execution, and includes `service restart`/`service uninstall`.

### Fixed
- Fixed unpacking bug in login test where `execute_login()` returned a tuple instead of structured result.
- Fixed unsafe default `verify=False` HTTP clients and missing strict cookie permissions.
- Removed hard-coded fallback that sent non-IIITK captive portals to IIITK auth host.
## [0.1.0] - 2026-08-03
### Added
- Initial project skeleton with `uv` and `pyproject.toml`.
- Config, paths, and OS keyring-based credential storage.
- Network probes utilizing standard endpoints (`generate_204`) to detect captive status.
- Generic HTML form parser and fallback mechanism for meta/JS redirects.
- Automated daemon loop with exponential backoff for portal login attempts.
- systemd `--user` integration for background execution.
