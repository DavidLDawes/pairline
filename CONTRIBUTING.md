# Contributing

Thanks for helping. A few rules keep the project healthy.

## Sign your commits (DCO)

Every commit must carry a `Signed-off-by` line certifying the
[Developer Certificate of Origin](https://developercertificate.org/):

```sh
git commit -s -m "Describe the change"
```

By signing off you confirm you wrote the change, or have the right to submit
it, under the project licence (MPL-2.0).

## Licence headers

Every source file starts with an SPDX identifier:

```
// SPDX-License-Identifier: MPL-2.0
```

## Dependencies

Only add dependencies whose licences are compatible with MPL-2.0
distribution. `cargo deny check` (see `core/deny.toml`) enforces this for Rust.
For Android, the AboutLibraries plugin fails the build on any licence not
allowed in `android/app/build.gradle.kts`; add a new one there, with its text
in `android/app/aboutlibraries/licenses`. AGPL and GPL-only libraries are not
accepted.

The app shows every dependency's licence. After changing Rust dependencies,
regenerate `android/app/src/main/assets/rust-licenses.json` with `cargo-about`
(the command is in `core/about.toml`); CI fails if it is out of date. The
Android list is generated during the build.

## Before opening a pull request

```sh
cd core
cargo fmt --all
cargo clippy --workspace --all-targets -- -D warnings
cargo test --workspace
cargo deny check
```

For Android changes, also run `./gradlew lint testPlayDebugUnitTest` in
`android/`.

## Protocol changes

Anything that changes bytes on the wire (`proto/`, handshake patterns,
prologues, framing) needs an update to [docs/protocol.md](docs/protocol.md) in
the same pull request. Breaking changes bump the Noise prologue version.
