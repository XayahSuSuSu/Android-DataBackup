//! Native Windows UI. All controls and view state live on the message thread.
//! Worker actions are dispatched outside WndProc so modal Windows dialogs can
//! run their own message loops without borrowing the application recursively.
mod paint;
mod preview;

use crate::{
    browser::{Entry, MAX_PREVIEW},
    hfx::RouteSample,
    paths, Event, Request, Settings, Worker,
};
use anyhow::{ensure, Result};
use std::{
    cell::RefCell,
    ffi::OsString,
    mem::size_of,
    os::windows::ffi::OsStringExt,
    path::PathBuf,
    ptr::{null, null_mut},
    sync::atomic::Ordering,
    time::Instant,
};
use windows_sys::{
    core::w,
    Win32::{
        Foundation::*,
        Graphics::Gdi::*,
        Storage::FileSystem::*,
        System::{Com::*, LibraryLoader::GetModuleHandleW, Time::FileTimeToSystemTime},
        UI::{
            Controls::{Dialogs::*, *},
            HiDpi::*,
            Input::KeyboardAndMouse::*,
            Shell::*,
            WindowsAndMessaging::*,
        },
    },
};

const BACKUP: usize = 101;
const BROWSE: usize = 102;
const HOST: usize = 103;
const PORT: usize = 104;
const ROOT: usize = 105;
const FOLDER: usize = 106;
const OPEN: usize = 107;
const START: usize = 109;
const UP: usize = 110;
const REFRESH: usize = 111;
const VIEW: usize = 112;
const SAVE: usize = 113;
const FILES: usize = 114;
const LOG: usize = 115;
const ACTION: u32 = WM_APP + 1;
const CLOSE: usize = 120;
const LEFT: i32 = 314;

#[derive(Default)]
struct View {
    dpi: i32,
    fonts: [HFONT; 4],
    browsing: bool,
    running: bool,
    ready: bool,
    busy: bool,
    path: String,
    rows: Vec<Entry>,
    status: String,
    total: u64,
    speed: u64,
    routes: [RouteSample; 2],
    route_speeds: [u64; 2],
    icons: [i32; 2],
}

thread_local! { static VIEW_STATE:RefCell<View> = RefCell::new(View::default()); }
fn read<T>(f: impl FnOnce(&View) -> T) -> T {
    VIEW_STATE.with_borrow(f)
}
fn change<T>(f: impl FnOnce(&mut View) -> T) -> T {
    VIEW_STATE.with_borrow_mut(f)
}
fn px(n: i32) -> i32 {
    read(|v| (n * v.dpi + 48) / 96)
}
fn wide(s: &str) -> Vec<u16> {
    s.encode_utf16().chain(Some(0)).collect()
}
fn size(n: u64) -> String {
    if n < 1024 {
        return format!("{n} B");
    }
    let mut x = n as f64;
    for unit in ["KiB", "MiB", "GiB", "TiB", "PiB"] {
        x /= 1024.;
        if x < 1024. || unit == "PiB" {
            return format!("{x:.1} {unit}");
        }
    }
    unreachable!()
}
unsafe fn timestamp(ms: i64) -> String {
    if ms <= 0 {
        return "—".into();
    }
    let Some(t) = (ms as u64)
        .checked_add(11644473600000)
        .and_then(|n| n.checked_mul(10000))
    else {
        return "—".into();
    };
    let ft = FILETIME {
        dwLowDateTime: t as u32,
        dwHighDateTime: (t >> 32) as u32,
    };
    let mut local = FILETIME::default();
    let mut dt = SYSTEMTIME::default();
    if FileTimeToLocalFileTime(&ft, &mut local) == 0 || FileTimeToSystemTime(&local, &mut dt) == 0 {
        return "—".into();
    }
    format!(
        "{:04}-{:02}-{:02}  {:02}:{:02}",
        dt.wYear, dt.wMonth, dt.wDay, dt.wHour, dt.wMinute
    )
}
unsafe fn get(hwnd: HWND, id: usize) -> HWND {
    GetDlgItem(hwnd, id as i32)
}
unsafe fn text(hwnd: HWND) -> String {
    let mut buf = vec![0; GetWindowTextLengthW(hwnd) as usize + 1];
    let len = GetWindowTextW(hwnd, buf.as_mut_ptr(), buf.len() as i32);
    String::from_utf16_lossy(&buf[..len as usize])
}
unsafe fn set(hwnd: HWND, id: usize, value: &str) {
    SetWindowTextW(get(hwnd, id), wide(value).as_ptr());
}
unsafe fn enable(hwnd: HWND, id: usize, on: bool) {
    EnableWindow(get(hwnd, id), on as i32);
}
unsafe fn visible(hwnd: HWND, id: usize, on: bool) {
    ShowWindow(get(hwnd, id), if on { SW_SHOWNA } else { SW_HIDE });
}
unsafe fn redraw(hwnd: HWND) {
    InvalidateRect(hwnd, null(), 0);
}
unsafe fn status(hwnd: HWND, msg: impl Into<String>) {
    let msg = msg.into().replace(['\r', '\n', '\0'], " ");
    change(|v| v.status.clone_from(&msg));
    let log = get(hwnd, LOG);
    let mut now = SYSTEMTIME::default();
    windows_sys::Win32::System::SystemInformation::GetLocalTime(&mut now);
    let line = wide(&format!(
        "{:02}:{:02}:{:02}     {msg}",
        now.wHour, now.wMinute, now.wSecond
    ));
    if SendMessageW(log, LB_GETCOUNT, 0, 0) >= 250 {
        SendMessageW(log, LB_DELETESTRING, 0, 0);
    }
    let idx = SendMessageW(log, LB_ADDSTRING, 0, line.as_ptr() as isize);
    SendMessageW(log, LB_SETTOPINDEX, idx.max(0) as usize, 0);
    redraw(hwnd);
}
unsafe fn alert(hwnd: HWND, message: &str) {
    MessageBoxW(
        hwnd,
        wide(message).as_ptr(),
        w!("DataBackup"),
        MB_OK | MB_ICONINFORMATION,
    );
}

