///|
pub(all) enum JwtKind {
  Access
  Refresh
}

///|
#derive(Eq, Debug)
pub(all) enum JwtVerdict {
  Accept
  Reject(String)
}

///|
pub(all) struct JwtUser {
  exists : Bool
  status : String
  deleted : Bool
  token_version : Int32
  session_version : Int32
}

///|
pub(all) struct JwtCaseResult {
  id : String
  category : String
  expected : String
  actual : String
  expected_reason : String
  reason : String
  known_gap_id : String
}

///|
fn case_matches(result : JwtCaseResult) -> Bool {
  result.expected == result.actual &&
  (result.expected == "accept" || result.expected_reason == result.reason)
}

///|
pub fn case_status(result : JwtCaseResult) -> String {
  if !case_matches(result) {
    "FAIL"
  } else if result.known_gap_id != "" {
    "KNOWN_GAP"
  } else {
    "PASS"
  }
}

///|
fn json_string(value : @json.Json) -> String? {
  match value {
    @json.Json::String(text) => Some(text)
    _ => None
  }
}

///|
fn json_number(value : @json.Json) -> Int64? {
  match value {
    @json.Json::Number(number, ..) => Some(number.to_int64())
    _ => None
  }
}

///|
fn json_bool(value : @json.Json) -> Bool? {
  match value {
    @json.Json::True => Some(true)
    @json.Json::False => Some(false)
    _ => None
  }
}

///|
pub fn base64url_encode(bytes : Bytes) -> String {
  let padded = @base64.url_encode2str(bytes.to_fixedarray())
  padded.trim_end(chars="=").to_owned()
}

///|
pub fn base64url_decode(value : String) -> Bytes? {
  let decoded = @base64.url_decode2bytes(value, no_padding=true) catch {
    _ => return None
  }
  Some(decoded)
}

///|
pub fn hmac_sha256(key : String, message : String) -> Bytes {
  let encoded = @sha256.gen_hmac(@utf8.encode(message), @utf8.encode(key))
  let decoded = @base64.url_decode2bytes(encoded) catch {
    _ => return Bytes::make(0, b'\x00')
  }
  decoded
}

///|
pub fn sign_hs256(header : String, payload : String, key : String) -> String {
  let signing_input = "\{header}.\{payload}"
  base64url_encode(hmac_sha256(key, signing_input))
}

///|
pub fn sign_hs256_json_parts(
  header : @json.Json,
  payload : @json.Json,
  key : String,
) -> String {
  let header_text = base64url_encode(json_utf8(header.stringify()))
  let payload_text = base64url_encode(json_utf8(payload.stringify()))
  sign_hs256(header_text, payload_text, key)
}

///|
fn json_utf8(value : String) -> Bytes {
  @utf8.encode(value)
}

///|
pub fn decode_json_part(part : String) -> @json.Json? {
  match base64url_decode(part) {
    Some(bytes) => {
      let text = @utf8.decode(bytes) catch { _ => return None }
      let parsed = @json.parse(text, reject_duplicate_keys=true) catch {
        _ => return None
      }
      Some(parsed)
    }
    None => None
  }
}

///|
pub fn split_jwt(token : String) -> (String, String, String)? {
  let parts = token.split(".").to_array()
  if parts.length() != 3 {
    return None
  }
  Some((parts[0].to_owned(), parts[1].to_owned(), parts[2].to_owned()))
}

///|
fn equal_bytes(left : Bytes, right : Bytes) -> Bool {
  if left.length() != right.length() {
    return false
  }
  let mut index = 0
  while index < left.length() {
    if left[index] != right[index] {
      return false
    }
    index += 1
  }
  true
}

///|
fn now_seconds() -> Int64 {
  (@env.now() / 1000UL).reinterpret_as_int64()
}

///|
fn eval_clock(fixed_epoch_second : Int64, fixed : Bool) -> Int64 {
  if fixed {
    fixed_epoch_second
  } else {
    now_seconds()
  }
}

///|
fn number_claim(payload : @json.Json, name : String) -> Int64? {
  match payload {
    @json.Json::Object(map) =>
      match map.get(name) {
        Some(value) => json_number(value)
        None => None
      }
    _ => None
  }
}

