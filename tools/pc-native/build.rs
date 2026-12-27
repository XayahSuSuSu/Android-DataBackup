use std::{env, fs, path::PathBuf, process::Command};

fn main() {
    println!("cargo:rerun-if-changed=build.rs");
    println!("cargo:rerun-if-changed=assets/DataBackup.ico");
    println!("cargo:rerun-if-env-changed=RC");
    println!("cargo:rerun-if-env-changed=WINDRES");

    // Link one resource tree. Separate COFF resource objects can overwrite
    // each other with GNU ld, dropping either the icon or the DPI manifest.
    let out = PathBuf::from(env::var_os("OUT_DIR").unwrap());
    if env::var_os("CARGO_FEATURE_BUNDLED_ADB").is_some() {
        for key in [
            "DATABACKUP_ADB_DIR",
            "ANDROID_HOME",
            "ANDROID_SDK_ROOT",
            "LOCALAPPDATA",
        ] {
            println!("cargo:rerun-if-env-changed={key}");
        }
        let platform = env::var_os("DATABACKUP_ADB_DIR")
            .map(PathBuf::from)
            .or_else(|| {
                env::var_os("ANDROID_HOME")
                    .or_else(|| env::var_os("ANDROID_SDK_ROOT"))
                    .map(|p| PathBuf::from(p).join("platform-tools"))
            })
            .or_else(|| {
                env::var_os("LOCALAPPDATA")
                    .map(|p| PathBuf::from(p).join(r"Android\Sdk\platform-tools"))
            })
            .expect("Set DATABACKUP_ADB_DIR to the Windows SDK platform-tools directory");
        for name in ["adb.exe", "AdbWinApi.dll", "AdbWinUsbApi.dll", "NOTICE.txt"] {
            let src = platform.join(name);
            println!("cargo:rerun-if-changed={}", src.display());
            fs::copy(&src, out.join(name)).unwrap_or_else(|e| {
                panic!(
                    "Cannot bundle {}: {e}. Set DATABACKUP_ADB_DIR to Windows platform-tools.",
                    src.display()
                )
            });
        }
    }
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