unsafe fn choose_folder(hwnd: HWND) -> Option<String> {
    let info = BROWSEINFOW {
        hwndOwner: hwnd,
        lpszTitle: w!("请选择电脑上的文件夹"),
        ulFlags: BIF_RETURNONLYFSDIRS | BIF_NEWDIALOGSTYLE | BIF_EDITBOX,
        ..Default::default()
    };
    let item = SHBrowseForFolderW(&info);
    if item.is_null() {
        return None;
    }
    let mut path = vec![0; 32768];
    let ok = SHGetPathFromIDListEx(item, path.as_mut_ptr(), path.len() as u32, 0);
    CoTaskMemFree(item.cast());
    (ok != 0).then(|| {
        String::from_utf16_lossy(&path[..path.iter().position(|x| *x == 0).unwrap_or(path.len())])
    })
}

unsafe fn save_dialog(hwnd: HWND, name: &str) -> Option<PathBuf> {
    let mut buf = vec![0; 32768];
    if paths::component(name).is_ok() {
        for (dst, c) in buf.iter_mut().take(255).zip(name.encode_utf16()) {
            *dst = c;
        }
    }
    let mut ofn = OPENFILENAMEW {
        lStructSize: size_of::<OPENFILENAMEW>() as u32,
        hwndOwner: hwnd,
        lpstrFile: buf.as_mut_ptr(),
        nMaxFile: buf.len() as u32,
        lpstrTitle: w!("保存手机文件 · 请选择新文件名"),
        lpstrFilter: w!("所有文件\0*.*\0"),
        Flags: OFN_PATHMUSTEXIST | OFN_NOCHANGEDIR | OFN_EXPLORER | OFN_HIDEREADONLY,
        ..Default::default()
    };
    if GetSaveFileNameW(&mut ofn) == 0 {
        return None;
    }
    let end = buf.iter().position(|x| *x == 0)?;
    let path = PathBuf::from(OsString::from_wide(&buf[..end]));
    if path.exists()
        || !path
            .file_name()
            .and_then(|s| s.to_str())
            .is_some_and(|s| paths::component(s).is_ok())
    {
        alert(hwnd, "文件已存在或名称无效。为避免覆盖，请使用新文件名。");
        return None;
    }
    Some(path)
}

unsafe fn create(hwnd: HWND, id: usize, class: *const u16, title: &str, style: u32) -> HWND {
    CreateWindowExW(
        0,
        class,
        wide(title).as_ptr(),
        WS_CHILD | WS_TABSTOP | style,
        0,
        0,
        1,
        1,
        hwnd,
        id as HMENU,
        GetModuleHandleW(null()),
        null(),
    )
}

