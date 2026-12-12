use super::*;

pub(crate) fn now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|duration| duration.as_millis() as u64)
        .unwrap_or(0)
}

pub(crate) fn mtime_ns(metadata: &fs::Metadata) -> u64 {
    metadata
        .modified()
        .ok()
        .and_then(|time| time.duration_since(UNIX_EPOCH).ok())
        .map(|duration| duration.as_nanos() as u64)
        .unwrap_or(0)
}

#[cfg(unix)]
pub(crate) fn file_identity(metadata: &fs::Metadata, _path: &Path) -> Option<String> {
    use std::os::unix::fs::MetadataExt;
    Some(format!("{}:{}", metadata.dev(), metadata.ino()))
}

#[cfg(windows)]
pub(crate) fn file_identity(_metadata: &fs::Metadata, path: &Path) -> Option<String> {
    windows_file_identity(path)
}

#[cfg(windows)]
#[allow(unsafe_code)]
pub(crate) fn windows_file_identity(path: &Path) -> Option<String> {
    use std::ffi::c_void;
    use std::os::windows::fs::OpenOptionsExt;
    use std::os::windows::io::AsRawHandle;

    const FILE_READ_ATTRIBUTES: u32 = 0x80;
    const FILE_SHARE_READ_WRITE_DELETE: u32 = 0x7;

    #[repr(C)]
    struct ByHandleFileInformation {
        file_attributes: u32,
        creation_time: [u32; 2],
        last_access_time: [u32; 2],
        last_write_time: [u32; 2],
        volume_serial_number: u32,
        file_size_high: u32,
        file_size_low: u32,
        number_of_links: u32,
        file_index_high: u32,
        file_index_low: u32,
    }

    unsafe extern "system" {
        fn GetFileInformationByHandle(
            handle: *mut c_void,
            information: *mut ByHandleFileInformation,
        ) -> i32;
    }

    let file = fs::OpenOptions::new()
        .access_mode(FILE_READ_ATTRIBUTES)
        .share_mode(FILE_SHARE_READ_WRITE_DELETE)
        .open(path)
        .ok()?;
    let mut information = ByHandleFileInformation {
        file_attributes: 0,
        creation_time: [0; 2],
        last_access_time: [0; 2],
        last_write_time: [0; 2],
        volume_serial_number: 0,
        file_size_high: 0,
        file_size_low: 0,
        number_of_links: 0,
        file_index_high: 0,
        file_index_low: 0,
    };
    // SAFETY: `file` owns a live HANDLE for the duration of the call and
    // `information` is a valid, correctly-sized out-parameter.
    let ok = unsafe { GetFileInformationByHandle(file.as_raw_handle(), &mut information) };
    if ok == 0 {
        return None;
    }
    let index = ((information.file_index_high as u64) << 32) | information.file_index_low as u64;
    Some(format!("{}:{}", information.volume_serial_number, index))
}

#[cfg(not(any(unix, windows)))]
pub(crate) fn file_identity(_metadata: &fs::Metadata, _path: &Path) -> Option<String> {
    None
}

pub(crate) fn file_identity_at(path: &Path) -> Option<String> {
    #[cfg(windows)]
    {
        windows_file_identity(path)
    }
    #[cfg(unix)]
    {
        fs::metadata(path)
            .ok()
            .and_then(|metadata| file_identity(&metadata, path))
    }
    #[cfg(not(any(unix, windows)))]
    {
        let _ = path;
        None
    }
}

pub(crate) fn cache_matches(
    cached: &StatCacheEntry,
    size: u64,
    mtime: u64,
    file_id: Option<&str>,
) -> bool {
    if cached.size != size || cached.mtime_ns != mtime {
        return false;
    }
    match (cached.file_id.as_deref(), file_id) {
        (Some(cached_id), Some(current_id)) => cached_id == current_id,
        // A cache entry with no identity falls back to size+mtime; the known
        // risk is recorded in FORMAT §6.
        (None, None) => true,
        _ => false,
    }
}

pub(crate) fn read_cache(
    store: &Store,
    root_id: &str,
) -> Result<HashMap<String, StatCacheEntry>, CaptureError> {
    let path = store.stat_cache_path(root_id);
    let bytes = match fs::read(&path) {
        Ok(bytes) => bytes,
        Err(source) if source.kind() == std::io::ErrorKind::NotFound => return Ok(HashMap::new()),
        Err(source) => {
            return Err(CaptureError::Read { path, source });
        }
    };
    let cache: StatCacheFile =
        serde_json::from_slice(&bytes).map_err(|error| CaptureError::StatCacheCorrupt {
            path: path.clone(),
            reason: error.to_string(),
        })?;
    if cache.v != 1 {
        return Err(CaptureError::StatCacheCorrupt {
            path,
            reason: format!("unsupported stat cache version {}", cache.v),
        });
    }
    Ok(cache.entries)
}

pub(crate) fn write_cache(
    store: &Store,
    root_id: &str,
    entries: HashMap<String, StatCacheEntry>,
) -> Result<(), CaptureError> {
    let path = store.stat_cache_path(root_id);
    let bytes = serde_json::to_vec(&StatCacheFile { v: 1, entries })
        .map_err(|error| CaptureError::Encode(error.to_string()))?;
    store.write_atomic(&path, &bytes)?;
    Ok(())
}
