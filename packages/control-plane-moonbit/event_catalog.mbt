///|
pub(all) struct EventCatalogSummary {
  contract : String
  version : Int32
  channels : Int32
  operations : Int32
  event_types : Int32
  valid_fixtures : Int32
  invalid_fixtures : Int32
  dedupe_cases : Int32
  automation_actions : Int32
  advice_actions : Int32
  active_channels : Int32
  reserved_channels : Int32
}

///|
fn event_catalog_array(value : @json.Json) -> Array[@json.Json] {
  match value {
    @json.Json::Array(items) => items
    _ => []
  }
}

///|
fn event_catalog_object(value : @json.Json) -> Map[String, @json.Json]? {
  match value {
    @json.Json::Object(map) => Some(map)
    _ => None
  }
}

///|
fn event_catalog_string(value : @json.Json) -> String? {
  match value {
    @json.Json::String(text) => Some(text)
    _ => None
  }
}

///|
pub fn inspect_event_catalog(
  asyncapi_text : String,
  manifest_text : String,
) -> EventCatalogSummary? {
  let asyncapi = @json.parse(asyncapi_text, reject_duplicate_keys=true) catch {
    _ => return None
  }
  let manifest = @json.parse(manifest_text, reject_duplicate_keys=true) catch {
    _ => return None
  }
  let asyncapi_map = match event_catalog_object(asyncapi) {
    Some(value) => value
    None => return None
  }
  let manifest_map = match event_catalog_object(manifest) {
    Some(value) => value
    None => return None
  }
  let contract = event_catalog_string(
    manifest_map.get_or_default("contract", @json.Json::string("")),
  ).unwrap_or("")
  if contract != "event-catalog" {
    return None
  }
  let version = match
    manifest_map.get_or_default("version", @json.Json::null()) {
    @json.Json::Number(number, ..) => number.to_int()
    _ => return None
  }
  if version != 1 {
    return None
  }
  let channels = event_catalog_object(
    asyncapi_map.get_or_default("channels", @json.Json::object({})),
  )
  let operations = event_catalog_object(
    asyncapi_map.get_or_default("operations", @json.Json::object({})),
  )
  if channels is None || operations is None {
    return None
  }
  let channels_map = channels.unwrap()
  let operations_map = operations.unwrap()
  let mut advice_actions = 0
  let mut automation_actions = 0
  let mut event_types = 0
  let mut active_channels = 0
  let mut reserved_channels = 0
  for channel_pair in channels_map {
    let (_channel_name, channel_json) = channel_pair
    let channel = match event_catalog_object(channel_json) {
      Some(value) => value
      None => return None
    }
    let event_type = event_catalog_string(
      channel.get_or_default("x-xh-event-type", @json.Json::string("")),
    ).unwrap_or("")
    if event_type.length() > 0 {
      event_types = event_types + 1
    }
    let delivery = event_catalog_string(
      channel.get_or_default("x-xh-delivery", @json.Json::string("")),
    ).unwrap_or("")
    let status = event_catalog_string(
      channel.get_or_default("x-xh-status", @json.Json::string("")),
    ).unwrap_or("")
    let action_total = channel_map_strings(channel, "x-xh-actions").length()
    if delivery == "advice" {
      advice_actions = advice_actions + action_total
    } else if delivery == "automation" {
      automation_actions = automation_actions + action_total
    } else {
      return None
    }
    if status == "active" {
      active_channels = active_channels + 1
    } else if status == "reserved" {
      reserved_channels = reserved_channels + 1
    } else {
      return None
    }
  }
  let valid = event_catalog_array(
    manifest_map.get_or_default("valid", @json.Json::array([])),
  )
  let invalid = event_catalog_array(
    manifest_map.get_or_default("invalid", @json.Json::array([])),
  )
  let dedupe = event_catalog_array(
    manifest_map.get_or_default("dedupeCases", @json.Json::array([])),
  )
  Some({
    contract,
    version,
    channels: channels_map.length(),
    operations: operations_map.length(),
    event_types,
    valid_fixtures: valid.length(),
    invalid_fixtures: invalid.length(),
    dedupe_cases: dedupe.length(),
    automation_actions,
    advice_actions,
    active_channels,
    reserved_channels,
  })
}

///|
fn channel_map_strings(
  channel : Map[String, @json.Json],
  key : String,
) -> Array[String] {
  let values = match channel.get(key) {
    Some(@json.Json::Array(items)) => items
    _ => return []
  }
  let result : Array[String] = []
  for item in values {
    match event_catalog_string(item) {
      Some(text) => result.push(text)
      None => ()
    }
  }
  result
}