unsafe fn setup(hwnd: HWND) {
    for (id, label) in [
        (BACKUP, "备份与恢复"),
        (BROWSE, "文件互览"),
        (FOLDER, "选择文件夹"),
        (OPEN, "打开目录"),
        (START, "开始接收"),
        (UP, "上一级"),
        (REFRESH, "刷新"),
        (VIEW, "打开"),
        (SAVE, "另存为"),
    ] {
        create(hwnd, id, w!("BUTTON"), label, BS_OWNERDRAW as u32);
    }
    for (id, initial, max) in [(HOST, "adb", 256), (PORT, "5740", 5), (ROOT, "", 32767)] {
        let extra = if id == PORT { ES_NUMBER } else { 0 };
        let edit = create(
            hwnd,
            id,
            w!("EDIT"),
            initial,
            (ES_AUTOHSCROLL | extra) as u32,
        );
        SendMessageW(edit, EM_SETLIMITTEXT, max, 0);
    }
    let list = create(
        hwnd,
        FILES,
        WC_LISTVIEWW,
        "",
        LVS_REPORT | LVS_SHOWSELALWAYS | LVS_SINGLESEL | LVS_OWNERDATA | LVS_SHAREIMAGELISTS,
    );
    SendMessageW(
        list,
        LVM_SETEXTENDEDLISTVIEWSTYLE,
        0,
        (LVS_EX_FULLROWSELECT | LVS_EX_DOUBLEBUFFER | LVS_EX_LABELTIP) as isize,
    );
    SetWindowTheme(list, w!("Explorer"), null());
    for (i, name) in ["名称", "大小", "修改时间"].into_iter().enumerate() {
        let mut title = wide(name);
        let column = LVCOLUMNW {
            mask: LVCF_WIDTH | LVCF_TEXT | LVCF_SUBITEM,
            cx: px(150),
            pszText: title.as_mut_ptr(),
            iSubItem: i as i32,
            ..Default::default()
        };
        SendMessageW(
            list,
            LVM_INSERTCOLUMNW,
            i,
            (&column as *const LVCOLUMNW) as isize,
        );
    }
    for (i, attr) in [FILE_ATTRIBUTE_NORMAL, FILE_ATTRIBUTE_DIRECTORY]
        .into_iter()
        .enumerate()
    {
        let mut info = SHFILEINFOW::default();
        let icons = SHGetFileInfoW(
            w!("item"),
            attr,
            &mut info,
            size_of::<SHFILEINFOW>() as u32,
            SHGFI_SYSICONINDEX | SHGFI_SMALLICON | SHGFI_USEFILEATTRIBUTES,
        );
        change(|v| v.icons[i] = info.iIcon);
        if icons != 0 {
            SendMessageW(list, LVM_SETIMAGELIST, LVSIL_SMALL as usize, icons as isize);
        }
    }
    create(
        hwnd,
        LOG,
        w!("LISTBOX"),
        "",
        WS_VSCROLL | WS_HSCROLL | (LBS_NOINTEGRALHEIGHT | LBS_NOSEL) as u32,
    );
    SendMessageW(get(hwnd, LOG), LB_SETHORIZONTALEXTENT, px(1600) as usize, 0);
    for id in [BACKUP, BROWSE, HOST, PORT, ROOT, FOLDER, OPEN, START] {
        visible(hwnd, id, true);
    }
    paint::fonts(hwnd, GetDpiForWindow(hwnd) as i32);
    layout(hwnd);
    SetTimer(hwnd, 1, 150, None);
}

unsafe fn layout(hwnd: HWND) {
    let mut r = RECT::default();
    GetClientRect(hwnd, &mut r);
    let (w, h) = read(|v| (r.right * 96 / v.dpi, r.bottom * 96 / v.dpi));
    let place = |id, x, y, a, b| {
        MoveWindow(get(hwnd, id), px(x), px(y), px(a), px(b), 1);
    };
    place(BACKUP, w - 278, 17, 128, 38);
    place(BROWSE, w - 146, 17, 120, 38);
    place(HOST, 34, 166, 154, 24);
    place(PORT, 219, 166, 62, 24);
    place(ROOT, 34, 251, 247, 24);
    place(FOLDER, 25, 294, 130, 35);
    place(OPEN, 163, 294, 126, 35);
    place(START, 25, 443, 264, 44);
    place(UP, w - 324, 92, 74, 34);
    place(REFRESH, w - 244, 92, 62, 34);
    place(VIEW, w - 176, 92, 62, 34);
    place(SAVE, w - 108, 92, 82, 34);
    place(FILES, LEFT + 25, 179, w - LEFT - 50, h - 246);
    place(LOG, LEFT + 29, 315, w - LEFT - 56, h - 382);
    let list = get(hwnd, FILES);
    for (col, width) in [(0, w - LEFT - 50 - 100 - 162 - 24), (1, 100), (2, 162)] {
        SendMessageW(list, LVM_SETCOLUMNWIDTH, col, px(width.max(100)) as isize);
    }
    redraw(hwnd);
}

