//! Bounded, best-effort transfer telemetry. The transfer threads never touch
//! the filesystem and never wait for a slow or unwritable log directory.
use std::{
    fs::{self, OpenOptions},
    io::{self, Write},
    os::windows::fs::OpenOptionsExt,
    path::Path,
    sync::{mpsc, Mutex},
    thread,
    time::{Duration, Instant},
};
use windows_sys::Win32::{
    Foundation::SYSTEMTIME, Storage::FileSystem::FILE_FLAG_OPEN_REPARSE_POINT,
    System::SystemInformation::GetSystemTime,
};

const LOG: &str = "DataBackup-transfer.log";
const ROTATED: &str = "DataBackup-transfer.log.1";
const MAX_BYTES: u64 = 4 * 1024 * 1024;

#[derive(Default)]
pub(super) struct TransferLog(Mutex<Option<Writer>>);

struct Writer {
    tx: mpsc::SyncSender<String>,
    thread: thread::JoinHandle<()>,
    window: Instant,
    sent: u8,
    last_sample: [Option<Instant>; 5],
}

impl TransferLog {
    pub(super) fn start(&self) {
        let Ok(exe) = std::env::current_exe() else {
            return;
        };
        let path = exe.with_file_name(LOG);
        let (tx, rx) = mpsc::sync_channel::<String>(64);
        let Ok(thread) = thread::Builder::new()
            .name("transfer-log".into())
            .spawn(move || {
                for line in rx {
                    let _ = append(&path, line.as_bytes());
                }
            })
        else {
            return;
        };
        *self.0.lock().unwrap() = Some(Writer {
            tx,
            thread,
            window: Instant::now(),
            sent: 0,
            last_sample: [None; 5],
        });
    }

    pub(super) fn record(&self, msg: &str) {
        let Ok(mut guard) = self.0.try_lock() else {
            return;
        };
        let Some(writer) = guard.as_mut() else { return };
        let now = Instant::now();
        if now.duration_since(writer.window) >= Duration::from_secs(1) {
            writer.window = now;
            writer.sent = 0;
        }
        // A directory of tiny archives can generate many start/finish events.
        // Bound those too, without delaying recovery or terminal events for a
        // single long-running stream.
        if writer.sent >= 12 || !safe_event(msg) {
            return;
        }
        if msg.split_ascii_whitespace().nth(1) == Some("state=sample") {
            let slot = msg
                .split_ascii_whitespace()
                .find_map(|field| field.strip_prefix("slot=")?.parse::<usize>().ok())
                .unwrap_or(0);
            if writer.last_sample[slot]
                .is_some_and(|t| now.duration_since(t) < Duration::from_secs(1))
            {
                return;
            }
            writer.last_sample[slot] = Some(now);
        }
        // Timestamp at the producer, before queuing. UTC includes milliseconds
        // so logs can be correlated across devices in different time zones.
        let mut t = SYSTEMTIME::default();
        // SAFETY: GetSystemTime writes to the provided SYSTEMTIME.
        unsafe { GetSystemTime(&mut t) };
        let line = format!(
            "{:04}-{:02}-{:02}T{:02}:{:02}:{:02}.{:03}Z {msg}\n",
            t.wYear, t.wMonth, t.wDay, t.wHour, t.wMinute, t.wSecond, t.wMilliseconds
        );
        let _ = writer.tx.try_send(line);
        writer.sent += 1;
    }

    pub(super) fn finish(&self) {
        let writer = self.0.lock().unwrap().take();
        if let Some(Writer { tx, thread, .. }) = writer {
            drop(tx);
            // Drain the bounded queue on worker exit, never on the UI thread.
            let _ = thread.join();
        }
    }
}

const PARTITIONS: [&str; 6] = ["apk", "user", "user_de", "data", "obb", "media"];

// Never copy a peer-supplied path or an application identifier into the log.
pub(crate) fn partition(dest: &str) -> &'static str {
    let name = dest.rsplit(['/', '\\']).next().unwrap_or_default();
    let Some((base, "tar" | "tar.zst" | "tar.lz4")) = name.split_once('.') else {
        return "other";
    };
    PARTITIONS
        .into_iter()
        .find(|&p| p == base)
        .unwrap_or("other")
}

