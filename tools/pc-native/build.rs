use std::{env, fs, path::PathBuf, process::Command};

fn main() {
    println!("cargo:rerun-if-changed=build.rs");
    println!("cargo:rerun-if-changed=assets/DataBackup.ico");
    println!("cargo:rerun-if-env-changed=RC");
    println!("cargo:rerun-if-env-changed=WINDRES");

    // Link one resource tree. Separate COFF resource objects can overwrite
    // each other with GNU ld, dropping either the icon or the DPI manifest.
    let out = PathBuf::from(env::var_os("OUT_DIR").unwrap());
    let manifest = embed_manifest::new_manifest("DataBackup.PC");
    fs::write(out.join("DataBackup.manifest"), manifest.to_string()).unwrap();
    fs::copy("assets/DataBackup.ico", out.join("DataBackup.ico")).unwrap();
    fs::write(
        out.join("DataBackup.rc"),
        "1 24 \"DataBackup.manifest\"\n101 ICON \"DataBackup.ico\"\n",
    )
    .unwrap();

    let (mut compiler, object) = if env::var("CARGO_CFG_TARGET_ENV").unwrap() == "msvc" {
        let mut rc = Command::new(env::var_os("RC").unwrap_or_else(|| "rc.exe".into()));
        rc.args(["/nologo", "/fo", "DataBackup.res", "DataBackup.rc"]);
        println!("cargo:rustc-link-arg=/MANIFEST:NO");
        (rc, "DataBackup.res")
    } else {
        let mut rc = Command::new(env::var_os("WINDRES").unwrap_or_else(|| "windres".into()));
        rc.args(["-O", "coff", "-i", "DataBackup.rc", "-o", "DataBackup.o"]);
        (rc, "DataBackup.o")
    };
    let status = compiler.current_dir(&out).status().expect(
        "Windows resources require rc.exe (MSVC) or windres (GNU). Set RC or WINDRES to its path.",
    );
    assert!(status.success(), "failed to compile DataBackup.rc");
    println!("cargo:rustc-link-arg={}", out.join(object).display());
}