unsafe fn controls(hwnd: HWND) {
    let (browse, running, ready, busy, up) =
        read(|v| (v.browsing, v.running, v.ready, v.busy, !v.path.is_empty()));
    for id in [BACKUP, BROWSE, HOST, PORT, ROOT, FOLDER] {
        enable(hwnd, id, !running);
    }
    for id in [UP, REFRESH, VIEW, SAVE] {
        visible(hwnd, id, browse);
        enable(hwnd, id, ready && !busy && (id != UP || up));
    }
    visible(hwnd, FILES, browse && ready);
    visible(hwnd, LOG, !browse);
    set(
        hwnd,
        START,
        if running {
            "停止连接"
        } else if browse {
            "连接手机"
        } else {
            "开始接收"
        },
    );
    for id in [BACKUP, BROWSE, START, UP, REFRESH, VIEW, SAVE] {
        redraw(get(hwnd, id));
    }
    redraw(hwnd);
}

fn selected_path(entry: &Entry, dir: &str) -> String {
    if dir.is_empty() {
        entry.name.clone()
    } else {
        format!("{dir}/{}", entry.name)
    }
}

struct App {
    hwnd: HWND,
    worker: Option<Worker>,
    last: Instant,
    previous: u64,
    roots: [String; 2],
    ports: [String; 2],
    closing: bool,
}
fn exe_dir() -> PathBuf {
    std::env::current_exe()
        .ok()
        .and_then(|p| p.parent().map(PathBuf::from))
        .or_else(|| std::env::current_dir().ok())
        .or_else(|| std::env::var_os("USERPROFILE").map(PathBuf::from))
        .unwrap_or_default()
}

fn prefs_path() -> Option<PathBuf> {
    std::env::current_exe()
        .ok()
        .map(|p| p.with_file_name("DataBackup-settings.ini"))
}

fn load_prefs(roots: &mut [String; 2], ports: &mut [String; 2]) -> Option<String> {
    let path = prefs_path()?;
    let meta = std::fs::symlink_metadata(&path).ok()?;
    if paths::is_link(&meta) || !meta.is_file() || meta.len() > 65536 {
        return None;
    }
    let text = std::fs::read_to_string(&path).ok()?;
    let mut host = None;
    for line in text.lines() {
        let Some((key, raw)) = line.split_once('=') else {
            continue;
        };
        let value = raw.trim();
        if value.is_empty() {
            continue;
        }
        match key.trim() {
            "host" => host = Some(value.to_owned()),
            "backup_root" => roots[0] = value.to_owned(),
            "browse_root" => roots[1] = value.to_owned(),
            "backup_port" => {
                if value.parse::<u16>().is_ok_and(|p| p > 0) {
                    ports[0] = value.to_owned();
                }
            }
            "browse_port" => {
                if value.parse::<u16>().is_ok_and(|p| p > 0) {
                    ports[1] = value.to_owned();
                }
            }
            _ => (),
        }
    }
    host
}

fn write_prefs(host: &str, roots: &[String; 2], ports: &[String; 2]) {
    let Some(path) = prefs_path() else { return };
    if let Ok(meta) = std::fs::symlink_metadata(&path) {
        if paths::is_link(&meta) {
            return;
        }
    }
    let clean = |s: &str| s.replace(['\r', '\n', '\0'], "");
    let body = format!(
        "host={}\nbackup_root={}\nbrowse_root={}\nbackup_port={}\nbrowse_port={}\n",
        clean(host.trim()),
        clean(roots[0].trim()),
        clean(roots[1].trim()),
        clean(ports[0].trim()),
        clean(ports[1].trim()),
    );
    let tmp = path.with_extension("ini.tmp");
    if std::fs::write(&tmp, body).is_ok() {
        if std::fs::rename(&tmp, &path).is_err() {
            let _ = std::fs::remove_file(&tmp);
            let _ = std::fs::write(&path, format!(
                "host={}\nbackup_root={}\nbrowse_root={}\nbackup_port={}\nbrowse_port={}\n",
                clean(host.trim()),
                clean(roots[0].trim()),
                clean(roots[1].trim()),
                clean(ports[0].trim()),
                clean(ports[1].trim()),
            ));
        }
    }
}

