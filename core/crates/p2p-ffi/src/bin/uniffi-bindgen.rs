// SPDX-License-Identifier: MPL-2.0
// Runs UniFFI's binding generator; used by the Android build:
//   cargo run -p p2p-ffi --features bindgen --bin uniffi-bindgen -- generate --library <libpairline_core.so> --language kotlin --out-dir <dir>
fn main() {
    uniffi::uniffi_bindgen_main()
}
