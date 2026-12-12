use super::*;

pub const BLOB_MAGIC: [u8; 4] = *b"XCS1";

pub const HEADER_LEN: usize = 13;

pub const CODEC_RAW: u8 = 0;

pub const CODEC_ZLIB: u8 = 1;

/// Hard cap for a single decoded blob. Checkpoint files are normally far
/// smaller; the cap prevents a forged `raw_len` from causing an unbounded
/// allocation. Raise it only together with a streaming decoder.
pub const MAX_BLOB_RAW_BYTES: u64 = 1024 * 1024 * 1024;

/// Reject a zlib stream whose declared output is more than this multiple of
/// its compressed payload *before* allocating memory to decode it. This is the
/// v1 zip-bomb guard; a streaming decoder can relax it once output is written
/// incrementally instead of buffered in memory.
pub const MAX_DECOMPRESSION_RATIO: u64 = 4096;

/// Content below this size is stored raw even if it happens to compress.
pub(crate) const RAW_STORE_THRESHOLD: usize = 64;

#[derive(Debug, thiserror::Error)]
pub enum BlobError {
    #[error("blob I/O failed at {path:?}: {source}")]
    Io {
        path: PathBuf,
        #[source]
        source: std::io::Error,
    },
    #[error("blob header at {path:?} is too short: {len} bytes (need at least 13)")]
    HeaderTooShort { path: PathBuf, len: usize },
    #[error("blob at {path:?} has invalid magic")]
    BadMagic { path: PathBuf },
    #[error("blob at {path:?} uses unsupported codec {codec}")]
    UnsupportedCodec { path: PathBuf, codec: u8 },
    #[error("blob at {path:?} declares raw_len={raw_len}, above the {limit}-byte limit")]
    RawLenTooLarge {
        path: PathBuf,
        raw_len: u64,
        limit: u64,
    },
    #[error("blob at {path:?} decoded to {actual_len} bytes, expected {expected_len}")]
    LengthMismatch {
        path: PathBuf,
        expected_len: u64,
        actual_len: u64,
    },
    #[error("blob at {path:?} hash mismatch: expected {expected}, got {actual}")]
    HashMismatch {
        path: PathBuf,
        expected: String,
        actual: String,
    },
    #[error("blob at {path:?} is corrupt: {reason}")]
    Corrupt { path: PathBuf, reason: String },
    #[error(
        "blob at {path:?} declares raw_len={raw_len} from only {payload_len} compressed bytes (ratio limit {limit}x)"
    )]
    CompressionRatioTooHigh {
        path: PathBuf,
        raw_len: u64,
        payload_len: u64,
        limit: u64,
    },
    #[error("blob hash {hash:?} is not 64 lowercase hex characters")]
    InvalidHash { hash: String },
    #[error("blob content is {actual_len} bytes, above the {limit}-byte limit")]
    RawContentTooLarge { actual_len: u64, limit: u64 },
    #[error("blob encoding failed: {reason}")]
    Encode { reason: String },
}

pub(crate) fn io_error(path: &Path, source: std::io::Error) -> BlobError {
    BlobError::Io {
        path: path.to_path_buf(),
        source,
    }
}

/// Lowercase SHA-256 hex of the original (decoded) bytes.
pub fn blob_hash(raw: &[u8]) -> String {
    super::super::sha256_hex_bytes(raw)
}

pub fn is_valid_blob_hash(hash: &str) -> bool {
    hash.len() == 64
        && hash
            .bytes()
            .all(|byte| byte.is_ascii_hexdigit() && !byte.is_ascii_uppercase())
}

/// `objects/<aa>/<bb>/<sha256>` under the store root (`FORMAT.md` §2).
pub fn blob_path(store_root: &Path, hash: &str) -> PathBuf {
    debug_assert!(
        is_valid_blob_hash(hash),
        "blob hash must be validated before calling blob_path"
    );
    store_root
        .join("objects")
        .join(&hash[0..2])
        .join(&hash[2..4])
        .join(hash)
}

/// Pick the v1 codec for a candidate compression result. This is also the
/// writer-side invariant that keeps us from producing a blob our reader would
/// reject: when the zlib result exceeds the reader's 4096x ratio guard we fall
/// back to raw instead of writing an unreadable object.
pub(crate) fn select_codec(raw_len: usize, compressed_len: usize) -> u8 {
    if raw_len < RAW_STORE_THRESHOLD
        || compressed_len >= raw_len
        || raw_len as u64 > (compressed_len as u64).saturating_mul(MAX_DECOMPRESSION_RATIO)
    {
        CODEC_RAW
    } else {
        CODEC_ZLIB
    }
}

