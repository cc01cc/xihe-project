///|
pub(all) struct Config {
  token : String
  commit : String?
  version : String
  stack_id : String
  release_channel : String
  started_at : String
}

///|
pub(all) struct Response {
  status : Int32
  reason : String
  content_type : String
  request_id : String
  body : String
  www_authenticate : Bool
}

///|
pub fn Config::new(
  token : String,
  commit : String?,
  version : String,
  stack_id : String,
  release_channel : String,
  started_at : String,
) -> Config {
  { token, commit, version, stack_id, release_channel, started_at, }
}

///|
pub fn format_iso8601(epoch_ms : UInt64) -> String {
  let millis = epoch_ms.reinterpret_as_int64()
  let seconds = millis / 1000L
  let days = seconds / 86400L
  let second_of_day = seconds % 86400L
  let (year, month, day) = civil_from_days(days)
  let hour = second_of_day / 3600L
  let minute = second_of_day % 3600L / 60L
  let second = second_of_day % 60L
  let millisecond = millis % 1000L
  "\{pad(year, 4)}-\{pad(month, 2)}-\{pad(day, 2)}T\{pad(hour, 2)}:\{pad(minute, 2)}:\{pad(second, 2)}.\{pad(millisecond, 3)}Z"
}

///|
fn pad(value : Int64, width : Int32) -> String {
  let mut out = value.to_string()
  while out.length() < width {
    out = "0\{out}"
  }
  out
}

///|
fn request_id_entropy() -> Bytes {
  match @env.rand(16) {
    Some(bytes) if bytes.length() == 16 => bytes
    _ => @env.now().to_be_bytes() + @env.now().to_be_bytes()
  }
}

///|
fn random_uuid_v4() -> String {
  let bytes = request_id_entropy()
  let mut out = ""
  for index in 0..<16 {
    if index == 4 || index == 6 || index == 8 || index == 10 {
      out = "\{out}-"
    }
    let byte = match index {
      6 => ((bytes[index].to_int() & 0x0f) | 0x40).to_byte()
      8 => ((bytes[index].to_int() & 0x3f) | 0x80).to_byte()
      _ => bytes[index]
    }
    out = out + byte.to_hex()
  }
  out
}

///|
fn normalize_request_id(value : String?) -> String {
  match value {
    Some(id) if !id.is_blank() && id.length() <= 128 => id
    _ => random_uuid_v4()
  }
}

///|
fn civil_from_days(days_since_epoch : Int64) -> (Int64, Int64, Int64) {
  let z = days_since_epoch + 719468L
  let era = if z >= 0L { z / 146097L } else { (z - 146096L) / 146097L }
  let day_of_era = z - era * 146097L
  let year_of_era = (
      day_of_era -
      day_of_era / 1460L +
      day_of_era / 36524L -
      day_of_era / 146096L
    ) /
    365L
  let year = year_of_era + era * 400L
  let day_of_year = day_of_era -
    (365L * year_of_era + year_of_era / 4L - year_of_era / 100L)
  let month_prime = (5L * day_of_year + 2L) / 153L
  let day = day_of_year - (153L * month_prime + 2L) / 5L + 1L
  let month = month_prime + (if month_prime < 10L { 3L } else { -9L })
  let adjusted_year = year + (if month <= 2L { 1L } else { 0L })
  (adjusted_year, month, day)
}

///|
pub fn parse_non_negative_int(value : String, fallback : Int32) -> Int32 {
  let parsed = @string.parse_int(value) catch { _ => return fallback }
  if parsed < 0 {
    fallback
  } else {
    parsed.to_int()
  }
}

///|
fn request_id(request : @http.Request) -> String {
  normalize_request_id(request.headers.get("X-Request-Id"))
}

///|
fn path_only(path : String) -> String {
  match path.split_once("?") {
    Some((value, _)) => value.to_owned()
    None => path
  }
}

///|
fn is_bearer_prefix(value : String) -> Bool {
  let chars = value.to_array()
  if chars.length() < 7 {
    return false
  }
  chars[0].to_ascii_lowercase() == 'b' &&
  chars[1].to_ascii_lowercase() == 'e' &&
  chars[2].to_ascii_lowercase() == 'a' &&
  chars[3].to_ascii_lowercase() == 'r' &&
  chars[4].to_ascii_lowercase() == 'e' &&
  chars[5].to_ascii_lowercase() == 'r' &&
  chars[6] == ' '
}

///|
fn authorized(config : Config, request : @http.Request) -> Bool {
  if config.token == "" {
    return false
  }
  match request.headers.get("Authorization") {
    Some(value) =>
      if is_bearer_prefix(value) {
        value[7:].to_owned() == config.token
      } else {
        false
      }
    None => false
  }
}

///|
fn response_json(
  status : Int32,
  reason : String,
  request_id : String,
  body : @json.Json,
) -> Response {
  {
    status,
    reason,
    content_type: "application/json",
    request_id,
    body: body.stringify(),
    www_authenticate: false,
  }
}

