//! Resolve portable paths against the EXE directory, never the working directory.
use crate::paths;
use anyhow::{bail, ensure, Context, Result};
use std::{
    fs::{self, OpenOptions},
    io::{ErrorKind, Write},
    path::{Component, Path, PathBuf, Prefix},
};

const LIMIT: usize = 65536;
const NAME: &str = "DataBackup-settings.ini";

fn parse_root(base: &Path, raw: &str) -> Result<PathBuf> {
    let raw = raw.trim();
    let value = raw
        .strip_prefix('"')
        .and_then(|inner| inner.strip_suffix('"'))
        .unwrap_or(raw);
    let path = if value.starts_with(r".\") || value.starts_with("./") {
        let mut path = base.to_owned();
        for part in Path::new(value).components().skip(1) {
            let Component::Normal(name) = part else {
                bail!("相对路径不能包含上级目录或盘符");
            };
            paths::component(&name.to_string_lossy())?;
            path.push(name);
        }
        ensure!(path != base, "请指定程序目录下的子文件夹");
        path
    } else {
        PathBuf::from(value)
    };
    ensure!(
        path.is_absolute() && path.parent().is_some(),
        r"请选择具体的文件夹，或输入 .\BackupData 形式的相对路径"
    );
    for part in path.components() {
        match part {
            Component::Prefix(prefix) => match prefix.kind() {
                Prefix::Disk(_) | Prefix::VerbatimDisk(_) => (),
                Prefix::UNC(server, share) | Prefix::VerbatimUNC(server, share) => {
                    paths::component(&server.to_string_lossy())?;
                    paths::component(&share.to_string_lossy())?;
                }
                _ => bail!("不支持设备路径"),
            },
            Component::RootDir => (),
            Component::Normal(name) => paths::component(&name.to_string_lossy())?,
            _ => bail!("请选择完整路径，不能包含上级目录"),
        }
    }
    Ok(path)
}

fn valid_port(value: &str) -> bool {
    value.len() <= 5
        && value.bytes().all(|b| b.is_ascii_digit())
        && value.parse::<u16>().is_ok_and(|p| p > 0)
}

pub(super) struct Preferences {
    file: PathBuf,
    defaults: [String; 2],
    pub(super) roots: [String; 2],
    pub(super) ports: [String; 2],
    pub(super) host: String,
    last_saved: String,
}

impl Preferences {
    pub(super) fn resolve(&self, raw: &str) -> Result<PathBuf> {
        parse_root(self.file.parent().unwrap(), raw)
    }

    pub(super) fn portable_root(&self, mode: usize) -> String {
        let path = Path::new(&self.roots[mode]);
        match path.strip_prefix(self.file.parent().unwrap()) {
            Ok(relative) if !relative.as_os_str().is_empty() => {
                format!(r".\{}", relative.display())
            }
            _ => self.roots[mode].clone(),
        }
    }

    pub(super) fn new(base: &Path) -> Self {
        let defaults = ["BackupData", "DataBackup Share"]
            .map(|dir| base.join(dir).to_string_lossy().into_owned());
        let mut prefs = Self {
            file: base.join(NAME),
            roots: defaults.clone(),
            defaults,
            ports: ["5740".into(), "5741".into()],
            host: "adb".into(),
            last_saved: String::new(),
        };
        prefs.last_saved = prefs.encode();
        prefs
    }

    fn check_file(&self) -> Result<bool> {
        match self.file.symlink_metadata() {
            Ok(meta) => {
                ensure!(
                    meta.is_file() && !paths::is_link(&meta),
                    "设置文件不是普通文件"
                );
                ensure!(meta.len() <= LIMIT as u64, "设置文件过大");
                Ok(true)
            }
            Err(e) if e.kind() == ErrorKind::NotFound => Ok(false),
            Err(e) => Err(e.into()),
        }
    }

    pub(super) fn load(&mut self) -> Result<()> {
        if !self.check_file()? {
            return Ok(());
        }
        let body = fs::read_to_string(&self.file)?;
        self.last_saved = body.clone();
        let mut invalid_root = false;
        for line in body.trim_start_matches('\u{feff}').lines() {
            let Some((key, value)) = line.split_once('=') else {
                continue;
            };
            let value = value.trim();
            let key = key.trim();
            match key {
                "host" if !value.is_empty() && value.len() <= 256 && !value.contains('\0') => {
                    self.host = value.into();
                }
                "backup_root" | "browse_root" if !value.is_empty() => {
                    // Accept legacy absolute paths even while their drive is offline.
                    if let Ok(path) = self.resolve(value) {
                        self.roots[(key == "browse_root") as usize] =
                            path.to_string_lossy().into_owned();
                    } else {
                        invalid_root = true;
                    }
                }
                "backup_port" | "browse_port" if valid_port(value) => {
                    self.ports[(key == "browse_port") as usize] = value.into();
                }
                _ => (),
            }
        }
        ensure!(!invalid_root, "已忽略无效目录，请核对当前路径");
        Ok(())
    }

    pub(super) fn update(&mut self, mode: usize, host: &str, port: &str, root: &str) {
        let host = host.trim();
        if !host.is_empty() && !host.contains(['\r', '\n', '\0']) {
            self.host = host.to_owned();
        }
        if valid_port(port.trim()) {
            self.ports[mode] = port.trim().into();
        }
        if root != self.roots[mode] {
            if let Ok(path) = self.resolve(root) {
                // A partially typed path must not replace a usable directory. New
                // folders are accepted after the worker has created them.
                if path == Path::new(&self.defaults[mode]) || path.is_dir() {
                    self.roots[mode] = path.to_string_lossy().into_owned();
                }
            }
        }
    }

