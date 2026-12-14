//! Checkpoint store v1 blob codec and atomic writes (`FORMAT.md` §3).
//!
//! A blob is `XCS1 | codec u8 | raw_len u64 LE | payload`. `codec=0` stores
//! the original bytes, `codec=1` stores zlib-compressed deflate output. Small
//! (<64 B) or incompressible content stays raw so the store never pays more
//! than the header for a pointless compression attempt.
//!
//! Decoding is bounded by [`MAX_BLOB_RAW_BYTES`] before any allocation, and
//! verified callers also check the decoded length and SHA-256 against the
//! content-addressed file name. That is the triple check required by
//! `FORMAT.md` §3.

pub(crate) use std::fs;
pub(crate) use std::io::{Read, Write};
pub(crate) use std::path::{Path, PathBuf};

pub(crate) use flate2::Compression;
pub(crate) use flate2::read::ZlibDecoder;
pub(crate) use flate2::write::ZlibEncoder;
pub(crate) use sha2::{Digest, Sha256};
mod codec;
mod write;
pub use codec::*;
pub use write::*;

#[cfg(test)]
mod tests {
    use std::collections::HashSet;

    use super::*;

    fn memory_path() -> PathBuf {
        PathBuf::from("<memory>")
    }

    fn count_files(root: &Path) -> usize {
        let mut count = 0;
        let mut stack = vec![root.to_path_buf()];
        while let Some(dir) = stack.pop() {
            let Ok(entries) = fs::read_dir(&dir) else {
                continue;
            };
            for entry in entries {
                let entry = entry.expect("dir entry");
                let path = entry.path();
                if entry.file_type().expect("file type").is_dir() {
                    stack.push(path);
                } else {
                    count += 1;
                }
            }
        }
        count
    }

    fn rewrite_raw_len(path: &Path, raw_len: u64) {
        let mut bytes = fs::read(path).expect("read blob");
        bytes[5..13].copy_from_slice(&raw_len.to_le_bytes());
        fs::write(path, bytes).expect("rewrite blob");
    }

    #[test]
    fn raw_codec_roundtrip_for_small_content() {
        let raw = b"small checkpoint file";
        let encoded = encode_blob(raw).expect("encode");
        assert_eq!(&encoded[..4], BLOB_MAGIC.as_slice());
        assert_eq!(encoded[4], CODEC_RAW);
        let decoded = decode_blob(&encoded, &memory_path()).expect("decode");
        assert_eq!(decoded, raw.to_vec());
    }

    #[test]
    fn zlib_codec_roundtrip_for_compressible_content() {
        let raw = vec![b'a'; 4096];
        let encoded = encode_blob(&raw).expect("encode");
        assert_eq!(encoded[4], CODEC_ZLIB);
        assert!(encoded.len() < raw.len() + HEADER_LEN);
        let decoded = decode_blob(&encoded, &memory_path()).expect("decode");
        assert_eq!(decoded, raw);
    }

    #[test]
    fn incompressible_content_falls_back_to_raw() {
        let raw: Vec<u8> = (0u16..512)
            .flat_map(|i| Sha256::digest(i.to_le_bytes()).to_vec())
            .collect();
        let encoded = encode_blob(&raw).expect("encode");
        assert_eq!(encoded[4], CODEC_RAW);
    }

    #[test]
    fn write_blob_is_atomic_and_content_addressed() {
        let dir = tempfile::tempdir().expect("tempdir");
        let root = dir.path();
        let raw = vec![b'x'; 1024];

        let first = write_blob(root, &raw).expect("write");
        assert!(!first.deduped, "first write must miss the object cache");
        let hash = first.hash;
        assert!(is_valid_blob_hash(&hash));
        let path = blob_path(root, &hash);
        assert!(path.is_file());
        assert_eq!(blob_hash(&raw), hash);

        let bytes = fs::read(&path).expect("read blob");
        assert_eq!(
            decode_blob_verified(&bytes, &path, &hash).expect("decode"),
            raw
        );

        let leftover = fs::read_dir(root.join("tmp")).expect("tmp dir").count();
        assert_eq!(leftover, 0, "temporary files must not remain");
        assert_eq!(count_files(&root.join("objects")), 1);

        let again = write_blob(root, &raw).expect("dedup write");
        assert_eq!(
            again,
            BlobWriteOutcome {
                hash: hash.clone(),
                deduped: true,
            }
        );
        assert_eq!(count_files(&root.join("objects")), 1);
    }

