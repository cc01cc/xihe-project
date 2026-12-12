pub(crate) use std::io::Write;

pub(crate) use super::*;

mod cases;

pub(crate) fn workspace() -> tempfile::TempDir {
    tempfile::tempdir().expect("workspace")
}

pub(crate) fn write_file(root: &Path, relative: &str, content: &[u8]) {
    let path = root.join(relative);
    if let Some(parent) = path.parent() {
        fs::create_dir_all(parent).expect("parent");
    }
    let mut file = fs::File::create(path).expect("file");
    file.write_all(content).expect("content");
}

pub(crate) fn store() -> (tempfile::TempDir, Store) {
    let dir = tempfile::tempdir().expect("store");
    let store = Store::init(dir.path()).expect("init");
    (dir, store)
}

pub(crate) fn slice_files(store: &Store, root_id: &str) -> usize {
    fs::read_dir(store.slice_dir(root_id))
        .map(|entries| {
            entries
                .filter_map(Result::ok)
                .filter(|entry| entry.path().extension().is_some_and(|ext| ext == "json"))
                .count()
        })
        .unwrap_or(0)
}

pub(crate) fn manifest_files(store: &Store) -> usize {
    fn walk(dir: &Path, count: &mut usize) {
        let Ok(entries) = fs::read_dir(dir) else {
            return;
        };
        for entry in entries.flatten() {
            let path = entry.path();
            if path.is_dir() {
                walk(&path, count);
            } else if path.extension().is_some_and(|ext| ext == "json") {
                *count += 1;
            }
        }
    }
    let mut count = 0;
    walk(&store.root().join("manifests"), &mut count);
    count
}
