    fn minimal_pdf_with_text(text: &str) -> Vec<u8> {
        use std::io::Write as _;

        let stream = format!("BT /F1 12 Tf 72 720 Td ({text}) Tj ET\n");
        let mut stream_object = format!("<< /Length {} >>\nstream\n", stream.len()).into_bytes();
        stream_object.extend_from_slice(stream.as_bytes());
        stream_object.extend_from_slice(b"endstream");

        let objects = [
            b"<< /Type /Catalog /Pages 2 0 R >>".to_vec(),
            b"<< /Type /Pages /Kids [3 0 R] /Count 1 >>".to_vec(),
            b"<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] /Resources << /Font << /F1 4 0 R >> >> /Contents 5 0 R >>".to_vec(),
            b"<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica /Encoding /WinAnsiEncoding >>".to_vec(),
            stream_object,
        ];

        let mut pdf = b"%PDF-1.4\n".to_vec();
        let mut offsets = vec![0usize];
        for (index, object) in objects.iter().enumerate() {
            offsets.push(pdf.len());
            writeln!(&mut pdf, "{} 0 obj", index + 1).unwrap();
            pdf.extend_from_slice(object);
            pdf.extend_from_slice(b"\nendobj\n");
        }

        let xref_offset = pdf.len();
        write!(&mut pdf, "xref\n0 {}\n0000000000 65535 f \n", offsets.len()).unwrap();
        for offset in offsets.iter().skip(1) {
            writeln!(&mut pdf, "{offset:010} 00000 n ").unwrap();
        }
        write!(
            &mut pdf,
            "trailer\n<< /Size {} /Root 1 0 R >>\nstartxref\n{xref_offset}\n%%EOF\n",
            offsets.len()
        )
        .unwrap();
        pdf
    }

    #[tokio::test]
    async fn extract_pdf_text_reads_minimal_pdf_text() {
        let dir = tempfile::tempdir().unwrap();
        let workspace = dir.path().to_str().unwrap();
        fs::write(
            dir.path().join("minimal.pdf"),
            minimal_pdf_with_text("XH_PDF_EXTRACT_OK"),
        )
        .unwrap();

        let text = extract_pdf_text("minimal.pdf", workspace).await.unwrap();
        assert!(
            text.contains("XH_PDF_EXTRACT_OK"),
            "unexpected PDF extraction output: {text:?}"
        );
    }

    // PLAN-292 T6: binary-safe read wired to the sandbox op and Gateway tool.
    #[tokio::test]
    async fn read_file_range_detects_binary_and_returns_base64() {
        let dir = tempfile::tempdir().unwrap();
        let ws = dir.path().to_str().unwrap();
        let payload: &[u8] = &[0x89, b'P', b'N', b'G', 0x00, 0xFF, b'd', b'a'];
        fs::write(dir.path().join("tiny.png"), payload).unwrap();

        let result = read_file_range("tiny.png", None, None, ws).await.unwrap();
        assert!(result.is_binary);
        assert_eq!(result.total_lines, 0);
        use base64::Engine as _;
        let decoded = base64::engine::general_purpose::STANDARD
            .decode(&result.content)
            .unwrap();
        assert_eq!(decoded, payload);
    }

    #[tokio::test]
    async fn read_file_range_text_keeps_line_numbers() {
        let dir = tempfile::tempdir().unwrap();
        let ws = dir.path().to_str().unwrap();
        fs::write(dir.path().join("note.txt"), "alpha\nbeta\ngamma\n").unwrap();

        let result = read_file_range("note.txt", Some(2), Some(1), ws)
            .await
            .unwrap();
        assert!(!result.is_binary);
        assert_eq!(result.total_lines, 3);
        assert_eq!(result.content, "2 | beta");
    }

    // ---- task-77: filename search ----------------

    fn search_fixture() -> tempfile::TempDir {
        let dir = tempfile::tempdir().unwrap();
        std::fs::write(dir.path().join("alpha-report.md"), "a").unwrap();
        std::fs::write(dir.path().join("Beta-Report.TXT"), "b").unwrap();
        std::fs::write(dir.path().join("unrelated.log"), "c").unwrap();
        std::fs::create_dir(dir.path().join("nested")).unwrap();
        std::fs::write(dir.path().join("nested").join("report-2026.md"), "d").unwrap();
        std::fs::create_dir(dir.path().join("report-dir")).unwrap();
        dir
    }

    /// Substring match is case-insensitive and covers BOTH files and
    /// directories (`isDir` is what lets the UI render a folder hit).
    #[test]
    fn test_search_files_matches_names_case_insensitively() {
        let dir = search_fixture();
        let ws = dir.path().to_str().unwrap();
        let result = search_files("report", ".", ws, None).unwrap();
        assert!(!result.truncated);
        let mut names: Vec<&str> = result.items.iter().map(|i| i.name.as_str()).collect();
        names.sort_unstable();
        assert_eq!(
            names,
            vec![
                "Beta-Report.TXT",
                "alpha-report.md",
                "report-2026.md",
                "report-dir"
            ],
            "case-insensitive substring must hit files and directories alike"
        );
        let dir_hit = result
            .items
            .iter()
            .find(|i| i.name == "report-dir")
            .unwrap();
        assert!(dir_hit.is_dir, "a matching directory must be flagged isDir");
        let file_hit = result
            .items
            .iter()
            .find(|i| i.name == "alpha-report.md")
            .unwrap();
        assert!(!file_hit.is_dir);
    }

    /// A file inside an ignored area exists on disk but must NOT be returned —
    /// and the response must say which rule hid it. This is the exact scenario
    /// from the card: "file is there, search does not find it".
    #[test]
    fn test_search_files_skips_gitignored_area_and_names_the_rule() {
        let dir = search_fixture();
        std::fs::write(dir.path().join(".gitignore"), "ignored-area/\n").unwrap();
        std::fs::create_dir(dir.path().join("ignored-area")).unwrap();
        std::fs::write(
            dir.path().join("ignored-area").join("report-hidden.md"),
            "h",
        )
        .unwrap();

        // The file IS on disk:
        assert!(
            dir.path()
                .join("ignored-area")
                .join("report-hidden.md")
                .exists()
        );

        let ws = dir.path().to_str().unwrap();
        let result = search_files("report", ".", ws, None).unwrap();
        assert!(
            !result.items.iter().any(|i| i.name == "report-hidden.md"),
            "a gitignored file must not appear in results"
        );
        assert!(
            result.ignored_skipped > 0,
            "the ignore surface must be reported, not silent"
        );
        assert_eq!(
            result
                .ignored_rules
                .iter()
                .map(|r| r.pattern.as_str())
                .collect::<Vec<_>>(),
            vec!["ignored-area/"],
            "the response must name the rule that hid the file"
        );
    }

    /// Hitting the limit must be visible (`truncated`), never a silent prefix.
    #[test]
    fn test_search_files_reports_truncation() {
        let dir = tempfile::tempdir().unwrap();
        for n in 0..6 {
            std::fs::write(dir.path().join(format!("report-{n}.md")), "x").unwrap();
        }
        let ws = dir.path().to_str().unwrap();

        let capped = search_files("report", ".", ws, Some(3)).unwrap();
        assert_eq!(capped.items.len(), 3);
        assert!(
            capped.truncated,
            "limit reached must be reported as truncated"
        );

        let full = search_files("report", ".", ws, None).unwrap();
        assert_eq!(full.items.len(), 6);
        assert!(!full.truncated, "an uncapped search is not truncated");

        // A limit at or above the hit count is NOT truncation.
        let exact = search_files("report", ".", ws, Some(6)).unwrap();
        assert_eq!(exact.items.len(), 6);
        assert!(!exact.truncated, "reaching the last hit is not truncation");
    }

    /// `scannedFiles` / `elapsedMs` are the work actually done: a truncated fast
    /// answer must not look like a full scan.
    #[test]
    fn test_search_files_reports_scan_cost() {
        let dir = search_fixture();
        let ws = dir.path().to_str().unwrap();
        let result = search_files("unrelated", ".", ws, None).unwrap();
        assert_eq!(result.items.len(), 1);
        assert!(
            result.scanned_files >= result.items.len(),
            "scannedFiles counts entries visited, not hits"
        );
    }

    /// Search must reject a non-directory start path instead of silently
    /// returning an empty list (which would read as "no such file").
    #[test]
    fn test_search_files_rejects_non_directory_root() {
        let dir = search_fixture();
        let ws = dir.path().to_str().unwrap();
        let err = search_files("report", "alpha-report.md", ws, None).unwrap_err();
        assert!(
            matches!(err, RuntimeError::InvalidPath(_)),
            "expected InvalidPath, got {err}"
        );
    }

    /// Zero-match is an empty list plus an intact ignore surface — not an error
    /// and not an `ignoredSkipped` that pretends to explain a miss.
    #[test]
    fn test_search_files_empty_query_result_is_not_an_error() {
        let dir = search_fixture();
        let ws = dir.path().to_str().unwrap();
        let result = search_files("zzz-no-such-name", ".", ws, None).unwrap();
        assert!(result.items.is_empty());
        assert!(!result.truncated);
        assert_eq!(
            result.ignored_skipped, 0,
            "no .gitignore here means nothing is skipped"
        );
        assert!(result.ignored_rules.is_empty());
    }

    /// task-77 guard: `glob_files` semantics must stay byte-identical — the card
    /// forbids turning it into a search function.
    #[test]
    fn test_glob_files_semantics_unchanged_by_search_feature() {
        let dir = search_fixture();
        let ws = dir.path().to_str().unwrap();
        let matches = glob_files("*.md", ".", ws).unwrap();
        // `glob_files` returns host-separated relative paths, so on Windows the
        // separator is a backslash: split on both or the "basename" silently
        // stays the whole path and this guard asserts the wrong thing.
        let mut names: Vec<String> = matches
            .iter()
            .filter_map(|p| p.rsplit(['/', '\\']).next().map(|n| n.to_string()))
            .collect();
        names.sort();
        assert_eq!(names, vec!["alpha-report.md", "report-2026.md"]);
    }