/// Encode `raw` using the cheapest v1 codec: raw for small/incompressible
/// content, zlib otherwise. The returned bytes are exactly the on-disk blob
/// file content.
pub fn encode_blob(raw: &[u8]) -> Result<Vec<u8>, BlobError> {
    if raw.len() as u64 > MAX_BLOB_RAW_BYTES {
        return Err(BlobError::RawContentTooLarge {
            actual_len: raw.len() as u64,
            limit: MAX_BLOB_RAW_BYTES,
        });
    }
    let compressed = zlib_compress(raw)?;
    let codec = select_codec(raw.len(), compressed.len());
    let payload: &[u8] = if codec == CODEC_RAW {
        raw
    } else {
        compressed.as_slice()
    };

    let mut encoded = Vec::with_capacity(HEADER_LEN + payload.len());
    encoded.extend_from_slice(&BLOB_MAGIC);
    encoded.push(codec);
    encoded.extend_from_slice(&(raw.len() as u64).to_le_bytes());
    encoded.extend_from_slice(payload);
    Ok(encoded)
}

pub(crate) fn zlib_compress(raw: &[u8]) -> Result<Vec<u8>, BlobError> {
    let mut encoder = ZlibEncoder::new(Vec::new(), Compression::default());
    encoder.write_all(raw).map_err(|source| BlobError::Encode {
        reason: source.to_string(),
    })?;
    encoder.finish().map_err(|source| BlobError::Encode {
        reason: source.to_string(),
    })
}

pub(crate) fn parse_header<'a>(
    bytes: &'a [u8],
    path: &Path,
) -> Result<(u8, u64, &'a [u8]), BlobError> {
    if bytes.len() < HEADER_LEN {
        return Err(BlobError::HeaderTooShort {
            path: path.to_path_buf(),
            len: bytes.len(),
        });
    }
    if &bytes[..4] != BLOB_MAGIC.as_slice() {
        return Err(BlobError::BadMagic {
            path: path.to_path_buf(),
        });
    }

    let codec = bytes[4];
    if codec != CODEC_RAW && codec != CODEC_ZLIB {
        return Err(BlobError::UnsupportedCodec {
            path: path.to_path_buf(),
            codec,
        });
    }

    let mut len_bytes = [0u8; 8];
    len_bytes.copy_from_slice(&bytes[5..HEADER_LEN]);
    let raw_len = u64::from_le_bytes(len_bytes);
    if raw_len > MAX_BLOB_RAW_BYTES {
        return Err(BlobError::RawLenTooLarge {
            path: path.to_path_buf(),
            raw_len,
            limit: MAX_BLOB_RAW_BYTES,
        });
    }

    Ok((codec, raw_len, &bytes[HEADER_LEN..]))
}

/// Decode an in-memory blob without verifying its content hash. Prefer
/// [`decode_blob_verified`] for bytes read by hash from a store.
pub fn decode_blob(bytes: &[u8], path: &Path) -> Result<Vec<u8>, BlobError> {
    let (codec, raw_len, payload) = parse_header(bytes, path)?;
    let payload_len = payload.len() as u64;
    if codec == CODEC_ZLIB && raw_len > payload_len.saturating_mul(MAX_DECOMPRESSION_RATIO) {
        return Err(BlobError::CompressionRatioTooHigh {
            path: path.to_path_buf(),
            raw_len,
            payload_len,
            limit: MAX_DECOMPRESSION_RATIO,
        });
    }
    match codec {
        CODEC_RAW => {
            let actual_len = payload.len() as u64;
            if actual_len != raw_len {
                return Err(BlobError::LengthMismatch {
                    path: path.to_path_buf(),
                    expected_len: raw_len,
                    actual_len,
                });
            }
            Ok(payload.to_vec())
        }
        CODEC_ZLIB => {
            let decoder = ZlibDecoder::new(payload);
            // `take` bounds the output even if the stream is a decompression
            // bomb or lies about `raw_len`; the expected length is checked
            // below, so reading one extra byte is enough to detect overflow.
            let mut limited = decoder.take(raw_len.saturating_add(1));
            let mut decoded = Vec::new();
            limited
                .read_to_end(&mut decoded)
                .map_err(|source| BlobError::Corrupt {
                    path: path.to_path_buf(),
                    reason: source.to_string(),
                })?;
            let actual_len = decoded.len() as u64;
            if actual_len != raw_len {
                return Err(BlobError::LengthMismatch {
                    path: path.to_path_buf(),
                    expected_len: raw_len,
                    actual_len,
                });
            }
            Ok(decoded)
        }
        _ => Err(BlobError::UnsupportedCodec {
            path: path.to_path_buf(),
            codec,
        }),
    }
}