// Reject arbitrary UI messages, paths, serials, peer-supplied channel names,
// addresses and unrecognized fields rather than trying to redact text.
fn safe_event(msg: &str) -> bool {
    if msg.len() > 768 || msg.bytes().any(|c| !matches!(c, b' '..=b'~')) {
        return false;
    }
    if matches!(
        msg,
        "link state=interrupted"
            | "link state=reconnecting"
            | "link state=forwarded"
            | "link state=adb_locked"
            | "link state=ncm_connected"
            | "link state=tether_connected"
    ) {
        return true;
    }
    let mut parts = msg.split_whitespace();
    if parts.next() != Some("stream")
        || !matches!(
            parts.next(),
            Some(
                "state=start"
                    | "state=lane_rebuilt"
                    | "state=ready"
                    | "state=disconnected"
                    | "state=sample"
                    | "state=paused"
                    | "state=failed"
                    | "state=error"
                    | "state=complete"
                    | "state=aborted"
            )
        )
    {
        return false;
    }
    parts.all(|part| {
        let Some((name, value)) = part.split_once('=') else {
            return false;
        };
        match name {
            "lane" => value.parse::<usize>().is_ok_and(|lane| lane < 32),
            "partition" => value == "other" || PARTITIONS.contains(&value),
            "slot" | "width" => matches!(value, "1" | "2" | "3" | "4"),
            "channels" | "written" | "received" | "duplicates" | "resumes" | "lane_drops"
            | "readback_cnt" | "free_mib" => value.parse::<u64>().is_ok(),
            "stage" => matches!(
                value,
                "open"
                    | "frame"
                    | "transport"
                    | "validation"
                    | "write"
                    | "tail_write"
                    | "commit"
                    | "readback"
            ),
            "os_error" => value.parse::<i32>().is_ok(),
            "rate_mib_s" | "max_write_ms" | "peak_write_ms" | "write_ms" | "wait_ms" | "ack_ms"
            | "readback_ms" | "commit_ms" | "backlog_mib" | "peak_backlog_mib" => value
                .parse::<f64>()
                .is_ok_and(|n| n.is_finite() && n >= 0.0),
            _ => false,
        }
    })
}

fn append(path: &Path, line: &[u8]) -> io::Result<()> {
    let open = || {
        OpenOptions::new()
            .create(true)
            .append(true)
            .custom_flags(FILE_FLAG_OPEN_REPARSE_POINT)
            .open(path)
    };
    let mut file = open()?;
    let meta = file.metadata()?;
    if crate::paths::is_link(&meta) {
        return Ok(());
    }
    if meta.len().saturating_add(line.len() as u64) > MAX_BYTES {
        drop(file);
        fs::rename(path, path.with_file_name(ROTATED))?;
        file = open()?;
        if crate::paths::is_link(&file.metadata()?) {
            return Ok(());
        }
    }
    file.write_all(line)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn partition_log_labels_are_limited_to_known_archive_names() {
        assert_eq!(partition("/apps/example/user.tar.zst"), "user");
        assert_eq!(partition(r"apps\example\data.tar"), "data");
        assert_eq!(partition("user_de.tar.lz4"), "user_de");
        assert_eq!(partition("user.private.tar"), "other");
        assert_eq!(partition("/apps/user.tar/example.tar"), "other");
        assert!(safe_event("stream state=start slot=2 partition=data"));
        assert!(!safe_event("stream state=start slot=2 partition=example"));
    }

    #[test]
    fn telemetry_accepts_only_structured_non_identifying_fields() {
        assert!(safe_event("stream state=sample channels=12 written=1234567 received=1234567 rate_mib_s=300.5 max_write_ms=12.3 backlog_mib=30.0 peak_backlog_mib=120.0 duplicates=3 resumes=1"));
        assert!(safe_event("stream state=paused written=12"));
        assert!(safe_event("stream state=ready slot=2 width=4"));
        assert!(!safe_event("stream state=sample slot=5"));
        assert!(safe_event("link state=forwarded"));
        assert!(safe_event("link state=ncm_connected"));
        assert!(safe_event("link state=adb_locked"));
        for message in [
            "link state=forwarded serial=123456",
            "stream state=start file=C:\\example",
            "stream state=failed written=192.168.1.1",
            "stream state=sample rate_mib_s=NaN",
            "stream state=sample\nlink state=forwarded",
        ] {
            assert!(!safe_event(message));
        }
    }
}