///|
fn has_claim(payload : @json.Json, name : String) -> Bool {
  match payload {
    @json.Json::Object(map) => map.contains(name)
    _ => false
  }
}

///|
fn uuid_like(value : String) -> Bool {
  if value.length() != 36 {
    return false
  }
  let chars = value.to_array()
  for index, char in chars {
    let ok = if index == 8 || index == 13 || index == 18 || index == 23 {
      char == '-'
    } else {
      (char >= '0' && char <= '9') ||
      (char >= 'a' && char <= 'f') ||
      (char >= 'A' && char <= 'F')
    }
    if !ok {
      return false
    }
  }
  true
}

///|
pub fn evaluate_token(
  kind : JwtKind,
  token : String,
  access_key : String,
  refresh_key : String,
  user : JwtUser,
  clock_second : Int64,
) -> JwtVerdict {
  let parts = match split_jwt(token) {
    Some(value) => value
    None => return Reject("malformed")
  }
  let (header_part, payload_part, signature_part) = parts
  let header = match decode_json_part(header_part) {
    Some(value) => value
    None => return Reject("malformed-header")
  }
  let algorithm = match header {
    @json.Json::Object(map) =>
      match map.get("alg") {
        Some(value) =>
          match json_string(value) {
            Some(text) => text
            None => return Reject("algorithm-not-string")
          }
        None => return Reject("algorithm-missing")
      }
    _ => return Reject("malformed-header")
  }
  if algorithm != "HS256" {
    return Reject(
      if algorithm == "none" {
        "algorithm-none"
      } else {
        "algorithm-mismatch"
      },
    )
  }
  let key = match kind {
    Access => access_key
    Refresh => refresh_key
  }
  let expected_signature = base64url_decode(
    sign_hs256(header_part, payload_part, key),
  )
  let actual_signature = match base64url_decode(signature_part) {
    Some(value) => value
    None => return Reject("signature-not-base64url")
  }
  match expected_signature {
    Some(expected) if equal_bytes(expected, actual_signature) => ()
    _ =>
      return Reject(
        match kind {
          Access => "invalid-signature"
          Refresh => "invalid-refresh-signature"
        },
      )
  }
  let payload = match decode_json_part(payload_part) {
    Some(value) => value
    None => return Reject("malformed-payload")
  }
  let exp = number_claim(payload, "exp")
  if has_claim(payload, "exp") && exp is None {
    return Reject("exp-not-number")
  }
  match exp {
    Some(value) if clock_second > value => return Reject("expired")
    _ => ()
  }
  let nbf = number_claim(payload, "nbf")
  if has_claim(payload, "nbf") && nbf is None {
    return Reject("nbf-not-number")
  }
  match nbf {
    Some(value) if clock_second < value => return Reject("not-yet-valid")
    _ => ()
  }
  let subject = match payload {
    @json.Json::Object(map) =>
      match map.get("sub") {
        Some(value) => json_string(value)
        None => None
      }
    _ => None
  }
  match subject {
    Some(value) => if !uuid_like(value) { return Reject("non-uuid-subject") }
    None => return Reject("non-uuid-subject")
  }
  if !user.exists {
    return Reject("unknown-subject")
  }
  if user.status != "ACTIVE" || user.deleted {
    return Reject("account-not-active")
  }
  match kind {
    Access =>
      match number_claim(payload, "tv") {
        Some(value) if value == user.token_version.to_int64() => Accept
        Some(_) => Reject("token-version-mismatch")
        None => Reject("token-version-missing")
      }
    Refresh => {
      let token_type = match payload {
        @json.Json::Object(map) =>
          match map.get("type") {
            Some(value) => json_string(value)
            None => None
          }
        _ => None
      }
      if token_type != Some("refresh") {
        return Reject("type-not-refresh")
      }
      match number_claim(payload, "sv") {
        Some(value) if value == user.session_version.to_int64() => Accept
        Some(_) => Reject("session-version-mismatch")
        None => Reject("session-version-missing")
      }
    }
  }
}

///|
fn add_claim(
  parts : Array[String],
  claims : @json.Json,
  name : String,
  json_name : String,
) -> Unit {
  match claims {
    @json.Json::Object(map) =>
      match map.get(name) {
        Some(@json.Json::String(value)) =>
          parts.push("\"\{json_name}\":\"\{value}\"")
        Some(@json.Json::Number(value, ..)) =>
          parts.push("\"\{json_name}\":\{value.to_int()}")
        Some(_) => ()
        None => ()
      }
    _ => ()
  }
}

