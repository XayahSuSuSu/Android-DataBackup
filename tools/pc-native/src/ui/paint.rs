use super::*;

const fn rgb(r: u32, g: u32, b: u32) -> u32 {
    r | (g << 8) | (b << 16)
}
pub(super) const INK: u32 = rgb(23, 40, 60);
const MUTED: u32 = rgb(86, 104, 125);
const BLUE: u32 = rgb(30, 92, 183);
const PALE: u32 = rgb(231, 241, 255);
const EDGE: u32 = rgb(215, 225, 237);
const SIDE: u32 = rgb(245, 248, 252);
const WHITE: u32 = 0xffffff;
const GREEN: u32 = rgb(12, 124, 105);
const RED: u32 = rgb(174, 52, 60);

pub(super) unsafe fn fonts(hwnd: HWND, dpi: i32) {
    let old = read(|v| v.fonts);
    change(|v| v.dpi = dpi.max(72));
    let fonts = [(15, 400), (14, 400), (18, 650), (24, 700)].map(|(n, weight)| {
        CreateFontW(
            -px(n),
            0,
            0,
            0,
            weight,
            0,
            0,
            0,
            DEFAULT_CHARSET as u32,
            0,
            0,
            CLEARTYPE_QUALITY as u32,
            0,
            w!("Microsoft YaHei UI"),
        )
    });
    change(|v| v.fonts = fonts);
    for id in BACKUP..=LOG {
        let control = get(hwnd, id);
        if !control.is_null() {
            SendMessageW(control, WM_SETFONT, fonts[0] as usize, 1);
        }
    }
    for f in old {
        if !f.is_null() {
            DeleteObject(f);
        }
    }
}

pub(super) unsafe fn icon(instance: HINSTANCE, size: i32) -> HICON {
    // Shared class icons live as long as the executable's resource module.
    LoadImageW(
        instance,
        101usize as *const u16,
        IMAGE_ICON,
        size,
        size,
        LR_SHARED,
    ) as HICON
}

#[test]
fn executable_has_loadable_icons() {
    unsafe {
        let module = GetModuleHandleW(null());
        for size in [16, 20, 24, 32, 40, 48, 64, 96, 128, 256] {
            let handle = icon(module, size);
            assert!(!handle.is_null(), "missing {size}px icon");
            let mut info = ICONINFO::default();
            assert_ne!(GetIconInfo(handle, &mut info), 0);
            let mut bitmap = BITMAP::default();
            let bytes = size_of::<BITMAP>() as i32;
            let copied = GetObjectW(info.hbmColor, bytes, (&mut bitmap as *mut BITMAP).cast());
            DeleteObject(info.hbmColor);
            DeleteObject(info.hbmMask);
            assert_eq!(copied, bytes);
            assert_eq!((bitmap.bmWidth, bitmap.bmHeight), (size, size));
        }
    }
}

unsafe fn fill(dc: HDC, r: RECT, color: u32) {
    let brush = CreateSolidBrush(color);
    FillRect(dc, &r, brush);
    DeleteObject(brush);
}
unsafe fn rounded(dc: HDC, r: RECT, color: u32, border: u32, radius: i32) {
    let brush = CreateSolidBrush(color);
    let pen = CreatePen(PS_SOLID, 1, border);
    let old = SelectObject(dc, brush);
    let oldpen = SelectObject(dc, pen);
    RoundRect(dc, r.left, r.top, r.right, r.bottom, px(radius), px(radius));
    SelectObject(dc, old);
    SelectObject(dc, oldpen);
    DeleteObject(brush);
    DeleteObject(pen);
}
fn rect(x: i32, y: i32, w: i32, h: i32) -> RECT {
    RECT {
        left: px(x),
        top: px(y),
        right: px(x + w),
        bottom: px(y + h),
    }
}
unsafe fn label(dc: HDC, mut area: RECT, s: &str, index: usize, color: u32, align: u32) {
    let old = SelectObject(dc, read(|v| v.fonts[index]));
    SetBkMode(dc, TRANSPARENT as i32);
    SetTextColor(dc, color);
    DrawTextW(
        dc,
        wide(s).as_ptr(),
        -1,
        &mut area,
        DT_SINGLELINE | DT_VCENTER | DT_END_ELLIPSIS | DT_NOPREFIX | align,
    );
    SelectObject(dc, old);
}
pub(super) unsafe fn button(info: &DRAWITEMSTRUCT) {
    let id = info.CtlID as usize;
    let dc = info.hDC;
    let r = info.rcItem;
    let (browsing, running) = read(|v| (v.browsing, v.running));
    let active = id == if browsing { BROWSE } else { BACKUP };
    let disabled = info.itemState & ODS_DISABLED != 0;
    let pressed = info.itemState & ODS_SELECTED != 0;
    let (bg, edge, fg) = if id == START {
        let color = if running { RED } else { BLUE };
        (color, color, WHITE)
    } else if active {
        (PALE, PALE, BLUE)
    } else if id == BROWSE || id == BACKUP {
        (WHITE, WHITE, if disabled { MUTED } else { INK })
    } else if disabled {
        (SIDE, EDGE, rgb(140, 154, 171))
    } else {
        (WHITE, EDGE, INK)
    };
    fill(
        dc,
        r,
        if matches!(id, FOLDER | OPEN | START) {
            SIDE
        } else {
            WHITE
        },
    );
    rounded(
        dc,
        r,
        if pressed {
            if id == START {
                INK
            } else {
                EDGE
            }
        } else {
            bg
        },
        edge,
        13,
    );
    label(dc, r, &text(info.hwndItem), 0, fg, DT_CENTER);
    if info.itemState & ODS_FOCUS != 0 && info.itemState & ODS_NOFOCUSRECT == 0 {
        let mut focus = r;
        InflateRect(&mut focus, -4, -4);
        DrawFocusRect(dc, &focus);
    }
}

