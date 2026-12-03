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
  let fixture =
    "{\"testKeys\":{\"access_hmac_sha256\":\"k\"},\"evaluationClock\":{\"epochSecond\":0},\"cases\":[{\"id\":\"reason-mismatch\",\"kind\":\"access\",\"expect\":\"reject\",\"reason\":\"expired\",\"tokenLiteral\":\"not-a-jwt\",\"timeMode\":\"relative\"}]}"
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