///|
pub fn create_token(
  claims : @json.Json,
  algorithm : String,
  key : String,
  clock_second : Int64,
) -> String {
  let header_text = if algorithm == "none" {
    "{\"alg\":\"none\",\"typ\":\"JWT\"}"
  } else {
    "{\"alg\":\"\{algorithm}\",\"typ\":\"JWT\"}"
  }
  let parts : Array[String] = []
  add_claim(parts, claims, "sub", "sub")
  add_claim(parts, claims, "email", "email")
  add_claim(parts, claims, "role", "role")
  add_claim(parts, claims, "tv", "tv")
  add_claim(parts, claims, "sv", "sv")
  add_claim(parts, claims, "type", "type")
  add_claim(parts, claims, "iss", "iss")
  add_claim(parts, claims, "aud", "aud")
  add_claim(parts, claims, "workspace_id", "workspace_id")
  let time_claim = fn(offset_name : String, json_name : String) {
    match claims {
      @json.Json::Object(map) =>
        match map.get(offset_name) {
          Some(@json.Json::Number(value, ..)) =>
            parts.push(
              "\"\{json_name}\":\{(clock_second + value.to_int64()).to_string()}",
            )
          Some(_) => ()
          None => ()
        }
      _ => ()
    }
  }
  time_claim("iatOffsetSeconds", "iat")
  time_claim("nbfOffsetSeconds", "nbf")
  time_claim("expOffsetSeconds", "exp")
  let payload_text = "{\{join_string(parts, ",")}}"
  let header_part = base64url_encode(json_utf8(header_text))
  let payload_part = base64url_encode(json_utf8(payload_text))
  if algorithm == "none" {
    "\{header_part}.\{payload_part}."
  } else if algorithm == "HS256" {
    "\{header_part}.\{payload_part}.\{sign_hs256(header_part, payload_part, key)}"
  } else {
    "\{header_part}.\{payload_part}.\{base64url_encode(Bytes::make(64, Byte::default()))}"
  }
}

///|
fn join_string(parts : Array[String], separator : String) -> String {
  let mut result = ""
  for index, part in parts {
    if index > 0 {
      result = result + separator
    }
    result = result + part
  }
  result
}

///|
fn case_user(value : @json.Json) -> JwtUser {
  match value {
    @json.Json::Object(map) =>
      {
        exists: json_bool(
          map.get_or_default("exists", @json.Json::boolean(false)),
        ).unwrap_or(false),
        status: json_string(
          map.get_or_default("status", @json.Json::string("ACTIVE")),
        ).unwrap_or("ACTIVE"),
        deleted: json_bool(
          map.get_or_default("deleted", @json.Json::boolean(false)),
        ).unwrap_or(false),
        token_version: json_number(
          map.get_or_default("tokenVersion", @json.Json::number(0.0)),
        )
        .unwrap_or(0L)
        .to_int(),
        session_version: json_number(
          map.get_or_default("sessionVersion", @json.Json::number(0.0)),
        )
        .unwrap_or(0L)
        .to_int(),
      }
    _ =>
      {
        exists: false,
        status: "ACTIVE",
        deleted: false,
        token_version: 0,
        session_version: 0,
      }
  }
}

///|
fn key_for(name : String, access_key : String, refresh_key : String) -> String {
  match name {
    "access_hmac_sha256" => access_key
    "wrong_access_hmac_sha256" => "fedcba9876543210fedcba9876543210"
    "wrong_alg_hmac_sha512" =>
      "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
    "refresh_hmac_sha256" => refresh_key
    _ => ""
  }
}