pub(super) unsafe fn main_window(hwnd: HWND) {
    let mut ps = PAINTSTRUCT::default();
    let target = BeginPaint(hwnd, &mut ps);
    let mut bounds = RECT::default();
    GetClientRect(hwnd, &mut bounds);
    if bounds.right <= 0 || bounds.bottom <= 0 {
        EndPaint(hwnd, &ps);
        return;
    }
    let dc = CreateCompatibleDC(target);
    let bitmap = CreateCompatibleBitmap(target, bounds.right, bounds.bottom);
    let old = SelectObject(dc, bitmap);
    let (w, h) = read(|v| (bounds.right * 96 / v.dpi, bounds.bottom * 96 / v.dpi));
    let (browse, running, ready, busy) = read(|v| (v.browsing, v.running, v.ready, v.busy));
    let draw = |x, y, width, height, s: &str, font, color| {
        label(dc, rect(x, y, width, height), s, font, color, DT_LEFT)
    };
    fill(dc, bounds, WHITE);
    fill(dc, rect(0, 73, LEFT, h - 121), SIDE);
    fill(dc, rect(0, 72, w, 1), EDGE);
    fill(dc, rect(LEFT, 73, 1, h - 121), EDGE);
    fill(dc, rect(0, h - 49, w, 1), EDGE);
    let ico = GetClassLongPtrW(hwnd, GCLP_HICON) as HICON;
    DrawIconEx(
        dc,
        px(25),
        px(17),
        ico,
        px(38),
        px(38),
        0,
        null_mut(),
        DI_NORMAL,
    );
    draw(75, 12, 175, 46, "DataBackup", 3, INK);
    draw(244, 20, 240, 32, "手机备份与文件互览", 0, MUTED);
    draw(25, 90, 260, 34, "连接设置", 2, INK);
    draw(25, 129, 177, 26, "手机 IP 或 adb", 1, MUTED);
    draw(210, 129, 80, 26, "端口", 1, MUTED);
    for r in [
        rect(25, 158, 173, 38),
        rect(210, 158, 79, 38),
        rect(25, 243, 264, 38),
    ] {
        rounded(dc, r, WHITE, EDGE, 10);
    }
    draw(
        25,
        213,
        263,
        26,
        if browse {
            "电脑共享目录 · 只读"
        } else {
            "电脑备份目录 · 可读写"
        },
        1,
        MUTED,
    );
    let tips = if browse {
        [
            "adb 优先使用 USB，自动识别 Wi-Fi",
            "仅 USB 填 adb-only，直连填手机 IP",
            "局域网互览无需验证，请确认共享范围",
        ]
    } else {
        [
            "填 adb 跟随手机切换 ADB / NCM",
            "adb-only 和 adb-burst 锁定 ADB",
            "直连填手机 IP，多机用 adb:序列号",
        ]
    };
    for (i, tip) in tips.iter().enumerate() {
        draw(
            25,
            348 + i as i32 * 27,
            265,
            24,
            tip,
            1,
            if i == 0 { INK } else { MUTED },
        );
    }
    draw(
        25,
        499,
        272,
        25,
        if browse {
            "仅共享所选目录，文件传输未加密。"
        } else {
            "旧版备份协议允许修改目录内文件。"
        },
        1,
        MUTED,
    );
    draw(25, 524, 272, 25, "请只使用 USB 或可信局域网。", 1, MUTED);
    let x = LEFT + 26;
    let content = w - x - 26;
    if browse {
        draw(x, 91, content - 310, 35, "手机文件", 2, INK);
        let path = read(|v| {
            if v.ready {
                format!("手机  /  {}", v.path.replace('/', "  /  "))
            } else {
                "尚未连接手机".to_string()
            }
        });
        draw(x, 134, content, 30, &path, 0, MUTED);
        if !ready {
            rounded(dc, rect(x, 178, content, h - 245), SIDE, EDGE, 16);
            let base = 178 + ((h - 245) - 190).max(0) / 2;
            draw(
                x + 26,
                base,
                content - 52,
                32,
                if running {
                    "正在连接手机…"
                } else {
                    "在两台设备上浏览文件"
                },
                2,
                INK,
            );
            for (i, tip) in [
                "1    在手机「云端」中打开「手机与电脑互览」。",
                "2    选择要共享的文件夹，点「开启文件互览」。",
                "3    确认左侧的电脑共享目录，点击「连接手机」。",
            ]
            .iter()
            .enumerate()
            {
                draw(
                    x + 26,
                    base + 50 + 34 * i as i32,
                    content - 52,
                    30,
                    tip,
                    0,
                    MUTED,
                );
            }
            draw(
                x + 26,
                base + 159,
                content - 52,
                27,
                "双击预览图片与文本，其他文件可另存到电脑。",
                1,
                BLUE,
            );
        }
    } else {
        draw(x, 91, content, 32, "传输概览", 2, INK);
        for (i, (title, value)) in [
            ("当前速度", format!("{}/s", size(read(|v| v.speed)))),
            ("本次已传输", size(read(|v| v.total))),
        ]
        .iter()
        .enumerate()
        {
            let width = (content - 14) / 2;
            let left = x + (width + 14) * i as i32;
            rounded(
                dc,
                rect(left, 133, width, 87),
                if i == 0 { PALE } else { SIDE },
                if i == 0 { PALE } else { SIDE },
                15,
            );
            draw(left + 18, 141, width - 32, 25, title, 1, MUTED);
            draw(
                left + 18,
                167,
                width - 32,
                40,
                value,
                3,
                if i == 0 { BLUE } else { INK },
            );
        }
        let (routes, rates) = read(|v| (v.routes, v.route_speeds));
        for (i, name) in ["ADB 转发", "IP 直连"].iter().enumerate() {
            let y = 226 + i as i32 * 26;
            let route = routes[i];
            let (state, color) = if route.channels == 0 {
                ("未连接", MUTED)
            } else if rates[i] == 0 {
                ("待命", MUTED)
            } else {
                ("传输中", GREEN)
            };
            draw(
                x + 4,
                y,
                135,
                24,
                &format!("{name}  ·  {} 路", route.channels),
                1,
                INK,
            );
            draw(x + 140, y, 58, 24, state, 1, color);
            label(
                dc,
                rect(x + 196, y, (content - 196) / 2, 24),
                &format!("{}/s", size(rates[i])),
                1,
                color,
                DT_RIGHT,
            );
            label(
                dc,
                rect(
                    x + 196 + (content - 196) / 2,
                    y,
                    (content - 196) / 2 - 4,
                    24,
                ),
                &size(route.bytes),
                1,
                MUTED,
                DT_RIGHT,
            );
        }
        fill(dc, rect(x, 282, content, 1), EDGE);
        draw(x, 285, content, 29, "活动记录", 0, INK);
    }
    let dot = if !running {
        MUTED
    } else if busy && browse {
        BLUE
    } else {
        GREEN
    };
    rounded(dc, rect(25, h - 29, 10, 10), dot, dot, 10);
    let right = if browse { 230 } else { 32 };
    draw(
        45,
        h - 43,
        w - 45 - right,
        37,
        &read(|v| v.status.clone()),
        1,
        INK,
    );
    if browse {
        let speed = read(|v| format!("{}/s   ·   {}", size(v.speed), size(v.total)));
        label(
            dc,
            rect(w - 235, h - 43, 210, 37),
            &speed,
            1,
            BLUE,
            DT_RIGHT,
        );
    }
    BitBlt(target, 0, 0, bounds.right, bounds.bottom, dc, 0, 0, SRCCOPY);
    SelectObject(dc, old);
    DeleteObject(bitmap);
    DeleteDC(dc);
    EndPaint(hwnd, &ps);
}