impl App {
    unsafe fn save_prefs(&mut self) {
        let h = self.hwnd;
        let idx = read(|v| v.browsing) as usize;
        let root = text(get(h, ROOT)).trim().trim_matches('"').to_owned();
        if !root.is_empty() {
            self.roots[idx] = root;
        }
        let port = text(get(h, PORT)).trim().to_owned();
        if port.parse::<u16>().is_ok_and(|p| p > 0) {
            self.ports[idx] = port;
        }
        let host = text(get(h, HOST));
        write_prefs(&host, &self.roots, &self.ports);
    }

    unsafe fn new(hwnd: HWND) -> Self {
        let base = exe_dir();
        let mut roots = ["BackupData", "DataBackup Share"]
            .map(|name| base.join(name).to_string_lossy().into_owned());
        let mut ports = ["5740".into(), "5741".into()];
        if let Some(saved_host) = load_prefs(&mut roots, &mut ports) {
            set(hwnd, HOST, &saved_host);
        }
        set(hwnd, PORT, &ports[0]);
        set(hwnd, ROOT, &roots[0]);
        controls(hwnd);
        status(hwnd, "就绪，默认备份目录已设为程序同级 BackupData（修改后自动记住）");
        Self {
            hwnd,
            worker: None,
            last: Instant::now(),
            previous: 0,
            roots,
            ports,
            closing: false,
        }
    }

    unsafe fn select_mode(&mut self, browsing: bool) {
        let h = self.hwnd;
        let old = read(|v| v.browsing) as usize;
        if self.worker.is_some() || old == browsing as usize {
            return;
        }
        self.save_prefs();
        set(h, ROOT, &self.roots[browsing as usize]);
        set(h, PORT, &self.ports[browsing as usize]);
        change(|v| {
            v.browsing = browsing;
            v.total = 0;
            v.speed = 0;
            v.routes = Default::default();
            v.route_speeds = [0; 2];
            v.rows.clear();
            v.path.clear();
        });
        controls(h);
        status(
            h,
            if browsing {
                "请在手机端打开「手机与电脑互览」，选择目录后开启文件互览"
            } else {
                "请在手机端选择双轨快传备份或恢复"
            },
        );
    }
    unsafe fn toggle(&mut self) -> Result<()> {
        let h = self.hwnd;
        if let Some(worker) = &self.worker {
            worker.session.stop();
            enable(h, START, false);
            status(h, "正在停止…");
            return Ok(());
        }
        let port = text(get(h, PORT)).parse::<u16>().unwrap_or(0);
        ensure!(port > 0, "请输入 1 至 65535 之间的端口号");
        let address = text(get(h, HOST)).trim().to_string();
        ensure!(!address.is_empty(), "请输入手机 IP 或 adb");
        let root = PathBuf::from(text(get(h, ROOT)).trim().trim_matches('"'));
        ensure!(
            root.is_absolute() && root.parent().is_some(),
            "请选择具体的文件夹，不能使用整盘根目录"
        );
        self.save_prefs();
        self.worker = Some(Worker::start(Settings {
            address,
            port,
            root,
            browsing: read(|v| v.browsing),
        }));
        self.last = Instant::now();
        self.previous = 0;
        change(|v| {
            v.running = true;
            v.busy = true;
            v.speed = 0;
            v.total = 0;
            v.routes = Default::default();
            v.route_speeds = [0; 2];
        });
        controls(h);
        status(h, "正在连接手机…");
        Ok(())
    }

    unsafe fn send(&self, req: Request) {
        if read(|v| v.ready && !v.busy)
            && self
                .worker
                .as_ref()
                .is_some_and(|w| w.commands.send(req).is_ok())
        {
            change(|v| v.busy = true);
            controls(self.hwnd);
            status(self.hwnd, "正在读取手机文件…");
        }
    }

    unsafe fn select(&self, save: bool) {
        let h = self.hwnd;
        if !read(|v| v.ready && !v.busy) {
            return;
        }
        let index = SendMessageW(
            get(h, FILES),
            LVM_GETNEXTITEM,
            usize::MAX,
            LVNI_SELECTED as isize,
        );
        let selected = read(|v| {
            v.rows.get(index as usize).map(|e| {
                (
                    selected_path(e, &v.path),
                    e.name.clone(),
                    e.directory,
                    e.size,
                )
            })
        });
        let Some((path, name, dir, bytes)) = selected else {
            status(h, "请先选择一个文件或文件夹");
            return;
        };
        if dir {
            if save {
                status(h, "请选择单个文件进行保存");
            } else {
                self.send(Request::List(path));
            }
        } else if !save && preview::supported(&name) && bytes <= MAX_PREVIEW {
            self.send(Request::Preview(path));
        } else if let Some(dest) = save_dialog(h, &name) {
            self.send(Request::Get(path, dest));
        }
    }