    #[test]
    fn writer_falls_back_to_raw_when_ratio_exceeds_reader_guard() {
        // 1 MiB / 255 B is >4096x, so choosing zlib would create a blob that
        // the reader's ratio guard rejects. The writer must pick raw.
        assert_eq!(select_codec(1_048_576, 255), CODEC_RAW);
        // Exactly 4096x is allowed (the reader rejects only `raw_len > ...`).
        assert_eq!(select_codec(1_048_576, 256), CODEC_ZLIB);
        // Existing rules still apply: <64 B and no-gain stores stay raw.
        assert_eq!(select_codec(63, 8), CODEC_RAW);
        assert_eq!(select_codec(100, 100), CODEC_RAW);
        assert_eq!(select_codec(64, 8), CODEC_ZLIB);
    }

    #[test]
    fn one_mib_zero_blob_roundtrips_within_ratio_limit() {
        let dir = tempfile::tempdir().expect("tempdir");
        let root = dir.path();
        let raw = vec![0u8; 1024 * 1024];
        let encoded = encode_blob(&raw).expect("encode");
        let payload_len = encoded.len() - HEADER_LEN;
        // Deflate's maximum ratio is ~1032x (measured: 1 MiB zeros -> ~1039 B,
        // ~1009x), so a real flate2 stream can never trip the 4096x reader
        // guard. Assert that fact instead of forcing a worse raw encoding.
        assert!(raw.len() as u64 <= payload_len as u64 * MAX_DECOMPRESSION_RATIO);
        assert_eq!(
            encoded[4], CODEC_ZLIB,
            "1 MiB zeros compress ~1000x, well below the 4096x guard"
        );

        let outcome = write_blob(root, &raw).expect("write");
        assert!(!outcome.deduped);
        let decoded = read_blob(root, &outcome.hash).expect("read back");
        assert_eq!(decoded, raw);
    }

    #[test]
    fn dedup_writes_two_objects_for_six_files() {
        let dir = tempfile::tempdir().expect("tempdir");
        let root = dir.path();
        let same = vec![b's'; 2048];
        let unique = vec![b'u'; 2048];

        let mut hits = 0;
        let mut misses = 0;
        let mut hashes = HashSet::new();
        for _ in 0..5 {
            let outcome = write_blob(root, &same).expect("write repeated content");
            if outcome.deduped {
                hits += 1;
            } else {
                misses += 1;
            }
            hashes.insert(outcome.hash);
        }
        let outcome = write_blob(root, &unique).expect("write unique content");
        if outcome.deduped {
            hits += 1;
        } else {
            misses += 1;
        }
        hashes.insert(outcome.hash);

        assert_eq!(hashes.len(), 2, "only two distinct contents exist");
        assert_eq!(misses, 2, "one miss for each distinct content");
        assert_eq!(hits, 4, "the other four writes must be dedup hits");
        assert_eq!(count_files(&root.join("objects")), 2);
    }

    #[test]
    fn corrupting_one_byte_is_rejected_with_path_and_hashes() {
        let dir = tempfile::tempdir().expect("tempdir");
        let root = dir.path();
        let raw = b"corruption probe";
        let outcome = write_blob(root, raw).expect("write");
        let hash = outcome.hash;
        let path = blob_path(root, &hash);

        let mut bytes = fs::read(&path).expect("read blob");
        let last = bytes.len() - 1;
        bytes[last] ^= 0xff;
        fs::write(&path, bytes).expect("corrupt blob");

        let error = read_blob(root, &hash).expect_err("corrupted blob must be rejected");
        match error {
            BlobError::HashMismatch {
                path: error_path,
                expected,
                actual,
            } => {
                assert_eq!(error_path, path, "error must name the object path");
                assert_eq!(expected, hash);
                assert_ne!(actual, hash);
            }
            other => panic!("expected HashMismatch, got {other:?}"),
        }
    }

    #[test]
    fn zip_bomb_forged_raw_len_is_rejected_before_decode() {
        let dir = tempfile::tempdir().expect("tempdir");
        let root = dir.path();
        let raw = vec![0u8; 1024 * 1024];
        let outcome = write_blob(root, &raw).expect("write");
        let hash = outcome.hash;
        let path = blob_path(root, &hash);

        rewrite_raw_len(&path, MAX_BLOB_RAW_BYTES + 1);
        let error = read_blob(root, &hash).expect_err("forged raw_len must be rejected");
        assert!(matches!(
            error,
            BlobError::RawLenTooLarge { raw_len, limit, .. }
                if raw_len == MAX_BLOB_RAW_BYTES + 1 && limit == MAX_BLOB_RAW_BYTES
        ));
    }

