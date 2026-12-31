# `server/lan/` — Authenticated LAN TLS Relay

## What & Why

- **`relay.py`**: Front-door HTTPS server on `:8766` handling TLS termination, Bearer token auth, RFC1918 LAN IP allowlisting, `POST /pair` one-time pairing-code enrollment, and reverse-proxying allowlisted routes (`/voice`, `/voice/step`, `/partial`, `/health`, `/host/config`, `/host/auth/*`) to the local `indic_tv.py` service on `127.0.0.1:8765`.
- Keeps `indic_tv.py` bound strictly to loopback so all external LAN traffic passes through one audited TLS/auth boundary.

## Special Commands & Gotchas

- **Allowlist Discipline**: Any new API endpoint added in `server/indic_tv.py` MUST also be explicitly allowlisted in `RelayHandler.do_GET` / `RelayHandler.do_POST` in `relay.py`, or LAN TV clients will receive `404`.
- **Never commit** generated certificates or tokens under `server/lan/certs/`.

<!-- BEGIN AUTO-INDEX -->
## Auto-Indexed Layout

- **Files:** `relay.py`
<!-- END AUTO-INDEX -->
