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

- Key exchange is hybrid (X25519 and ML-KEM-1024), but the way the two are
  combined is our own and has not been reviewed. Names and identity keys sent
  early in a handshake have X25519 protection only. See
  [docs/post-quantum.md](docs/post-quantum.md).
- The Noise library (`snow`) was audited once, in 2024, before the version used
  here. The ML-KEM library (`ml-kem`) has not been formally audited.
- A compromised or rooted phone is out of scope.