    #[test]
    fn zip_bomb_compression_ratio_is_rejected_before_decode() {
        let dir = tempfile::tempdir().expect("tempdir");
        let root = dir.path();
        let raw = vec![0u8; 1024 * 1024];
        let outcome = write_blob(root, &raw).expect("write");
        let hash = outcome.hash;
        let path = blob_path(root, &hash);

        rewrite_raw_len(&path, MAX_BLOB_RAW_BYTES);
        let error = read_blob(root, &hash).expect_err("ratio bomb must be rejected");
        match error {
            BlobError::CompressionRatioTooHigh {
                raw_len,
                payload_len,
                limit,
                ..
            } => {
                assert_eq!(raw_len, MAX_BLOB_RAW_BYTES);
                assert!(payload_len < raw_len);
                assert_eq!(limit, MAX_DECOMPRESSION_RATIO);
                // The check runs before the zlib decoder is created, so no
                // buffer is allocated from the forged declared length.
            }
            other => panic!("expected CompressionRatioTooHigh, got {other:?}"),
        }
    }

    #[test]
    fn zip_bomb_output_length_mismatch_is_rejected() {
        let dir = tempfile::tempdir().expect("tempdir");
        let root = dir.path();
        let raw = vec![0u8; 1024 * 1024];
        let outcome = write_blob(root, &raw).expect("write");
        let hash = outcome.hash;
        let path = blob_path(root, &hash);

        rewrite_raw_len(&path, 1024);
        let error = read_blob(root, &hash).expect_err("length mismatch must be rejected");
        assert!(matches!(
            error,
            BlobError::LengthMismatch {
                expected_len: 1024,
                actual_len,
                ..
            } if actual_len > 1024
        ));
    }

    #[test]
    fn decode_rejects_bad_header_and_missing_bytes() {
        let path = memory_path();
        assert!(matches!(
            decode_blob(b"XCS", &path),
            Err(BlobError::HeaderTooShort { .. })
        ));

        let mut encoded = encode_blob(b"content").expect("encode");
        encoded[0] = b'Y';
        assert!(matches!(
            decode_blob(&encoded, &path),
            Err(BlobError::BadMagic { .. })
        ));

        let mut encoded = encode_blob(b"content").expect("encode");
        encoded[4] = 2;
        assert!(matches!(
            decode_blob(&encoded, &path),
            Err(BlobError::UnsupportedCodec { codec: 2, .. })
        ));
    }

    #[test]
    #[ignore = "manual perf diagnostic (10k blobs, timing only, no assertion); run --ignored --nocapture"]
    fn diagnose_write_blob_10k() {
        let dir = tempfile::tempdir().expect("tempdir");
        reset_blob_timing();
        let started = std::time::Instant::now();
        for index in 0..10_000 {
            let raw = format!("payload-{index}");
            write_blob(dir.path(), raw.as_bytes()).expect("write blob");
        }
        let total_ms = started.elapsed().as_millis();
        let timing: Vec<u64> = BLOB_WRITE_TIMING
            .iter()
            .map(|counter| counter.load(std::sync::atomic::Ordering::Relaxed) / 1_000)
            .collect();
        eprintln!(
            "blob_write_10k total_ms={total_ms} hash_ms={} write_ms={} fsync_ms={} rename_ms={}",
            timing[0], timing[1], timing[2], timing[3]
        );
    }

    #[test]
    fn stream_blob_large_roundtrip_verifies_content() {
        let dir = tempfile::tempdir().expect("tempdir");
        let raw: Vec<u8> = (0..(9 * 1024 * 1024))
            .map(|index| (index % 251) as u8)
            .collect();
        let outcome = write_blob(dir.path(), &raw).expect("write blob");
        let mut decoded = Vec::new();
        let copied =
            stream_blob_to_writer(dir.path(), &outcome.hash, &mut decoded).expect("stream blob");
        assert_eq!(copied, raw.len() as u64);
        assert_eq!(decoded, raw);
        assert_eq!(blob_hash(&decoded), outcome.hash);

        let mut sink = Vec::new();
        let bad = "0".repeat(64);
        let bad_path = blob_path(dir.path(), &bad);
        fs::create_dir_all(bad_path.parent().expect("parent")).expect("bad parent");
        fs::copy(blob_path(dir.path(), &outcome.hash), &bad_path).expect("copy bad blob");
        let error = stream_blob_to_writer(dir.path(), &bad, &mut sink)
            .expect_err("hash mismatch must fail");
        assert!(matches!(error, BlobError::HashMismatch { .. }), "{error:?}");
    }

    #[test]
    fn digest_hex_encodes_finalized_digest_without_rehashing() {
        // `sha256_hex_bytes(hasher.finalize())` hashed the digest a
        // second time, so streaming verification compared `sha256(sha256(raw))`
        // against `sha256(raw)` and rejected every streamed large blob.
        let raw = b"double-hash regression guard";
        let mut hasher = Sha256::new();
        hasher.update(raw);
        assert_eq!(
            crate::checkpoint_store::sha256_hex_digest(hasher.finalize()),
            blob_hash(raw)
        );
    }
}
