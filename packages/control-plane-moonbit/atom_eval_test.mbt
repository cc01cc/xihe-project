///|
async test "shared atom decisions fixture matches all non-canonical cases" {
  let fixture_path = "../../spec/fixtures/auth-policy/atom-decisions.json"
  let text = @fs.read_file(fixture_path).text()
  let results = @app.run_atom_fixture(text)
  assert_eq(results.length(), 22)
  let evaluated = results
    .iter()
    .filter(fn(result) { result.actual != "skip" })
    .count()
  assert_eq(evaluated, 21)
  let failures = results
    .iter()
    .filter(fn(result) {
      result.actual != "skip" &&
      (
        result.expected != result.actual ||
        (
          result.expected_code != "" &&
          result.expected_code != result.actual_code
        )
      )
    })
    .to_array()
  assert_eq(failures.length(), 0)
}
