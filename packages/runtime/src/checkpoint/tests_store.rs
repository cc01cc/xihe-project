// `include!`ed into `mod tests` in `checkpoint.rs`: inserting the file there keeps
// every test at `checkpoint::tests::<name>`, whereas `mod tests_store;` would nest
// it one level deeper and silently break a filter that names the flat path.

#[test]
#[ignore = "real store preflight + GC dry run; env-driven"]
fn p24_real_store_checks() {
    use crate::checkpoint_store::gc::{GcOptions, gc};
    use crate::checkpoint_store::preflight::{PreflightOptions, run_preflight};

    let store_path = std::env::var("STORE_CHECK_PATH").expect("STORE_CHECK_PATH");
    let roots = std::env::var("STORE_CHECK_ROOTS")
        .expect("STORE_CHECK_ROOTS")
        .split(',')
        .map(str::to_owned)
        .collect::<Vec<_>>();
    let store = Store::open(&store_path).expect("open store");
    let preflight = run_preflight(
        &store,
        &PreflightOptions {
            roots: roots.clone(),
            enforce_read_paths: true,
            ..PreflightOptions::default()
        },
    )
    .expect("preflight");
    assert!(preflight.ok, "{preflight:?}");
    for root in &preflight.roots {
        assert_eq!(root.unmapped_slices.len(), 0, "{root:?}");
        assert_eq!(root.mapped_refs, root.store_slices, "{root:?}");
    }
    let gc = gc(
        &store,
        &GcOptions {
            repair: false,
            ..GcOptions::default()
        },
    )
    .expect("gc dry run");
    assert!(gc.dry_run);
    let payload = serde_json::json!({
        "preflight": preflight,
        "gc": gc,
        "storePath": store_path,
    });
    if let Ok(out) = std::env::var("STORE_CHECK_OUT") {
        std::fs::write(&out, serde_json::to_vec_pretty(&payload).expect("json"))
            .expect("write STORE_CHECK_OUT");
    }
    eprintln!(
        "BACKFILL_REAL {}",
        serde_json::to_string(&payload).expect("payload")
    );
}

#[test]
#[ignore = "real store orphan GC dry-run; env-driven"]
fn p24_real_gc_orphan_dry_run() {
    use crate::checkpoint_store::blob::{blob_path, write_blob};
    use crate::checkpoint_store::gc::{GcOptions, gc};

    let store_path = std::env::var("STORE_CHECK_PATH").expect("STORE_CHECK_PATH");
    let store = Store::open(&store_path).expect("open store");
    let content = format!(
        "unreferenced-orphan-{}",
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .expect("clock")
            .as_nanos()
    );
    let orphan = write_blob(store.root(), content.as_bytes()).expect("write orphan");
    let orphan_path = blob_path(store.root(), &orphan.hash);
    let report = gc(
        &store,
        &GcOptions {
            repair: false,
            grace_seconds: 0,
            ..GcOptions::default()
        },
    )
    .expect("gc dry run");
    assert!(report.dry_run);
    assert!(report.candidates >= 1, "{report:?}");
    assert!(report.candidate_bytes > 0, "{report:?}");
    assert!(orphan_path.exists(), "dry-run must not delete the orphan");
    // Remove only the orphan this test created; never run repair on the
    // real store from this harness.
    std::fs::remove_file(&orphan_path).expect("cleanup seeded orphan");
    let payload = serde_json::json!({
        "orphanHash": orphan.hash,
        "orphanBytes": content.len(),
        "orphanRemovedAfterEvidence": true,
        "gc": report,
        "atUtc": std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|duration| duration.as_millis())
            .unwrap_or(0),
    });
    if let Ok(out) = std::env::var("STORE_CHECK_OUT") {
        std::fs::write(&out, serde_json::to_vec_pretty(&payload).expect("json"))
            .expect("write STORE_CHECK_OUT");
    }
    eprintln!(
        "BACKFILL_ORPHAN {}",
        serde_json::to_string(&payload).expect("payload")
    );
}
