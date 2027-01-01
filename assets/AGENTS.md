# `assets/` — README Branding & PII-Free Setup Walkthrough GIFs

## What & Why

- Stores the TV Voice logo (`logo-dark.png`) and animated setup/Settings UI walkthrough GIFs (`setup-host-docker.gif`, `setup-tv-settings.gif`, `setup-standalone-tv.gif`) embedded in `README.md`.

## Special Commands & Gotchas

- Show the interactive TV IP and agent prompts, then host startup after sign-in. Use example TV and host IPs within the same subnet.

- Keep the Docker walkthrough aligned with the README setup script. Show the image pull, host startup, and TV installation and pairing as steps performed by the script.
- **Zero PII**: Always capture UI screenshots on a clean local emulator using synthetic demo data (`127.0.0.1`, RFC 5737 `192.0.2.x`, emulator `10.0.2.15`) — never from a real home TV containing personal IPs, account names, or Wi-Fi SSIDs.
- **Size limit**: Keep each GIF well under the `prek` `check-added-large-files` limit (5 MB; aim for ~200 KB via `ffmpeg` `palettegen`/`paletteuse`).

<!-- BEGIN AUTO-INDEX -->
## Auto-Indexed Layout

- **Files:** `logo-dark.png`, `logo.png`, `setup-host-docker.gif`, `setup-standalone-tv.gif`, `setup-tv-settings.gif`
<!-- END AUTO-INDEX -->
