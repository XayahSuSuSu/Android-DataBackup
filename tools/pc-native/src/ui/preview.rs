//! Owned, modeless previews. No file association, shell execution or temporary file.
use anyhow::{bail, ensure, Result};
use std::{
    ffi::c_void,
    mem::size_of,
    ptr::{null, null_mut},
};
use windows_sys::{
    core::w,
    Win32::{
        Foundation::*,
        Graphics::{Gdi::*, GdiPlus as gp},
        System::LibraryLoader::GetModuleHandleW,
        UI::{
            Controls::{EM_SETLIMITTEXT, EM_SETMARGINS, EM_SETSEL},
            HiDpi::{GetDpiForWindow, GetSystemMetricsForDpi},
            Input::KeyboardAndMouse::{GetKeyState, SetFocus, VK_A, VK_CONTROL, VK_ESCAPE},
            Shell::{
                DefSubclassProc, IUnknown_AtomicRelease, RemoveWindowSubclass, SHCreateMemStream,
                SetWindowSubclass,
            },
            WindowsAndMessaging::*,
        },
    },
};

const TEXT_LIMIT: usize = 2 << 20;
const PIXEL_LIMIT: u64 = 32_000_000;

fn extension(name: &str) -> String {
    name.rsplit_once('.')
        .map(|(_, ext)| ext.to_ascii_lowercase())
        .unwrap_or_default()
}

fn picture(ext: &str) -> bool {
    matches!(ext, "png" | "jpg" | "jpeg" | "gif" | "bmp")
}

pub(super) fn supported(name: &str) -> bool {
    let ext = extension(name);
    picture(&ext)
        || matches!(
            ext.as_str(),
            "txt"
                | "md"
                | "log"
                | "csv"
                | "tsv"
                | "json"
                | "jsonl"
                | "xml"
                | "ini"
                | "cfg"
                | "conf"
                | "toml"
                | "yaml"
                | "yml"
                | "srt"
                | "lrc"
                | "html"
                | "css"
                | "js"
                | "kt"
                | "java"
                | "py"
                | "rs"
                | "c"
                | "cpp"
                | "h"
        )
}

fn text_content(bytes: &[u8]) -> Result<Vec<u16>> {
    let truncated = bytes.len() > TEXT_LIMIT;
    let prefix = &bytes[..bytes.len().min(TEXT_LIMIT)];
    let text = match std::str::from_utf8(prefix) {
        Ok(s) => s,
        Err(e) if truncated && e.error_len().is_none() => {
            std::str::from_utf8(&prefix[..e.valid_up_to()])?
        }
        Err(_) => bail!("仅支持 UTF-8 文本预览，请另存后查看"),
    };
    ensure!(!text.contains('\0'), "文件包含二进制内容，请另存后查看");
    let mut wide = Vec::with_capacity(text.len() + 1);
    let mut previous = 0;
    for c in text.trim_start_matches('\u{feff}').encode_utf16() {
        if c == 10 && previous != 13 {
            wide.push(13);
        }
        wide.push(c);
        previous = c;
    }
    if truncated {
        wide.extend("\r\n\r\n…… 仅预览前 2 MiB，完整内容请另存查看。".encode_utf16());
    }
    wide.push(0);
    Ok(wide)
}

