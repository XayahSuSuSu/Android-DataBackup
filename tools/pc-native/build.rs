fn main() {
    let manifest = embed_manifest::new_manifest("DataBackup.PC");
    embed_manifest::embed_manifest(manifest).expect("embed the Windows application manifest");
    println!("cargo:rerun-if-changed=build.rs");
}
