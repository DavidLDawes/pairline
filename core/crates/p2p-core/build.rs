// SPDX-License-Identifier: MPL-2.0
//
// Compiles ../../../proto/*.proto with protox (pure Rust), so no `protoc`
// binary is needed on developer machines or CI.

use std::path::PathBuf;

fn main() -> Result<(), Box<dyn std::error::Error>> {
    let proto_dir = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../../../proto");
    let envelope = proto_dir.join("envelope.proto");
    println!("cargo:rerun-if-changed={}", envelope.display());

    let file_descriptors = protox::compile([&envelope], [&proto_dir])?;
    prost_build::Config::new().compile_fds(file_descriptors)?;
    Ok(())
}