// Check the encoded dimensions *before* invoking a decoder. In particular, do
// not let an EMF/WMF disguised as a supported raster type reach GDI+.
fn dimensions(data: &[u8]) -> Option<(u32, u32)> {
    let le16 = |at| Some(u16::from_le_bytes(data.get(at..at + 2)?.try_into().ok()?) as u32);
    let le32 = |at| Some(u32::from_le_bytes(data.get(at..at + 4)?.try_into().ok()?));
    let be16 = |at| Some(u16::from_be_bytes(data.get(at..at + 2)?.try_into().ok()?) as u32);
    if data.starts_with(b"\x89PNG\r\n\x1a\n\0\0\0\rIHDR") {
        return Some((le32(16)?.swap_bytes(), le32(20)?.swap_bytes()));
    }
    if data.starts_with(b"GIF87a") || data.starts_with(b"GIF89a") {
        return Some((le16(6)?, le16(8)?));
    }
    if data.starts_with(b"BM") {
        return match le32(14)? {
            12 => Some((le16(18)?, le16(20)?)),
            40 | 52 | 56 | 108 | 124 if matches!(le32(30)?, 0..=3 | 6) => {
                Some((le32(18)?, (le32(22)? as i32).unsigned_abs()))
            }
            _ => None,
        };
    }
    if data.starts_with(&[0xff, 0xd8]) {
        let mut offset = 2;
        while *data.get(offset)? == 0xff {
            while *data.get(offset)? == 0xff {
                offset += 1;
            }
            let marker = *data.get(offset)?;
            offset += 1;
            if marker == 0xda || marker == 0xd9 {
                return None;
            }
            let length = be16(offset)? as usize;
            if length < 2 || offset + length > data.len() {
                return None;
            }
            if matches!(marker, 0xc0..=0xc3 | 0xc5..=0xc7 | 0xc9..=0xcb | 0xcd..=0xcf)
                && length >= 8
            {
                return Some((be16(offset + 5)?, be16(offset + 3)?));
            }
            offset += length;
        }
    }
    None
}

struct Picture {
    token: usize,
    stream: *mut c_void,
    image: *mut gp::GpImage,
    width: u32,
    height: u32,
}

impl Drop for Picture {
    fn drop(&mut self) {
        unsafe {
            // GDI+ may access its source stream until the image is disposed.
            if !self.image.is_null() {
                gp::GdipDisposeImage(self.image);
            }
            if !self.stream.is_null() {
                IUnknown_AtomicRelease(&mut self.stream);
            }
            gp::GdiplusShutdown(self.token);
        }
    }
}

impl Picture {
    unsafe fn load(data: &[u8]) -> Result<Self> {
        let Some((w, h)) = dimensions(data) else {
            bail!("不支持的图片格式或文件已损坏");
        };
        ensure!(
            (1..=16384).contains(&w)
                && (1..=16384).contains(&h)
                && w as u64 * h as u64 <= PIXEL_LIMIT,
            "图片尺寸超过预览限制，请另存后查看"
        );
        let args = gp::GdiplusStartupInput {
            GdiplusVersion: 1,
            SuppressExternalCodecs: 1,
            ..Default::default()
        };
        let mut token = 0;
        ensure!(
            gp::GdiplusStartup(&mut token, &args, null_mut()) == gp::Ok,
            "无法启动 GDI+"
        );
        let mut p = Self {
            token,
            stream: SHCreateMemStream(data.as_ptr(), data.len() as u32),
            image: null_mut(),
            width: 0,
            height: 0,
        };
        ensure!(
            !p.stream.is_null()
                && gp::GdipLoadImageFromStream(p.stream, &mut p.image) == gp::Ok
                && gp::GdipGetImageWidth(p.image, &mut p.width) == gp::Ok
                && gp::GdipGetImageHeight(p.image, &mut p.height) == gp::Ok
                && (w, h) == (p.width, p.height),
            "无法读取图片，请检查文件"
        );
        Ok(p)
    }

    unsafe fn paint(&self, dc: HDC, rect: RECT) {
        let mut graphics = null_mut();
        if gp::GdipCreateFromHDC(dc, &mut graphics) != gp::Ok {
            return;
        }
        gp::GdipGraphicsClear(graphics, 0xfff4f6f9);
        let scale = (rect.right as f64 / self.width as f64)
            .min(rect.bottom as f64 / self.height as f64)
            .min(1.0);
        let w = (scale * self.width as f64).round().max(1.0) as i32;
        let h = (scale * self.height as f64).round().max(1.0) as i32;
        gp::GdipSetInterpolationMode(graphics, gp::InterpolationModeBilinear);
        gp::GdipSetPixelOffsetMode(graphics, gp::PixelOffsetModeHalf);
        gp::GdipDrawImageRectI(
            graphics,
            self.image,
            (rect.right - w) / 2,
            (rect.bottom - h) / 2,
            w,
            h,
        );
        gp::GdipDeleteGraphics(graphics);
    }
}

struct Viewer {
    image: Option<Picture>,
    edit: HWND,
    font: HFONT,
}

impl Drop for Viewer {
    fn drop(&mut self) {
        if !self.font.is_null() {
            unsafe {
                DeleteObject(self.font);
            }
        }
    }
}

