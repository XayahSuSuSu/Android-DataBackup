//! All paths received over the network are relative to the user-selected root.
use anyhow::{bail, ensure, Context, Result};
use std::{
    fs::{self, Metadata},
    io::ErrorKind,
    os::windows::fs::MetadataExt,
    path::{Path, PathBuf},
};
use windows_sys::Win32::Storage::FileSystem::FILE_ATTRIBUTE_REPARSE_POINT;

pub fn is_link(meta: &Metadata) -> bool {
    meta.file_attributes() & FILE_ATTRIBUTE_REPARSE_POINT != 0
}

pub fn component(name: &str) -> Result<()> {
    ensure!(
        !name.is_empty()
            && !name.ends_with(['.', ' '])
            && !name.chars().any(|c| c < ' ' || r#"<>:"/\|?*"#.contains(c)),
        "文件名含有 Windows 不支持的字符"
    );
    let stem = name
        .split('.')
        .next()
        .unwrap()
        .trim_end()
        .to_ascii_uppercase();
    let numbered = stem
        .strip_prefix("LPT")
        .or_else(|| stem.strip_prefix("COM"));
    ensure!(
        !matches!(
            stem.as_str(),
            "CON" | "PRN" | "AUX" | "NUL" | "CONIN$" | "CONOUT$"
        ) && !numbered.is_some_and(|s| matches!(
            s,
            "0" | "1" | "2" | "3" | "4" | "5" | "6" | "7" | "8" | "9" | "¹" | "²" | "³"
        )),
        "禁止访问设备名"
    );
    Ok(())
}

/// HFX also uses a single leading slash for its virtual root. Never accept UNC,
/// drive-relative, alternate-stream, parent or reparse-point components.
pub fn resolve(root: &Path, virtual_path: &str) -> Result<PathBuf> {
    ensure!(
        virtual_path.len() <= 65536 && !virtual_path.starts_with("//"),
        "路径无效"
    );
    let mut target = root.to_path_buf();
    for part in virtual_path.split('/').filter(|p| !p.is_empty()) {
        component(part)?;
        target.push(part);
        match target.symlink_metadata() {
            Ok(meta) => ensure!(!is_link(&meta), "禁止访问链接或重解析点"),
            Err(e) if e.kind() == ErrorKind::NotFound => (),
            Err(e) => return Err(e.into()),
        }
    }
    Ok(target)
}

pub fn prepare(path: &Path) -> Result<PathBuf> {
    ensure!(path.is_absolute(), "请选择绝对路径");
    fs::create_dir_all(path).context("无法创建目录")?;
    let root = path.canonicalize().context("无法定位目录")?;
    if !root.is_dir() || root.parent().is_none() {
        bail!("请选择一个具体的文件夹，不能共享整个驱动器");
    }
    Ok(root)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn confines_virtual_paths() {
        let root = std::env::temp_dir().canonicalize().unwrap();
        for p in [
            "/../x",
            "foo/./a",
            "C:foo",
            "//host/path",
            r"\windows",
            "a/b::$DATA",
            "NUL.txt",
            "com1 .jpg",
            "lpt²",
            "foo. ",
            "a\0b",
            "abc/..",
        ] {
            assert!(resolve(&root, p).is_err(), "{p}");
        }
        assert_eq!(resolve(&root, "/").unwrap(), root);
        assert_eq!(
            resolve(&root, "/手机/一.txt").unwrap(),
            root.join("手机").join("一.txt")
        );
    }
}
