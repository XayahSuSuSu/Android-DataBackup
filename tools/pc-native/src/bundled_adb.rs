//! The Windows loader needs real files for ADB and its two companion DLLs.
//! Keep these separate from both the portable EXE and user backup data.
use crate::paths;
use anyhow::{ensure, Context, Result};
use std::{
    env,
    fs::{self, OpenOptions},
    io::{ErrorKind, Write},
    path::{Path, PathBuf},
    process::Command,
    sync::OnceLock,
};

const FILES: &[(&str, &[u8])] = &[
    (
        "adb.exe",
        include_bytes!(concat!(env!("OUT_DIR"), "/adb.exe")),
    ),
    (
        "AdbWinApi.dll",
        include_bytes!(concat!(env!("OUT_DIR"), "/AdbWinApi.dll")),
    ),
    (
        "AdbWinUsbApi.dll",
        include_bytes!(concat!(env!("OUT_DIR"), "/AdbWinUsbApi.dll")),
    ),
    (
        "NOTICE.txt",
        include_bytes!(concat!(env!("OUT_DIR"), "/NOTICE.txt")),
    ),
];

fn matches_file(path: &Path, data: &[u8]) -> Result<bool> {
    match path.symlink_metadata() {
        Ok(meta) => {
            ensure!(meta.is_file() && !paths::is_link(&meta), "ADB 缓存文件无效");
            Ok(meta.len() == data.len() as u64 && fs::read(path)? == data)
        }
        Err(err) if err.kind() == ErrorKind::NotFound => Ok(false),
        Err(err) => Err(err.into()),
    }
}

fn unpack(base: &Path) -> Result<PathBuf> {
    ensure!(base.is_absolute(), "需要绝对缓存路径");
    // The checksum only separates releases. Verify every byte before reuse.
    let mut version = crc32fast::Hasher::new();
    for (_, data) in FILES {
        version.update(data);
    }
    let parent = base.join("DataBackup");
    let dir = parent.join(format!("platform-tools-{:08x}", version.finalize()));
    for path in [&parent, &dir] {
        fs::create_dir_all(path)?;
        let meta = path.symlink_metadata()?;
        ensure!(meta.is_dir() && !paths::is_link(&meta), "ADB 缓存目录无效");
    }
    for &(name, data) in FILES {
        let path = dir.join(name);
        if matches_file(&path, data)? {
            continue;
        }
        // A second receiver may be extracting the same version concurrently.
        let id = getrandom::u64().map_err(|_| anyhow::anyhow!("无法生成缓存文件名"))?;
        let tmp = dir.join(format!("{name}.{id:016x}.tmp"));
        let mut file = OpenOptions::new().write(true).create_new(true).open(&tmp)?;
        let written = file.write_all(data);
        drop(file);
        if let Err(err) = written.and_then(|()| fs::rename(&tmp, &path)) {
            let _ = fs::remove_file(&tmp);
            if !matches_file(&path, data)? {
                return Err(err).with_context(|| format!("无法安装内置 {name}"));
            }
        }
        ensure!(matches_file(&path, data)?, "内置 {name} 校验失败");
    }
    Ok(dir)
}

pub(super) fn command() -> Result<Command> {
    static DIR: OnceLock<PathBuf> = OnceLock::new();
    let dir = match DIR.get() {
        Some(dir) => dir,
        None => {
            let base = env::var_os("LOCALAPPDATA").context("找不到 LOCALAPPDATA")?;
            let ready = unpack(Path::new(&base))?;
            DIR.get_or_init(|| ready)
        }
    };
    let mut cmd = Command::new(dir.join("adb.exe"));
    cmd.current_dir(dir);
    Ok(cmd)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn adb_runs_without_path_and_repairs_incomplete_cache() -> Result<()> {
        let base = env::temp_dir().join(format!("db 缓存 {:016x}", getrandom::u64().unwrap()));
        let dir = unpack(&base)?;
        fs::write(dir.join("AdbWinApi.dll"), b"incomplete")?;
        fs::remove_file(dir.join("AdbWinUsbApi.dll"))?;
        assert_eq!(unpack(&base)?, dir);
        for &(name, data) in FILES {
            assert!(matches_file(&dir.join(name), data)?);
        }
        let output = Command::new(dir.join("adb.exe"))
            .env("PATH", "")
            .current_dir(&base)
            .arg("version")
            .output()?;
        assert!(output.status.success());
        assert!(String::from_utf8_lossy(&output.stdout).contains("Android Debug Bridge"));
        for &(name, _) in FILES {
            fs::remove_file(dir.join(name))?;
        }
        fs::remove_dir(dir)?;
        fs::remove_dir(base.join("DataBackup"))?;
        fs::remove_dir(base)?;
        Ok(())
    }
}