    unsafe fn action(&mut self, id: usize) {
        let h = self.hwnd;
        match id {
            BACKUP | BROWSE => self.select_mode(id == BROWSE),
            FOLDER => {
                if let Some(dir) = choose_folder(h) {
                    set(h, ROOT, &dir);
                    self.save_prefs();
                }
            }
            OPEN => {
                let dir = PathBuf::from(text(get(h, ROOT)).trim().trim_matches('"'));
                if !dir.is_dir() {
                    status(h, "目录尚未创建，开始连接时会自动创建");
                    return;
                }
                let path = wide(&dir.to_string_lossy());
                if ShellExecuteW(h, w!("open"), path.as_ptr(), null(), null(), SW_SHOWNORMAL)
                    as isize
                    <= 32
                {
                    status(h, "无法打开文件夹");
                }
            }
            START => {
                if let Err(e) = self.toggle() {
                    alert(h, &e.to_string());
                }
            }
            UP => self.send(Request::List(read(|v| {
                v.path
                    .rsplit_once('/')
                    .map_or(String::new(), |(p, _)| p.to_owned())
            }))),
            REFRESH => self.send(Request::List(read(|v| v.path.clone()))),
            VIEW | SAVE => self.select(id == SAVE),
            CLOSE => {
                self.save_prefs();
                self.closing = true;
                if let Some(w) = &self.worker {
                    w.session.stop();
                    EnableWindow(h, 0);
                    status(h, "正在关闭连接…");
                } else {
                    DestroyWindow(h);
                }
            }
            _ => (),
        }
    }

    unsafe fn tick(&mut self) {
        let h = self.hwnd;
        let Some(w) = &self.worker else {
            return;
        };
        let logs = std::mem::take(&mut *w.session.0.log.lock().unwrap());
        for msg in logs {
            status(h, msg);
        }
        let elapsed = self.last.elapsed().as_secs_f64();
        if elapsed >= 0.65 {
            let n = w.session.0.bytes.load(Ordering::Relaxed);
            let speed = ((n - self.previous) as f64 / elapsed) as u64;
            let routes = w.session.0.routes.samples();
            let rates = read(|v| {
                std::array::from_fn(|i| {
                    (routes[i].bytes.saturating_sub(v.routes[i].bytes) as f64 / elapsed) as u64
                })
            });
            if read(|v| {
                v.speed != speed || v.total != n || v.routes != routes || v.route_speeds != rates
            }) {
                change(|v| {
                    v.total = n;
                    v.speed = speed;
                    v.routes = routes;
                    v.route_speeds = rates;
                });
                redraw(h);
            }
            self.previous = n;
            self.last = Instant::now();
        }
        let Ok(event) = w.events.try_recv() else {
            return;
        };
        change(|v| v.busy = false);
        match event {
            Event::List(path, rows) => {
                let count = rows.len();
                change(|v| {
                    v.ready = true;
                    v.path = path;
                    v.rows = rows;
                });
                let list = get(h, FILES);
                SendMessageW(list, LVM_SETITEMCOUNT, 0, 0);
                SendMessageW(list, LVM_SETITEMCOUNT, count, 0);
                redraw(list);
                status(
                    h,
                    if count == 0 {
                        "此目录为空，或手机未选择共享文件夹".into()
                    } else {
                        format!("共 {count} 项    ·    双击文件夹进入，图片和文本可直接预览")
                    },
                );
            }
            Event::Preview(name, data) => {
                status(h, format!("已读取  {name}"));
                if let Err(e) = preview::show(h, &name, data) {
                    alert(h, &e.to_string());
                }
            }
            Event::Saved(dest) => status(h, format!("已保存到  {}", dest.display())),
            Event::Failed(e) => {
                change(|v| v.ready = true);
                status(h, format!("读取失败  {e}"));
            }
            Event::Ended(reason) => {
                let total = w.session.0.bytes.load(Ordering::Relaxed);
                let routes = w.session.0.routes.samples();
                self.worker = None;
                change(|v| {
                    v.running = false;
                    v.ready = false;
                    v.path.clear();
                    v.rows.clear();
                    v.speed = 0;
                    v.total = total;
                    v.routes = routes;
                    v.route_speeds = [0; 2];
                });
                SendMessageW(get(h, FILES), LVM_SETITEMCOUNT, 0, 0);
                enable(h, START, true);
                if self.closing {
                    DestroyWindow(h);
                    return;
                }
                status(h, reason);
            }
        }
        controls(h);
    }
}

