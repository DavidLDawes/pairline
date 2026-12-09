# Servers (later phases)

Nothing here yet. Phase 1 needs no servers.

- `relay/` (phase 2): configuration and deploy script for a self-hosted
  [iroh relay](https://github.com/n0-computer/iroh/tree/main/iroh-relay) on a
  budget VPS.
- `mailbox-worker/` (phase 4, optional): Cloudflare Worker that stores
  encrypted blobs for offline phones and sends content-free Web Push wake-ups.
  May be licensed AGPL-3.0 separately; see `docs/design.md`.

Every server address is a setting in the app, so anyone can point it at
their own servers.
