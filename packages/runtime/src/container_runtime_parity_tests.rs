// task-1136 跨模块补丁哈希同指纹契约。
// `include!` 进 `container_runtime.rs` 的 `mod tests`：该文件已超 file-size error 阈值（1000 行），
// 长度门只允许变小，故用例放在独立文件里、按文本包含进测试模块（仍可用 `use super::*` 的私有项）。
#[tokio::test]
async fn sha256_hex_matches_cross_module_single_hash_contract() {
    use sha2::{Digest, Sha256};

    let payload = b"xihe patch hash parity payload";
    let standard = {
        let mut hasher = Sha256::new();
        hasher.update(payload);
        hasher
            .finalize()
            .iter()
            .map(|byte| format!("{byte:02x}"))
            .collect::<String>()
    };

    let our_hash = sha256_hex(payload);
    let checkpoint_hash = xihe_runtime::checkpoint_store::sha256_hex_bytes(payload);
    assert_eq!(
        our_hash, standard,
        "container_runtime patch hash must be a single SHA-256 of the content"
    );
    assert_eq!(
        our_hash, checkpoint_hash,
        "container_runtime and checkpoint_store must agree byte-for-byte"
    );
    println!(
        "parity: payload={:?} container_runtime={our_hash} checkpoint_store={checkpoint_hash}",
        std::str::from_utf8(payload).unwrap()
    );

    let tmp = TempDir::new().expect("temporary workspace");
    let workspace = tmp.path().join("workspace");
    std::fs::create_dir_all(&workspace).unwrap();
    let content = std::str::from_utf8(payload)
        .expect("utf-8 payload")
        .to_string();
    let patches = vec![serde_json::json!({
        "path": "parity.txt",
        "expectedHash": "",
        "hunks": [{"before": "", "after": content}]
    })];
    let fs_result = xihe_runtime::fs::apply_patch_at(workspace.to_str().unwrap(), &patches)
        .await
        .expect("fs patch should apply");
    assert_eq!(
        fs_result.new_hashes.get("parity.txt"),
        Some(&our_hash),
        "fs.rs patch newHashes must use the same single SHA-256 contract"
    );
    println!(
        "parity: fs.rs patch newHashes[parity.txt]={}",
        fs_result.new_hashes["parity.txt"]
    );
}