    fn encode(&self) -> String {
        format!(
            "host={}\nbackup_root={}\nbrowse_root={}\nbackup_port={}\nbrowse_port={}\n",
            self.host,
            self.portable_root(0),
            self.portable_root(1),
            self.ports[0],
            self.ports[1],
        )
    }

    pub(super) fn save(&mut self) -> Result<()> {
        let body = self.encode();
        if body == self.last_saved {
            return Ok(());
        }
        ensure!(body.len() <= LIMIT, "目录或地址过长，设置无法保存");
        self.check_file()?;
        let id = getrandom::u64().map_err(|_| anyhow::anyhow!("无法生成临时文件名"))?;
        let tmp = self.file.with_extension(format!("ini.{id:016x}.tmp"));
        let mut file = OpenOptions::new()
            .write(true)
            .create_new(true)
            .open(&tmp)
            .context("无法在程序目录创建临时设置文件")?;
        let result = (|| -> Result<()> {
            file.write_all(body.as_bytes())?;
            file.sync_all()?;
            drop(file);
            fs::rename(&tmp, &self.file).context("无法替换设置文件")?;
            Ok(())
        })();
        if let Err(err) = result {
            let _ = fs::remove_file(&tmp);
            return Err(err);
        }
        self.last_saved = body;
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rejects_incomplete_and_device_paths() {
        let base = Path::new(r"D:\工具");
        for path in [
            r"D:\",
            r"D:folder",
            r"..\backup",
            r".\..\backup",
            r".\NUL",
            r".\C:\backup",
            r".\",
            r".\dir\..\outside",
            r"D:\ok\..\other",
            r"D:\NUL",
            r"D:\foo.",
            r"D:\a|b",
            r"\\.\PhysicalDrive0",
        ] {
            assert!(parse_root(base, path).is_err(), "{path}");
        }
        assert_eq!(
            parse_root(base, r#""D:\手机 数据\备份""#).unwrap(),
            Path::new(r"D:\手机 数据\备份")
        );
        assert!(parse_root(base, r"\\server\share\folder").is_ok());
        assert_eq!(
            parse_root(base, r".\手机 数据\备份").unwrap(),
            base.join(r"手机 数据\备份")
        );
    }

    #[test]
    fn relocated_default_creates_backups_under_new_exe_directory() -> Result<()> {
        let dir = std::env::temp_dir().join(format!("db-move-{:016x}", getrandom::u64().unwrap()));
        let moved = dir.join("新电脑 数据");
        fs::create_dir_all(&moved)?;
        let mut original = Preferences::new(&dir);
        original.update(0, "adb", "5888", r".\BackupData");
        original.save()?;
        let mut prefs = Preferences::new(&moved);
        fs::rename(&original.file, &prefs.file)?;
        prefs.load()?;
        let root = paths::prepare(&prefs.resolve(&prefs.portable_root(0))?)?;
        let file = paths::resolve(&root, "/sample.tar")?;
        fs::write(&file, b"portable")?;
        assert_eq!(fs::read(moved.join(r"BackupData\sample.tar"))?, b"portable");
        assert!(!dir.join("BackupData").exists());
        fs::remove_file(file)?;
        fs::remove_dir(root)?;
        fs::remove_file(prefs.file)?;
        fs::remove_dir(moved)?;
        fs::remove_dir(dir)?;
        Ok(())
    }

    #[test]
    fn portable_defaults_and_explicit_roots_survive_relocation() -> Result<()> {
        let dir = std::env::temp_dir().join(format!("db-pref-{:016x}", getrandom::u64().unwrap()));
        fs::create_dir(&dir)?;
        let moved = dir.join("new");
        let custom = dir.join("个人=备份");
        fs::create_dir(&moved)?;
        fs::create_dir(&custom)?;
        let mut prefs = Preferences::new(&dir);
        fs::write(
            &prefs.file,
            format!(
                "backup_root={}\nbrowse_root={}\n",
                prefs.roots[0], prefs.roots[1]
            ),
        )?;
        prefs.load()?;
        prefs.save()?;
        assert!(fs::read_to_string(&prefs.file)?
            .contains("backup_root=.\\BackupData\nbrowse_root=.\\DataBackup Share\n"));
        prefs.update(0, "adb", "5840", custom.to_str().unwrap());
        prefs.save()?;
        prefs.update(0, "adb", "0", dir.join("unfinished").to_str().unwrap());
        prefs.update(0, "adb", "0", dir.join(NAME).to_str().unwrap());
        prefs.save()?;
        let mut after = Preferences::new(&moved);
        fs::rename(&prefs.file, &after.file)?;
        after.load()?;
        assert_eq!(Path::new(&after.roots[0]), moved.join("个人=备份"));
        assert_eq!(Path::new(&after.roots[1]), moved.join("DataBackup Share"));
        assert_eq!(after.ports, ["5840", "5741"]);
        after.update(0, "adb", "5840", custom.to_str().unwrap());
        after.save()?;
        let mut again = Preferences::new(&moved);
        again.load()?;
        assert_eq!(Path::new(&again.roots[0]), custom);
        fs::remove_file(after.file)?;
        fs::remove_dir(custom)?;
        fs::remove_dir(moved)?;
        fs::remove_dir(dir)?;
        Ok(())
    }
}
