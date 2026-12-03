///|
fn jwt_test_user() -> @app.JwtUser {
  {
    exists: true,
    status: "ACTIVE",
    deleted: false,
    token_version: 3,
    session_version: 1,
  }
}

///|
fn jwt_test_token(header : String, payload : String, key : String) -> String {
  let header_part = @app.base64url_encode(@utf8.encode(header))
  let payload_part = @app.base64url_encode(@utf8.encode(payload))
  "\{header_part}.\{payload_part}.\{@app.sign_hs256(header_part, payload_part, key)}"
}

///|
test "base64url matches RFC 4648 vectors" {
  assert_eq(@app.base64url_encode(@utf8.encode("")), "")
  assert_eq(@app.base64url_encode(@utf8.encode("f")), "Zg")
  assert_eq(@app.base64url_encode(@utf8.encode("fo")), "Zm8")
  assert_eq(@app.base64url_encode(@utf8.encode("foo")), "Zm9v")
  assert_eq(@app.base64url_encode(@utf8.encode("foob")), "Zm9vYg")
  assert_eq(@utf8.decode(@app.base64url_decode("Zm9vYg").unwrap()), "foob")
}

///|
test "valid access token accepts" {
  let access_key = "0123456789abcdef0123456789abcdef"
  let token = jwt_test_token(
    "{\"alg\":\"HS256\",\"typ\":\"JWT\"}", "{\"sub\":\"11111111-1111-4111-8111-111111111111\",\"tv\":3}",
    access_key,
  )
  assert_eq(
    @app.evaluate_token(
      Access,
      token,
      access_key,
      "\{access_key}-refresh",
      jwt_test_user(),
      1796169600L,
    ),
    Accept,
  )
}

///|
test "wrong key rejects" {
  let access_key = "0123456789abcdef0123456789abcdef"
  let token = jwt_test_token(
    "{\"alg\":\"HS256\",\"typ\":\"JWT\"}", "{\"sub\":\"11111111-1111-4111-8111-111111111111\",\"tv\":3}",
    "fedcba9876543210fedcba9876543210",
  )
  match
    @app.evaluate_token(
      Access,
      token,
      access_key,
      "\{access_key}-refresh",
      jwt_test_user(),
      1796169600L,
    ) {
    Accept => abort("wrong key must not accept")
    Reject(reason) => assert_eq(reason, "invalid-signature")
  }
}

///|
test "alg none rejects" {
  let header = @app.base64url_encode(
    @utf8.encode("{\"alg\":\"none\",\"typ\":\"JWT\"}"),
  )
  let payload = @app.base64url_encode(
    @utf8.encode("{\"sub\":\"11111111-1111-4111-8111-111111111111\",\"tv\":3}"),
  )
  let token = "\{header}.\{payload}."
  match
    @app.evaluate_token(
      Access,
      token,
      "k",
      "k-refresh",
      jwt_test_user(),
      1796169600L,
    ) {
    Accept => abort("alg none must not accept")
    Reject(reason) => assert_eq(reason, "algorithm-none")
  }
}

///|
async test "rejection reasons follow the shared auth-policy fixture" {
  let results = @app.run_fixture(
    @fs.read_file("../../spec/fixtures/auth-policy/jwt-vectors.json").text(),
  )
  assert_eq(results.length(), 26)
  let mismatches = results
    .iter()
    .filter(fn(result) {
      result.expected != result.actual ||
      (result.expected == "reject" && result.expected_reason != result.reason)
    })
    .count()
  assert_eq(mismatches, 0)
}

///|
test "a declared rejection reason mismatch is a failure" {
  let fixture = "{\"testKeys\":{\"access_hmac_sha256\":\"k\"},\"evaluationClock\":{\"epochSecond\":0},\"cases\":[{\"id\":\"reason-mismatch\",\"kind\":\"access\",\"expect\":\"reject\",\"reason\":\"expired\",\"tokenLiteral\":\"not-a-jwt\",\"timeMode\":\"relative\"}]}"
  let results = @app.run_fixture(fixture)
  assert_eq(results.length(), 1)
  assert_eq(results[0].actual, "reject")
  assert_eq(results[0].reason, "malformed")
  assert_eq(results[0].expected_reason, "expired")
  assert_true(@app.results_json(results).contains("\"fail\":1"))
}

