# CI workflows (to be moved into place)

These GitHub Actions workflows belong in `.github/workflows/`. They were
committed here because the tool that created the repository wasn't allowed to
write workflow files. To enable CI:

```sh
git mv ci/github-workflows .github/workflows
git commit -m "Enable CI workflows"
git push
```

- `rust.yml`: `cargo fmt --check`, `clippy -D warnings`, tests, and
  `cargo deny` (licences, advisories, sources) for `core/`.
- `android.yml`: builds `assemblePlayDebug` and `assembleFossDebug` with the
  Rust core cross-compiled by `cargo-ndk`, and uploads the debug APKs.
