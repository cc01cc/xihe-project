use std::fs::{self, File, OpenOptions};
use std::io::{Read, Seek, SeekFrom, Write};
use std::path::Path;
use std::sync::atomic::Ordering;
use std::time::SystemTime;

use super::{
    JobEngineError, OutputChunk, OutputCounters, OutputStream, READ_DEFAULT_LIMIT, READ_MAX_LIMIT,
    STREAM_CAP_BYTES,
};

pub(super) fn iso8601(time: SystemTime) -> String {
    chrono::DateTime::<chrono::Utc>::from(time).to_rfc3339_opts(chrono::SecondsFormat::Millis, true)
}

#[cfg_attr(not(windows), allow(dead_code))]
/// Captures a stream into `path`, keeping at most [`STREAM_CAP_BYTES`] and
/// draining the rest so the child never blocks on a full pipe.
pub(super) fn pump_stream<R: Read>(mut reader: R, path: &Path, counters: &OutputCounters) {
    let mut file = match OpenOptions::new().create(true).append(true).open(path) {
        Ok(file) => file,
        Err(error) => {
            tracing::warn!(
                path = %path.display(),
                error = %error,
                "PLAN-0393: job output file open failed; draining stream instead"
            );
            drain(&mut reader);
            counters.truncated.store(true, Ordering::Relaxed);
            return;
        }
    };
    let mut buffer = [0u8; 16 * 1024];
    loop {
        match reader.read(&mut buffer) {
            Ok(0) => break,
            Ok(read) => {
                let stored = counters.bytes.load(Ordering::Relaxed);
                if stored < counters.cap_bytes {
                    let remaining = counters.cap_bytes - stored;
                    let write_len = (read as u64).min(remaining) as usize;
                    if let Err(error) = file.write_all(&buffer[..write_len]) {
                        tracing::warn!(
                            path = %path.display(),
                            error = %error,
                            "PLAN-0393: job output write failed"
                        );
                        counters.truncated.store(true, Ordering::Relaxed);
                        drain(&mut reader);
                        break;
                    }
                    counters
                        .bytes
                        .fetch_add(write_len as u64, Ordering::Relaxed);
                    if write_len < read
                        || counters.bytes.load(Ordering::Relaxed) >= counters.cap_bytes
                    {
                        counters.truncated.store(true, Ordering::Relaxed);
                    }
                } else {
                    counters.truncated.store(true, Ordering::Relaxed);
                }
            }
            Err(error) => {
                tracing::warn!(
                    path = %path.display(),
                    error = %error,
                    "PLAN-0393: job output read failed"
                );
                break;
            }
        }
    }
    let _ = file.flush();
}

#[cfg_attr(not(windows), allow(dead_code))]
pub(super) fn drain<R: Read>(reader: &mut R) {
    let mut buffer = [0u8; 16 * 1024];
    while let Ok(read) = reader.read(&mut buffer) {
        if read == 0 {
            break;
        }
    }
}

pub(super) fn read_output_file(
    path: &Path,
    stream: OutputStream,
    offset: Option<usize>,
    limit: Option<usize>,
) -> Result<OutputChunk, JobEngineError> {
    let metadata = fs::metadata(path).map_err(|error| {
        JobEngineError::OutputMissing(format!("job output is not available: {error}"))
    })?;
    let length = metadata.len() as usize;
    let start = offset.unwrap_or(0).min(length);
    let limit = limit.unwrap_or(READ_DEFAULT_LIMIT).min(READ_MAX_LIMIT);
    let mut file = File::open(path).map_err(|error| {
        JobEngineError::OutputMissing(format!("job output is not readable: {error}"))
    })?;
    file.seek(SeekFrom::Start(start as u64)).map_err(|error| {
        JobEngineError::OutputMissing(format!("job output seek failed: {error}"))
    })?;
    let mut buffer = vec![0u8; limit];
    let mut filled = 0usize;
    while filled < limit {
        let read = file.read(&mut buffer[filled..]).map_err(|error| {
            JobEngineError::OutputMissing(format!("job output read failed: {error}"))
        })?;
        if read == 0 {
            break;
        }
        filled += read;
    }
    buffer.truncate(filled);
    // Never split a multi-byte rune at either edge of the chunk.
    let mut begin = 0usize;
    while begin < filled && begin < 4 && !is_boundary_byte(buffer[begin]) {
        begin += 1;
    }
    let end = begin + complete_utf8_len(&buffer[begin..filled]);
    let data = String::from_utf8_lossy(&buffer[begin..end]).into_owned();
    let size_bytes = end - begin;
    Ok(OutputChunk {
        stream: stream.as_str().to_string(),
        offset: start,
        next_offset: start + end,
        size_bytes,
        truncated: length as u64 >= STREAM_CAP_BYTES,
        data,
    })
}

/// Longest prefix length that ends on a UTF-8 rune boundary.
pub(super) fn complete_utf8_len(bytes: &[u8]) -> usize {
    let mut index = bytes.len();
    let mut inspected = 0usize;
    while inspected < 4 && index > 0 {
        let byte = bytes[index - 1];
        if is_boundary_byte(byte) {
            let expected = utf8_rune_len(byte);
            let available = bytes.len() - (index - 1);
            return if available >= expected {
                bytes.len()
            } else {
                index - 1
            };
        }
        index -= 1;
        inspected += 1;
    }
    bytes.len()
}

fn utf8_rune_len(lead: u8) -> usize {
    if lead & 0x80 == 0 {
        1
    } else if lead & 0xE0 == 0xC0 {
        2
    } else if lead & 0xF0 == 0xE0 {
        3
    } else if lead & 0xF8 == 0xF0 {
        4
    } else {
        1
    }
}

fn is_boundary_byte(byte: u8) -> bool {
    (byte & 0xC0) != 0x80
}