unsafe extern "system" fn edit_proc(
    hwnd: HWND,
    msg: u32,
    wp: WPARAM,
    lp: LPARAM,
    id: usize,
    _: usize,
) -> LRESULT {
    if msg == WM_KEYDOWN {
        if wp == VK_ESCAPE as usize {
            PostMessageW(GetParent(hwnd), WM_CLOSE, 0, 0);
            return 0;
        }
        if wp == VK_A as usize && GetKeyState(VK_CONTROL as i32) < 0 {
            SendMessageW(hwnd, EM_SETSEL, 0, -1);
            return 0;
        }
    }
    if msg == WM_NCDESTROY {
        RemoveWindowSubclass(hwnd, Some(edit_proc), id);
    }
    DefSubclassProc(hwnd, msg, wp, lp)
}

unsafe extern "system" fn window_proc(hwnd: HWND, msg: u32, wp: WPARAM, lp: LPARAM) -> LRESULT {
    let state = GetWindowLongPtrW(hwnd, GWLP_USERDATA) as *mut Viewer;
    if state.is_null() {
        return DefWindowProcW(hwnd, msg, wp, lp);
    }
    let edit = (*state).edit;
    match msg {
        WM_NCDESTROY => {
            SetWindowLongPtrW(hwnd, GWLP_USERDATA, 0);
            drop(Box::from_raw(state));
        }
        WM_PAINT if edit.is_null() => {
            let mut paint = PAINTSTRUCT::default();
            let mut rect = RECT::default();
            let dc = BeginPaint(hwnd, &mut paint);
            GetClientRect(hwnd, &mut rect);
            if let Some(image) = &(*state).image {
                image.paint(dc, rect);
            }
            EndPaint(hwnd, &paint);
            return 0;
        }
        WM_ERASEBKGND => return 1,
        WM_KEYDOWN if wp == VK_ESCAPE as usize => {
            PostMessageW(hwnd, WM_CLOSE, 0, 0);
            return 0;
        }
        WM_SETFOCUS if !edit.is_null() => {
            SetFocus(edit);
            return 0;
        }
        WM_SIZE if !edit.is_null() => {
            let mut r = RECT::default();
            GetClientRect(hwnd, &mut r);
            MoveWindow(edit, 0, 0, r.right, r.bottom, 1);
            return 0;
        }
        WM_DPICHANGED => {
            let r = *(lp as *const RECT);
            SetWindowPos(
                hwnd,
                null_mut(),
                r.left,
                r.top,
                r.right - r.left,
                r.bottom - r.top,
                SWP_NOZORDER | SWP_NOACTIVATE,
            );
            return 0;
        }
        _ => (),
    }
    DefWindowProcW(hwnd, msg, wp, lp)
}

