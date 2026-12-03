///|
fn test_config(commit : String?) -> @app.Config {
  @app.Config::new(
    "research-token", commit, "0.1.0-research", "stack-8", "dev", "2026-12-02T00:00:00.000Z",
  )
}

///|
fn get(path : String) -> @http.Request {
  { meth: @http.Get, path, headers: Map([]), }
}

///|
fn get_with_header(name : String, value : String) -> @http.Request {
  {
    meth: @http.Get,
    path: "/api/v1/health",
    headers: Map([(@http.CaseInsensitiveString(name), value)]),
  }
}

///|
fn is_uuid_v4_shape(value : String) -> Bool {
  if value.length() != 36 {
    return false
  }
  let chars = value.to_array()
  chars[8] == '-' &&
  chars[13] == '-' &&
  chars[18] == '-' &&
  chars[23] == '-' &&
  chars[14] == '4' &&
  (chars[19] == '8' || chars[19] == '9' || chars[19] == 'a' || chars[19] == 'b')
}

///|
test "iso8601 formatting" {
  assert_eq(@app.format_iso8601(0UL), "1970-01-01T00:00:00.000Z")
  assert_eq(
    @app.format_iso8601(1_704_067_200_000UL),
    "2024-01-01T00:00:00.000Z",
  )
}

///|
test "health is public and shaped" {
  let response = @app.handle_request(
    test_config(Some("1c2a06d95")),
    get("/api/v1/health"),
  )
  assert_eq(response.status, 200)
  assert_eq(response.content_type, "application/json")
  assert_true(response.body.contains("\"status\":\"ok\""))
  assert_true(response.body.contains("\"service\":\"xh-moonbit-cp-research\""))
}

///|
test "status requires bearer token" {
  let response = @app.handle_request(
    test_config(Some("1c2a06d95")),
    get("/api/v1/status"),
  )
  assert_eq(response.status, 401)
  assert_eq(response.content_type, "application/problem+json")
  assert_true(response.www_authenticate)
  assert_true(response.body.contains("\"code\":\"AUTHORIZATION_REQUIRED\""))
}

///|
test "bearer auth scheme is case-insensitive" {
  let headers : @http.Headers = Map([
    (@http.CaseInsensitiveString("Authorization"), "bearer research-token"),
  ])
  let request : @http.Request = {
    meth: @http.Get,
    path: "/api/v1/status",
    headers,
  }
  let response = @app.handle_request(test_config(Some("1c2a06d95")), request)
  assert_eq(response.status, 200)

  let mixed_headers : @http.Headers = Map([
    (@http.CaseInsensitiveString("Authorization"), "bEaReR research-token"),
  ])
  let mixed_request : @http.Request = {
    meth: @http.Get,
    path: "/api/v1/status",
    headers: mixed_headers,
  }
  let mixed_response = @app.handle_request(
    test_config(Some("1c2a06d95")),
    mixed_request,
  )
  assert_eq(mixed_response.status, 200)
}

///|
test "bearer auth still rejects malformed prefixes" {
  let headers = [
    "Bearer", "Bearer ", "Bearer  research-token", "Basic research-token",
  ]
  for header in headers {
    let request_headers : @http.Headers = Map([
      (@http.CaseInsensitiveString("Authorization"), header),
    ])
    let request : @http.Request = {
      meth: @http.Get,
      path: "/api/v1/status",
      headers: request_headers,
    }
    let response = @app.handle_request(test_config(Some("1c2a06d95")), request)
    assert_eq(response.status, 401)
  }
}

///|
test "bearer scheme case folding does not change token matching" {
  let headers : @http.Headers = Map([
    (@http.CaseInsensitiveString("Authorization"), "bearer RESEARCH-TOKEN"),
  ])
  let request : @http.Request = {
    meth: @http.Get,
    path: "/api/v1/status",
    headers,
  }
  let response = @app.handle_request(test_config(Some("1c2a06d95")), request)
  assert_eq(response.status, 401)
}

///|
test "request id preserves valid inbound values up to 128 characters" {
  let short = @app.handle_request(
    test_config(Some("1c2a06d95")),
    get_with_header("X-Request-Id", "req-abc-123"),
  )
  assert_eq(short.request_id, "req-abc-123")

  let max_length = "x".repeat(128)
  let boundary = @app.handle_request(
    test_config(Some("1c2a06d95")),
    get_with_header("x-request-id", max_length),
  )
  assert_eq(boundary.request_id, max_length)
}

///|
test "request id generates a uuid when missing or blank" {
  let missing = @app.handle_request(
    test_config(Some("1c2a06d95")),
    get("/api/v1/health"),
  )
  assert_true(is_uuid_v4_shape(missing.request_id))

  let blank = @app.handle_request(
    test_config(Some("1c2a06d95")),
    get_with_header("X-Request-Id", " \t "),
  )
  assert_true(is_uuid_v4_shape(blank.request_id))
}

///|
test "request id replaces oversized inbound values" {
  let oversized = "y".repeat(129)
  let response = @app.handle_request(
    test_config(Some("1c2a06d95")),
    get_with_header("X-Request-Id", oversized),
  )
  assert_true(is_uuid_v4_shape(response.request_id))
  assert_true(response.request_id != oversized)
}

///|
test "request id keeps the Java nonblank boundary" {
  let response = @app.handle_request(
    test_config(Some("1c2a06d95")),
    get_with_header("X-Request-Id", "invalid id with spaces"),
  )
  assert_eq(response.request_id, "invalid id with spaces")
}

///|
test "version is shaped and reports missing metadata" {
  let headers : @http.Headers = Map([
    (@http.CaseInsensitiveString("Authorization"), "Bearer research-token"),
  ])
  let request : @http.Request = {
    meth: @http.Get,
    path: "/api/v1/version",
    headers,
  }
  assert_eq(request.headers.get("Authorization"), Some("Bearer research-token"))
  assert_eq(
    "Bearer research-token".strip_prefix("Bearer ").map(fn(v) { v.to_owned() }),
    Some("research-token"),
  )
  let response = @app.handle_request(test_config(None), request)
  assert_eq(response.status, 200)
  assert_true(response.body.contains("\"stackId\":\"stack-8\""))
  assert_true(response.body.contains("\"releaseChannel\":\"dev\""))
  assert_true(response.body.contains("\"commit\":null"))
  assert_true(response.body.contains("\"agent\":{\"version\":null"))
}

///|
test "unknown route uses problem envelope" {
  let response = @app.handle_request(
    test_config(Some("1c2a06d95")),
    get("/api/v1/nope"),
  )
  assert_eq(response.status, 404)
  assert_true(response.body.contains("\"code\":\"NOT_FOUND\""))
  assert_true(is_uuid_v4_shape(response.request_id))
  assert_true(
    response.body.contains("\"requestId\":\"\{response.request_id}\""),
  )
}

///|
test "problem responses satisfy the shared envelope and do not leak auth" {
  for request in [get("/api/v1/status"), get("/api/v1/nope")] {
    let response = @app.handle_request(test_config(Some("1c2a06d95")), request)
    assert_true(response.status == 401 || response.status == 404)
    assert_eq(response.content_type, "application/problem+json")
    let parsed = @json.parse(response.body, reject_duplicate_keys=true) catch {
      error => abort("problem body is not strict JSON: \{error}")
    }
    let body = parsed.stringify()
    for field in ["type", "title", "status", "code", "requestId"] {
      assert_true(body.contains("\"\{field}\":"))
    }
    assert_true(body.contains("\"requestId\":\"\{response.request_id}\""))
    assert_true(!body.contains("research-token"))
    assert_true(!body.contains("Authorization"))
  }
}
