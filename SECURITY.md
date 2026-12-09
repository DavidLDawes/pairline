# Security policy

Pairline is early-stage software and has **not** had an independent security
review. Do not rely on it to protect sensitive communications yet.

## Reporting a vulnerability

Please report security problems privately through GitHub's
[private vulnerability reporting](https://github.com/DavidLDawes/pairline/security/advisories/new)
for this repository. Do not open a public issue.

Include what you found, how to reproduce it, and the impact you expect. You
should get an acknowledgement within a week.

## Scope

In scope: the protocol core (`core/`), the wire format (`proto/`), the Android
app (`android/`), and any server components (`server/`).

Known limitations, documented in [docs/design.md](docs/design.md):

- No post-quantum key exchange.
- The Noise (`snow`) and SPAKE2 (`spake2`) libraries have not been formally
  audited.
- A compromised or rooted phone is out of scope.
