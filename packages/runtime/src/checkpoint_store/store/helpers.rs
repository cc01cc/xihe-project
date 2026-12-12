use super::*;

pub(crate) fn io_error(path: &Path, source: std::io::Error) -> StoreError {
    StoreError::Io {
        path: path.to_path_buf(),
        source,
    }
}

pub(crate) fn now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|duration| duration.as_millis() as u64)
        .unwrap_or(0)
}

/// Directory name for a logical root id. Unsupported or unsafe values are
/// hashed so a root id can never escape `slices/` (`..` included, even though
/// the character class would otherwise allow it).
pub fn root_id_dir(root_id: &str) -> String {
    let safe = !root_id.is_empty()
        && root_id.len() <= 64
        && root_id != "."
        && root_id != ".."
        && root_id
            .bytes()
            .all(|byte| byte.is_ascii_alphanumeric() || matches!(byte, b'.' | b'_' | b'-'));
    if safe {
        return root_id.to_owned();
    }
    let digest = super::super::sha256_hex_bytes(root_id.as_bytes());
    format!("h-{}", &digest[..16])
}

#[cfg(windows)]
#[allow(unsafe_code)]
pub(crate) fn process_start_token(pid: u32) -> Option<u64> {
    use windows_sys::Win32::Foundation::{CloseHandle, FILETIME};
    use windows_sys::Win32::System::Threading::{
        GetProcessTimes, OpenProcess, PROCESS_QUERY_LIMITED_INFORMATION,
    };

    // Safety: the handle is closed below; FILETIME pointers are valid for the
    // duration of GetProcessTimes. This is the only unsafe in the checkpoint
    // store and mirrors the existing job_engine Windows boundary.
    let handle = unsafe { OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, 0, pid) };
    if handle.is_null() {
        return None;
    }
    let mut creation = FILETIME {
        dwLowDateTime: 0,
        dwHighDateTime: 0,
    };
    let mut exit = creation;
    let mut kernel = creation;
    let mut user = creation;
    let ok = unsafe { GetProcessTimes(handle, &mut creation, &mut exit, &mut kernel, &mut user) };
    unsafe { CloseHandle(handle) };
    if ok == 0 {
        return None;
    }
    Some((u64::from(creation.dwHighDateTime) << 32) | u64::from(creation.dwLowDateTime))
}

#[cfg(unix)]
pub(crate) fn process_start_token(pid: u32) -> Option<u64> {
    let stat = fs::read_to_string(format!("/proc/{pid}/stat")).ok()?;
    let end = stat.rfind(')')?;
    let fields: Vec<&str> = stat[end + 1..].split_whitespace().collect();
    fields.get(19)?.parse().ok()
}

#[cfg(not(any(windows, unix)))]
pub(crate) fn process_start_token(_pid: u32) -> Option<u64> {
    None
}