///|
async test "shared auth-policy fixture matches all 26 cases" {
  let fixture_path = "../../spec/fixtures/auth-policy/jwt-vectors.json"
  let text = @fs.read_file(fixture_path).text()
  let results = @app.run_fixture(text)
  assert_eq(results.length(), 26)
  let failures = results
    .iter()
    .filter(fn(result) {
      result.expected != result.actual ||
      (result.expected == "reject" && result.expected_reason != result.reason)
    })
    .to_array()
  assert_eq(failures.length(), 0)
}

///|
async test "shared JWT known gaps are not counted as ordinary passes" {
  let fixture_path = "../../spec/fixtures/auth-policy/jwt-vectors.json"
  let text = @fs.read_file(fixture_path).text()
  let results = @app.run_fixture(text)
  let known_gaps = results
    .iter()
    .filter(fn(result) { @app.case_status(result) == "KNOWN_GAP" })
    .to_array()
  assert_eq(known_gaps.length(), 2)
  let ids = known_gaps.map(fn(result) { result.known_gap_id })
  assert_true(ids.contains("jwt.issuer-audience-not-validated"))
  assert_true(ids.contains("jwt.exp-claim-not-required"))
  let json = @app.results_json(results)
  assert_true(json.contains("\"pass\":24"))
  assert_true(json.contains("\"knownGap\":2"))
  assert_true(json.contains("\"status\":\"KNOWN_GAP\""))
}

///|
async test "token version and malformed cases keep fixture reasons" {
  let fixture_path = "../../spec/fixtures/auth-policy/jwt-vectors.json"
  let text = @fs.read_file(fixture_path).text()
  let results = @app.run_fixture(text)
  let mismatched = results
    .iter()
    .filter(fn(result) { result.id == "jwt.access.token-version-mismatch" })
    .to_array()
  assert_eq(mismatched.length(), 1)
  assert_eq(@app.case_status(mismatched[0]), "PASS")
  assert_eq(mismatched[0].reason, "token-version-mismatch")
  let malformed = results
    .iter()
    .filter(fn(result) { result.id == "jwt.access.malformed" })
    .to_array()
  assert_eq(malformed.length(), 1)
  assert_eq(@app.case_status(malformed[0]), "PASS")
  assert_eq(malformed[0].reason, "malformed")
}

///|
async test "claim semantics and result JSON stay fixture-bound and strict" {
  let fixture_path = "../../spec/fixtures/auth-policy/jwt-vectors.json"
  let text = @fs.read_file(fixture_path).text()
  let results = @app.run_fixture(text)
  let role = results
    .iter()
    .filter(fn(result) { result.id == "jwt.access.role-claim-ignored" })
    .to_array()
  assert_eq(role.length(), 1)
  assert_eq(@app.case_status(role[0]), "PASS")
  assert_eq(role[0].actual, "accept")
  assert_eq(role[0].expected_reason, "role-claim-ignored")
  let gaps = results
    .iter()
    .filter(fn(result) {
      result.id == "jwt.access.issuer-audience-observed" ||
      result.id == "jwt.access.missing-exp-observed"
    })
    .to_array()
  assert_eq(gaps.length(), 2)
  for gap in gaps {
    assert_eq(@app.case_status(gap), "KNOWN_GAP")
  }
  let json = @app.results_json(results)
  let parsed = @json.parse(json, reject_duplicate_keys=true) catch {
    error => abort("JWT result is not strict JSON: \{error}")
  }
  let normalized = parsed.stringify()
  assert_true(normalized.contains("\"knownGap\":2"))
  assert_true(normalized.contains("\"fail\":0"))
}

///|
test "create_token round-trips fixture claims" {
  let access_key = "0123456789abcdef0123456789abcdef"
  let claims = @json.parse(
    "{\"sub\":\"11111111-1111-4111-8111-111111111111\",\"tv\":3,\"iatOffsetSeconds\":-60,\"expOffsetSeconds\":3600}",
    reject_duplicate_keys=true,
  ) catch {
    error => abort("claims parse failed: \{error}")
  }
  let token = @app.create_token(claims, "HS256", access_key, 1796169600L)
  assert_eq(token.split(".").to_array().length(), 3)
  let parts = token.split(".").to_array()
  assert_eq(@app.decode_json_part(parts[1].to_owned()) is Some(_), true)
  match
    @app.evaluate_token(
      Access,
      token,
      access_key,
      "\{access_key}-refresh",
      jwt_test_user(),
      1796169600L,
    ) {
    Accept => ()
    Reject(reason) => abort("round trip rejected: \{reason}")
  }
}