/// Decode and perform the full content-addressed check required for reads:
/// codec/length (inside [`decode_blob`]) plus SHA-256 of the decoded bytes.
pub fn decode_blob_verified(
    bytes: &[u8],
    path: &Path,
    expected_hash: &str,
) -> Result<Vec<u8>, BlobError> {
    if !is_valid_blob_hash(expected_hash) {
        return Err(BlobError::InvalidHash {
            hash: expected_hash.to_owned(),
        });
    }
    let decoded = decode_blob(bytes, path)?;
    let actual = blob_hash(&decoded);
    if actual != expected_hash {
        return Err(BlobError::HashMismatch {
            path: path.to_path_buf(),
            expected: expected_hash.to_owned(),
            actual,
        });
    }
    Ok(decoded)
}

/// Stream a verified blob into `writer` without buffering the full
/// decoded content. The decoded length and SHA-256 are checked while copying;
/// a writer error/length/hash mismatch leaves only the caller's temporary file
/// to clean up.
pub fn stream_blob_to_writer(
    store_root: &Path,
    expected_hash: &str,
    writer: &mut impl Write,
) -> Result<u64, BlobError> {
    if !is_valid_blob_hash(expected_hash) {
        return Err(BlobError::InvalidHash {
            hash: expected_hash.to_owned(),
        });
    }
    let path = blob_path(store_root, expected_hash);
    let mut file = fs::File::open(&path).map_err(|source| io_error(&path, source))?;
    let file_len = file
        .metadata()
        .map_err(|source| io_error(&path, source))?
        .len();
    if file_len < HEADER_LEN as u64 {
        return Err(BlobError::HeaderTooShort {
            path,
            len: file_len as usize,
        });
    }
    let mut header = [0u8; HEADER_LEN];
    file.read_exact(&mut header)
        .map_err(|source| io_error(&path, source))?;
    let (codec, raw_len, _) = parse_header(&header, &path)?;
    let payload_len = file_len - HEADER_LEN as u64;
    if codec == CODEC_ZLIB && raw_len > payload_len.saturating_mul(MAX_DECOMPRESSION_RATIO) {
        return Err(BlobError::CompressionRatioTooHigh {
            path,
            raw_len,
            payload_len,
            limit: MAX_DECOMPRESSION_RATIO,
        });
    }
    let mut hasher = Sha256::new();
    let mut copied = 0u64;
    let mut buffer = [0u8; 64 * 1024];
    match codec {
        CODEC_RAW => {
            let mut reader = file.take(raw_len.saturating_add(1));
            loop {
                let read = reader
                    .read(&mut buffer)
                    .map_err(|source| BlobError::Corrupt {
                        path: path.clone(),
                        reason: source.to_string(),
                    })?;
                if read == 0 {
                    break;
                }
                copied += read as u64;
                if copied > raw_len {
                    return Err(BlobError::LengthMismatch {
                        path,
                        expected_len: raw_len,
                        actual_len: copied,
                    });
                }
                hasher.update(&buffer[..read]);
                writer
                    .write_all(&buffer[..read])
                    .map_err(|source| io_error(&path, source))?;
            }
        }
        CODEC_ZLIB => {
            let mut decoder = ZlibDecoder::new(file.take(payload_len));
            loop {
                let read = decoder
                    .read(&mut buffer)
                    .map_err(|source| BlobError::Corrupt {
                        path: path.clone(),
                        reason: source.to_string(),
                    })?;
                if read == 0 {
                    break;
                }
                copied += read as u64;
                if copied > raw_len {
                    return Err(BlobError::LengthMismatch {
                        path,
                        expected_len: raw_len,
                        actual_len: copied,
                    });
                }
                hasher.update(&buffer[..read]);
                writer
                    .write_all(&buffer[..read])
                    .map_err(|source| io_error(&path, source))?;
            }
        }
        _ => {
            return Err(BlobError::UnsupportedCodec { path, codec });
        }
    }
    if copied != raw_len {
        return Err(BlobError::LengthMismatch {
            path,
            expected_len: raw_len,
            actual_len: copied,
        });
    }
    let actual = super::super::sha256_hex_digest(hasher.finalize());
    if actual != expected_hash {
        return Err(BlobError::HashMismatch {
            path,
            expected: expected_hash.to_owned(),
            actual,
        });
    }
    writer.flush().map_err(|source| BlobError::Io {
        path: blob_path(store_root, expected_hash),
        source,
    })?;
    Ok(copied)
}

/// Read and fully verify a blob by its content hash.
pub fn read_blob(store_root: &Path, hash: &str) -> Result<Vec<u8>, BlobError> {
    if !is_valid_blob_hash(hash) {
        return Err(BlobError::InvalidHash {
            hash: hash.to_owned(),
        });
    }
    let path = blob_path(store_root, hash);
    let bytes = fs::read(&path).map_err(|source| io_error(&path, source))?;
    decode_blob_verified(&bytes, &path, hash)
}