/// Called on the main STA thread. The main message loop dispatches this owned
/// window as well; destroying the owner also tears down all open previews.
pub(super) unsafe fn show(parent: HWND, name: &str, bytes: Vec<u8>) -> Result<()> {
    ensure!(
        supported(name) && bytes.len() <= 16 << 20,
        "该文件不支持预览，请另存后查看"
    );
    let (image, text) = if picture(&extension(name)) {
        (Some(Picture::load(&bytes)?), None)
    } else {
        (None, Some(text_content(&bytes)?))
    };
    let mut state = Box::new(Viewer {
        image,
        edit: null_mut(),
        font: null_mut(),
    });
    let instance = GetModuleHandleW(null());
    let dpi = GetDpiForWindow(parent).max(96) as i32;
    let class = WNDCLASSEXW {
        cbSize: size_of::<WNDCLASSEXW>() as u32,
        lpfnWndProc: Some(window_proc),
        hInstance: instance,
        style: CS_HREDRAW | CS_VREDRAW,
        lpszClassName: w!("DataBackup.FilePreview"),
        hCursor: LoadCursorW(null_mut(), IDC_ARROW),
        hIcon: super::paint::icon(instance, GetSystemMetricsForDpi(SM_CXICON, dpi as u32)),
        hIconSm: super::paint::icon(instance, GetSystemMetricsForDpi(SM_CXSMICON, dpi as u32)),
        ..Default::default()
    };
    if RegisterClassExW(&class) == 0 && GetLastError() != ERROR_CLASS_ALREADY_EXISTS {
        return Err(std::io::Error::last_os_error().into());
    }
    let mut monitor = MONITORINFO {
        cbSize: size_of::<MONITORINFO>() as u32,
        ..Default::default()
    };
    ensure!(
        GetMonitorInfoW(
            MonitorFromWindow(parent, MONITOR_DEFAULTTONEAREST),
            &mut monitor
        ) != 0,
        "无法获取显示器信息"
    );
    let area = monitor.rcWork;
    let w = (820 * dpi / 96).min((area.right - area.left) * 9 / 10);
    let h = (620 * dpi / 96).min((area.bottom - area.top) * 9 / 10);
    let title: Vec<_> = format!(
        "{}  ·  手机文件预览",
        name.rsplit('/').next().unwrap_or(name)
    )
    .encode_utf16()
    .chain([0])
    .collect();
    let hwnd = CreateWindowExW(
        0,
        class.lpszClassName,
        title.as_ptr(),
        WS_OVERLAPPEDWINDOW | WS_CLIPCHILDREN,
        (area.left + area.right - w) / 2,
        (area.top + area.bottom - h) / 2,
        w,
        h,
        parent,
        null_mut(),
        instance,
        null(),
    );
    if hwnd.is_null() {
        return Err(std::io::Error::last_os_error().into());
    }
    if let Some(content) = text {
        let mut bounds = RECT::default();
        GetClientRect(hwnd, &mut bounds);
        let edit = CreateWindowExW(
            0,
            w!("EDIT"),
            null(),
            WS_CHILD
                | WS_VISIBLE
                | WS_HSCROLL
                | WS_VSCROLL
                | (ES_READONLY | ES_MULTILINE | ES_AUTOHSCROLL | ES_AUTOVSCROLL | ES_NOHIDESEL)
                    as u32,
            0,
            0,
            bounds.right,
            bounds.bottom,
            hwnd,
            null_mut(),
            instance,
            null(),
        );
        if edit.is_null() {
            DestroyWindow(hwnd);
            bail!("无法创建只读预览");
        }
        state.edit = edit;
        state.font = CreateFontW(
            -16 * dpi / 96,
            0,
            0,
            0,
            FW_NORMAL as i32,
            0,
            0,
            0,
            DEFAULT_CHARSET as u32,
            0,
            0,
            CLEARTYPE_QUALITY as u32,
            0,
            w!("Consolas"),
        );
        if !state.font.is_null() {
            SendMessageW(edit, WM_SETFONT, state.font as usize, 0);
        }
        SendMessageW(
            edit,
            EM_SETMARGINS,
            (EC_LEFTMARGIN | EC_RIGHTMARGIN) as usize,
            0x000c000c,
        );
        SendMessageW(edit, EM_SETLIMITTEXT, content.len(), 0);
        if SetWindowTextW(edit, content.as_ptr()) == 0 {
            DestroyWindow(hwnd);
            bail!("载入文本失败");
        }
        SetWindowSubclass(edit, Some(edit_proc), 1, 0);
    }
    // Install state only after creation succeeds. WM_NCDESTROY is the sole owner thereafter.
    SetLastError(0);
    let raw = Box::into_raw(state);
    if SetWindowLongPtrW(hwnd, GWLP_USERDATA, raw as isize) == 0 && GetLastError() != 0 {
        DestroyWindow(hwnd);
        drop(Box::from_raw(raw));
        bail!("无法初始化预览窗口");
    }
    ShowWindow(hwnd, SW_SHOWNORMAL);
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn opens_png_from_memory_and_rejects_invalid_content() {
        let data = include_bytes!("../../../../fastlane/metadata/android/en-US/images/icon.png");
        unsafe {
            let image = Picture::load(data).unwrap();
            assert!(image.width > 0 && image.height > 0);
            assert!(Picture::load(b"not a picture").is_err());
        }
        assert_eq!(
            text_content("甲\n乙".as_bytes()).unwrap(),
            "甲\r\n乙\0".encode_utf16().collect::<Vec<_>>()
        );
        assert!(text_content(b"not\0text").is_err());
    }
}
