///|
async test "shared atom fixture shape matches the contract" {
  let fixture_path = "../../spec/fixtures/auth-policy/atom-decisions.json"
  let text = @fs.read_file(fixture_path).text()
  let summary = @app.inspect_atom_fixture(text)
  assert_true(summary is Some(_))
  let summary = summary.unwrap()
  assert_eq(summary.contract, "auth-policy/atom-decisions")
  assert_eq(summary.version, 1)
  assert_eq(summary.total_cases, 22)
  assert_eq(summary.evaluated_cases, 21)
  assert_eq(summary.canonical_cases, 1)
  assert_eq(summary.action_atoms, 10)
  assert_eq(summary.capability_atoms, 3)
  assert_eq(summary.instance_only_atoms, 1)
  assert_eq(summary.unknown_gate, "")
}

///|
test "atom fixture rejects duplicate keys" {
  let fixture = "{\"contract\":\"a\",\"contract\":\"b\",\"version\":1,\"cases\":[]}"
  let summary = @app.inspect_atom_fixture(fixture)
  assert_true(summary is None)
}