///|
fn problem(
  status : Int32,
  reason : String,
  code : String,
  title : String,
  detail : String,
  request_id : String,
  www_authenticate : Bool,
) -> Response {
  let body : @json.Json = {
    "type": @json.Json::string("about:blank"),
    "title": @json.Json::string(title),
    "status": @json.Json::number(status.to_double()),
    "code": @json.Json::string(code),
    "detail": @json.Json::string(detail),
    "requestId": @json.Json::string(request_id),
  }
  {
    status,
    reason,
    content_type: "application/problem+json",
    request_id,
    body: body.stringify(),
    www_authenticate,
  }
}

///|
fn unauthorized(request_id : String) -> Response {
  problem(
    401, "Unauthorized", "AUTHORIZATION_REQUIRED", "Unauthorized", "a valid research bearer token is required",
    request_id, true,
  )
}

///|
pub fn handle_request(config : Config, request : @http.Request) -> Response {
  let id = request_id(request)
  if request.meth != @http.Get {
    return problem(
      405, "Method Not Allowed", "METHOD_NOT_ALLOWED", "Method Not Allowed", "method does not match the OpenAPI route",
      id, false,
    )
  }
  match path_only(request.path) {
    "/api/v1/health" => {
      let body : @json.Json = {
        "status": @json.Json::string("ok"),
        "service": @json.Json::string("xh-moonbit-cp-research"),
        "timestamp": @json.Json::number(@env.now().to_double()),
      }
      response_json(200, "OK", id, body)
    }
    "/api/v1/status" =>
      if !authorized(config, request) {
        unauthorized(id)
      } else {
        let build_detail = match config.commit {
          Some(_) => "system HTTP surface only; no business services loaded"
          None => "system HTTP surface only; build metadata missing"
        }
        let services : Array[@json.Json] = [
          {
            "name": @json.Json::string("MoonBit CP research slice"),
            "key": @json.Json::string("cp"),
            "status": @json.Json::string("up"),
            "responseMs": @json.Json::number(0.0),
            "detail": @json.Json::string(build_detail),
          },
          {
            "name": @json.Json::string("PostgreSQL"),
            "key": @json.Json::string("postgres"),
            "status": @json.Json::string("not_configured"),
          },
          {
            "name": @json.Json::string("Agent"),
            "key": @json.Json::string("agent"),
            "status": @json.Json::string("not_configured"),
          },
          {
            "name": @json.Json::string("Runtime"),
            "key": @json.Json::string("runtime"),
            "status": @json.Json::string("not_configured"),
          },
        ]
        let body : @json.Json = {
          "status": @json.Json::string("degraded"),
          "timestamp": @json.Json::number(@env.now().to_double()),
          "research": @json.Json::boolean(true),
          "services": @json.Json::array(services),
        }
        response_json(200, "OK", id, body)
      }
    "/api/v1/version" =>
      if !authorized(config, request) {
        unauthorized(id)
      } else {
        let commit_value = match config.commit {
          Some(value) => @json.Json::string(value)
          None => @json.Json::null()
        }
        let cp : @json.Json = {
          "version": @json.Json::string(config.version),
          "commit": commit_value,
        }
        let agent : @json.Json = {
          "version": @json.Json::null(),
          "commit": @json.Json::null(),
          "framework": @json.Json::null(),
        }
        let runtime : @json.Json = {
          "version": @json.Json::null(),
          "commit": @json.Json::null(),
        }
        let modules : @json.Json = {
          "cp": cp,
          "agent": agent,
          "runtime": runtime,
        }
        let body : @json.Json = {
          "stackId": @json.Json::string(config.stack_id),
          "releaseChannel": @json.Json::string(config.release_channel),
          "startedAt": @json.Json::string(config.started_at),
          "commit": commit_value,
          "modules": modules,
        }
        response_json(200, "OK", id, body)
      }
    _ =>
      problem(
        404, "Not Found", "NOT_FOUND", "Not Found", "route is not part of this research slice",
        id, false,
      )
  }
}

///|
pub async fn serve(
  config : Config,
  address : String,
  max_requests : Int32,
) -> Unit {
  let server = @http.Server(@socket.Addr::parse(address))
  defer server.close()
  let mut served = 0
  while max_requests <= 0 || served < max_requests {
    let (conn, _) = server.accept()
    let request = conn.read_request()
    let response = handle_request(config, request)
    let headers : @http.Headers = {
      "Content-Type": response.content_type,
      "X-Request-Id": response.request_id,
    }
    if response.www_authenticate {
      headers["WWW-Authenticate"] = "Bearer"
    }
    conn.send_response(response.status, response.reason, extra_headers=headers)
    conn.write(response.body)
    conn.end_response()
    conn.close()
    served += 1
  }
}