unsafe fn display(info: &mut NMLVDISPINFOW) {
    let item = &mut info.item;
    read(|v| {
        let Some(row) = v.rows.get(item.iItem as usize) else {
            return;
        };
        if item.mask & LVIF_IMAGE != 0 {
            item.iImage = v.icons[row.directory as usize];
        }
        if item.mask & LVIF_TEXT == 0 || item.pszText.is_null() || item.cchTextMax < 1 {
            return;
        }
        let label = match item.iSubItem {
            0 => row.name.clone(),
            1 => {
                if row.directory {
                    "文件夹".into()
                } else {
                    size(row.size)
                }
            }
            _ => timestamp(row.modified),
        };
        let output = std::slice::from_raw_parts_mut(item.pszText, item.cchTextMax as usize);
        let mut n = 0;
        for c in label.encode_utf16().take(output.len() - 1) {
            output[n] = c;
            n += 1;
        }
        output[n] = 0;
    });
}

unsafe extern "system" fn window(hwnd: HWND, msg: u32, wp: WPARAM, lp: LPARAM) -> LRESULT {
    match msg {
        WM_SIZE => layout(hwnd),
        WM_GETMINMAXINFO => {
            let min = &mut *(lp as *mut MINMAXINFO);
            min.ptMinTrackSize = POINT {
                x: px(815),
                y: px(630),
            };
        }
        WM_DPICHANGED => {
            let r = &*(lp as *const RECT);
            paint::fonts(hwnd, (wp & 0xffff) as i32);
            SetWindowPos(
                hwnd,
                null_mut(),
                r.left,
                r.top,
                r.right - r.left,
                r.bottom - r.top,
                SWP_NOZORDER | SWP_NOACTIVATE,
            );
            layout(hwnd);
        }
        WM_ERASEBKGND => return 1,
        WM_PAINT => paint::main_window(hwnd),
        WM_DRAWITEM => {
            paint::button(&*(lp as *const DRAWITEMSTRUCT));
            return 1;
        }
        WM_CTLCOLOREDIT | WM_CTLCOLORLISTBOX => {
            SetTextColor(wp as HDC, paint::INK);
            SetBkColor(wp as HDC, 0xffffff);
            return GetStockObject(WHITE_BRUSH) as isize;
        }
        WM_COMMAND => {
            if wp >> 16 == BN_CLICKED as usize {
                PostMessageW(hwnd, ACTION, wp & 0xffff, 0);
            }
        }
        WM_NOTIFY => {
            let notification = &*(lp as *const NMHDR);
            if notification.idFrom == FILES {
                match notification.code {
                    LVN_GETDISPINFOW => display(&mut *(lp as *mut NMLVDISPINFOW)),
                    LVN_ITEMACTIVATE => {
                        PostMessageW(hwnd, ACTION, VIEW, 0);
                    }
                    LVN_KEYDOWN => {
                        let key = (*(lp as *const NMLVKEYDOWN)).wVKey;
                        if key == VK_BACK {
                            PostMessageW(hwnd, ACTION, UP, 0);
                        }
                    }
                    _ => (),
                }
            }
        }
        WM_CLOSE => {
            PostMessageW(hwnd, ACTION, CLOSE, 0);
        }
        WM_DESTROY => {
            KillTimer(hwnd, 1);
            PostQuitMessage(0);
        }
        _ => return DefWindowProcW(hwnd, msg, wp, lp),
    }
    0
}

