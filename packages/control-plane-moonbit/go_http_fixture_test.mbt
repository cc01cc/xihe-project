///|
fn go_fixture_string(value : @json.Json) -> String? {
  match value {
    @json.Json::String(text) => Some(text)
    _ => None
  }
}

///|
fn go_fixture_number(value : @json.Json) -> Int32? {
  match value {
    @json.Json::Number(number, ..) => Some(number.to_int())
    _ => None
  }
}

///|
async test "Go HTTP manifest is readable without schema drift" {
  let path = "../control-plane-go/conformance/fixtures/http-basic.json"
  let text = @fs.read_file(path).text()
  let root = @json.parse(text, reject_duplicate_keys=true) catch {
    error => abort("Go HTTP fixture is not strict JSON: \{error}")
  }
  let cases = match root {
    @json.Json::Object(map) => {
      assert_eq(
        go_fixture_number(map.get_or_default("version", @json.Json::null())),
        Some(1),
      )
      match map.get("cases") {
        Some(@json.Json::Array(items)) => items
        _ => abort("Go HTTP fixture has no cases")
      }
    }
    _ => abort("Go HTTP fixture root is not an object")
  }
  assert_eq(cases.length(), 12)
  let expected_names = [
    "health is public", "version rejects a missing token", "version exposes real build fields",
    "invalid bearer is rejected", "bearer scheme is case-insensitive", "disallowed method uses the JSON error envelope",
    "invalid request id is replaced", "public health ignores malformed authorization",
    "status is explicitly research-only", "unimplemented system ingress is explicit",
    "unknown route uses the JSON error envelope", "generated but unimplemented operation is explicit",
  ]
  let names : Array[String] = []
  let mut token_placeholders = 0
  for item in cases {
    let fixture_case = match item {
      @json.Json::Object(map) => map
      _ => abort("Go HTTP case is not an object")
    }
    let name = match fixture_case.get("name") {
      Some(value) =>
        match go_fixture_string(value) {
          Some(text) => text
          None => abort("Go HTTP case name is not a string")
        }
      None => abort("Go HTTP case name is missing")
    }
    assert_true(!names.contains(name))
    names.push(name)
    assert_true(fixture_case.contains("method"))
    assert_true(fixture_case.contains("path"))
    let expects = match fixture_case.get("expect") {
      Some(@json.Json::Object(map)) => map
      _ => abort("Go HTTP case expect is missing")
    }
    let expected_status = go_fixture_number(
      expects.get_or_default("status", @json.Json::null()),
    )
    assert_true(expected_status != None)
    assert_true(expects.contains("contentType"))
    match fixture_case.get("headers") {
      Some(@json.Json::Object(headers)) =>
        match headers.get("Authorization") {
          Some(@json.Json::String(value)) =>
            if value.contains("${TOKEN}") {
              token_placeholders += 1
            }
          _ => ()
        }
      _ => ()
    }
  }
  for name in expected_names {
    assert_true(names.contains(name))
  }
  assert_eq(token_placeholders, 4)
}

///|
async test "Go and MoonBit HTTP known differences stay explicit" {
  let go_fixture = @fs.read_file(
    "../control-plane-go/conformance/fixtures/http-basic.json",
  ).text()
  let moonbit_fixture = @fs.read_file("conformance/fixtures/http-basic.json").text()
  // Go expects its own service identity and stack id.
  assert_true(go_fixture.contains("xh-go-cp-research"))
  assert_true(go_fixture.contains("\"stackId\": \"stack-1\""))
  assert_true(moonbit_fixture.contains("xh-moonbit-cp-research"))
  assert_true(moonbit_fixture.contains("\"stackId\": \"stack-8\""))
  // Go validates request-id characters; Java and MoonBit only reject blank/oversized.
  assert_true(go_fixture.contains("invalid id with spaces"))
  assert_true(!moonbit_fixture.contains("invalid id with spaces"))
  // Go exposes generated-but-unimplemented routes as 501; this slice has no route catalog.
  assert_true(go_fixture.contains("\"path\": \"/api/v1/logs\""))
  assert_true(go_fixture.contains("\"path\": \"/api/v1/auth/me\""))
}