///|
pub fn run_fixture(fixture_text : String) -> Array[JwtCaseResult] {
  let root = @json.parse(fixture_text, reject_duplicate_keys=true) catch {
    _ => return []
  }
  let access_key = match root {
    @json.Json::Object(map) =>
      match map.get("testKeys") {
        Some(@json.Json::Object(keys)) =>
          json_string(
            keys.get_or_default("access_hmac_sha256", @json.Json::string("")),
          ).unwrap_or("")
        _ => ""
      }
    _ => ""
  }
  let refresh_key = "\{access_key}-refresh"
  let fixed_clock = match root {
    @json.Json::Object(map) =>
      match map.get("evaluationClock") {
        Some(@json.Json::Object(clock)) =>
          json_number(
            clock.get_or_default("epochSecond", @json.Json::number(0.0)),
          ).unwrap_or(0L)
        _ => 0
      }
    _ => 0
  }
  let cases = match root {
    @json.Json::Object(map) =>
      match map.get("cases") {
        Some(@json.Json::Array(items)) => items
        _ => []
      }
    _ => []
  }
  let results : Array[JwtCaseResult] = []
  for item in cases {
    let case = match item {
      @json.Json::Object(map) => map
      _ => continue
    }
    let id = json_string(case.get_or_default("id", @json.Json::string(""))).unwrap_or(
      "",
    )
    let category = json_string(
      case.get_or_default("category", @json.Json::string("")),
    ).unwrap_or("")
    let kind = match
      json_string(case.get_or_default("kind", @json.Json::string(""))) {
      Some("refresh") => Refresh
      _ => Access
    }
    let expected = json_string(
      case.get_or_default("expect", @json.Json::string("")),
    ).unwrap_or("")
    let expected_reason = json_string(
      case.get_or_default("reason", @json.Json::string("")),
    ).unwrap_or("")
    let algorithm = json_string(
      case.get_or_default("algorithm", @json.Json::string("HS256")),
    ).unwrap_or("HS256")
    let time_mode = json_string(
      case.get_or_default("timeMode", @json.Json::string("relative")),
    ).unwrap_or("relative")
    let clock = eval_clock(fixed_clock, time_mode == "fixed")
    let user = case_user(case.get_or_default("user", @json.Json::null()))
    let signing_key_name = json_string(
      case.get_or_default("signingKey", @json.Json::string("")),
    ).unwrap_or("")
    let signing_key = if signing_key_name == "" {
      match kind {
        Access => access_key
        Refresh => refresh_key
      }
    } else {
      key_for(signing_key_name, access_key, refresh_key)
    }
    let token = match case.get("tokenLiteral") {
      Some(@json.Json::String(literal)) => literal
      _ =>
        create_token(
          case.get_or_default("claims", @json.Json::null()),
          algorithm,
          signing_key,
          clock,
        )
    }
    let verdict = evaluate_token(
      kind, token, access_key, refresh_key, user, clock,
    )
    let actual = match verdict {
      Accept => "accept"
      Reject(_) => "reject"
    }
    let reason = match verdict {
      Accept => "accept"
      Reject(value) => value
    }
    let known_gap_id = json_string(
      case.get_or_default("gapId", @json.Json::string("")),
    ).unwrap_or("")
    results.push({
      id,
      category,
      expected,
      actual,
      expected_reason,
      reason,
      known_gap_id,
    })
  }
  results
}

///|
pub fn results_json(results : Array[JwtCaseResult]) -> String {
  let total = results.length()
  let pass = results
    .iter()
    .filter(fn(result) { case_status(result) == "PASS" })
    .count()
  let known_gap = results
    .iter()
    .filter(fn(result) { case_status(result) == "KNOWN_GAP" })
    .count()
  let fail = results
    .iter()
    .filter(fn(result) { case_status(result) == "FAIL" })
    .count()
  let cases : Array[@json.Json] = []
  for result in results {
    cases.push({
      "id": @json.Json::string(result.id),
      "category": @json.Json::string(result.category),
      "expected": @json.Json::string(result.expected),
      "actual": @json.Json::string(result.actual),
      "reason": @json.Json::string(result.reason),
      "expectedReason": @json.Json::string(result.expected_reason),
      "knownGapId": @json.Json::string(result.known_gap_id),
      "status": @json.Json::string(case_status(result)),
    })
  }
  let body : @json.Json = {
    "contract": @json.Json::string("auth-policy/jwt"),
    "research": @json.Json::boolean(true),
    "implementation": @json.Json::string("moonbit"),
    "total": @json.Json::number(total.to_double()),
    "pass": @json.Json::number(pass.to_double()),
    "knownGap": @json.Json::number(known_gap.to_double()),
    "fail": @json.Json::number(fail.to_double()),
    "cases": @json.Json::array(cases),
  }
  body.stringify()
}