#[test]
fn switching_hidden_native_controls_keeps_shares_and_ports_separate() {
    // The test owns a hidden parent window and never starts a network worker.
    unsafe {
        let com = CoInitializeEx(null(), COINIT_APARTMENTTHREADED as u32);
        InitCommonControlsEx(&INITCOMMONCONTROLSEX {
            dwSize: size_of::<INITCOMMONCONTROLSEX>() as u32,
            dwICC: ICC_LISTVIEW_CLASSES | ICC_STANDARD_CLASSES,
        });
        let hwnd = CreateWindowExW(
            0,
            w!("STATIC"),
            w!(""),
            WS_OVERLAPPEDWINDOW,
            0,
            0,
            1030,
            702,
            null_mut(),
            null_mut(),
            GetModuleHandleW(null()),
            null(),
        );
        assert!(!hwnd.is_null());
        setup(hwnd);
        let mut app = App::new(hwnd);
        let backup = text(get(hwnd, ROOT));
        assert_eq!(text(get(hwnd, HOST)), "adb");
        assert_eq!(text(get(hwnd, PORT)), "5740");
        app.select_mode(true);
        assert_ne!(text(get(hwnd, ROOT)), backup);
        assert_eq!(text(get(hwnd, PORT)), "5741");
        assert_eq!(text(get(hwnd, START)), "连接手机");
        assert!(!get(hwnd, FILES).is_null());
        let mut edit = null_mut();
        let mut count = 0;
        loop {
            edit = FindWindowExW(hwnd, edit, w!("EDIT"), null());
            if edit.is_null() {
                break;
            }
            count += 1;
        }
        assert_eq!(
            count, 3,
            "only address, port and directory should be editable"
        );
        app.select_mode(false);
        assert_eq!(text(get(hwnd, ROOT)), backup);
        assert_eq!(text(get(hwnd, PORT)), "5740");
        assert_eq!(text(get(hwnd, START)), "开始接收");
        DestroyWindow(hwnd);
        for f in read(|v| v.fonts) {
            DeleteObject(f);
        }
        change(|v| *v = View::default());
        if com >= 0 {
            CoUninitialize();
        }
    }
}

pub(super) fn run() {
    unsafe {
        let com = CoInitializeEx(null(), COINIT_APARTMENTTHREADED as u32);
        InitCommonControlsEx(&INITCOMMONCONTROLSEX {
            dwSize: size_of::<INITCOMMONCONTROLSEX>() as u32,
            dwICC: ICC_LISTVIEW_CLASSES | ICC_STANDARD_CLASSES,
        });
        let dpi = GetDpiForSystem().max(96) as i32;
        change(|v| v.dpi = dpi);
        let instance = GetModuleHandleW(null());
        let icon = paint::icon(instance);
        let wc = WNDCLASSW {
            lpfnWndProc: Some(window),
            hInstance: instance,
            lpszClassName: w!("DataBackup.Native"),
            hIcon: icon,
            hCursor: LoadCursorW(null_mut(), IDC_ARROW),
            ..Default::default()
        };
        RegisterClassW(&wc);
        let mut area = RECT::default();
        SystemParametersInfoW(SPI_GETWORKAREA, 0, (&mut area as *mut RECT).cast(), 0);
        let width = px(1030).min(area.right - area.left);
        let height = px(702).min(area.bottom - area.top);
        let hwnd = CreateWindowExW(
            0,
            wc.lpszClassName,
            w!("DataBackup  ·  手机备份与文件互览"),
            WS_OVERLAPPEDWINDOW | WS_CLIPCHILDREN,
            (area.left + area.right - width) / 2,
            (area.top + area.bottom - height) / 2,
            width,
            height,
            null_mut(),
            null_mut(),
            instance,
            null(),
        );
        if hwnd.is_null() {
            alert(null_mut(), "无法创建主窗口");
            return;
        }
        setup(hwnd);
        let mut app = App::new(hwnd);
        ShowWindow(hwnd, SW_SHOW);
        let mut msg = MSG::default();
        while GetMessageW(&mut msg, null_mut(), 0, 0) > 0 {
            if msg.hwnd == hwnd && msg.message == ACTION {
                app.action(msg.wParam);
                continue;
            }
            if msg.hwnd == hwnd && msg.message == WM_TIMER {
                app.tick();
                continue;
            }
            if msg.message == WM_KEYDOWN
                && msg.wParam == VK_F5 as usize
                && IsChild(hwnd, msg.hwnd) != 0
            {
                app.action(REFRESH);
                continue;
            }
            if msg.message == WM_KEYDOWN
                && msg.wParam == VK_TAB as usize
                && IsDialogMessageW(hwnd, &msg) != 0
            {
                continue;
            }
            TranslateMessage(&msg);
            DispatchMessageW(&msg);
        }
        if let Some(w) = app.worker {
            w.session.stop();
        }
        for f in read(|v| v.fonts) {
            DeleteObject(f);
        }
        DestroyIcon(icon);
        if com >= 0 {
            CoUninitialize();
        }
    }
}
