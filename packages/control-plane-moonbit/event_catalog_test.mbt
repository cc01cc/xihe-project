///|
async test "shared event catalog is structurally consumable" {
  let asyncapi_path = "../../spec/events/asyncapi.json"
  let manifest_path = "../../spec/events/fixtures/manifest.json"
  let asyncapi = @fs.read_file(asyncapi_path).text()
  let manifest = @fs.read_file(manifest_path).text()
  let summary = @app.inspect_event_catalog(asyncapi, manifest)
  assert_true(summary is Some(_))
  let summary = summary.unwrap()
  assert_eq(summary.contract, "event-catalog")
  assert_eq(summary.version, 1)
  assert_eq(summary.channels, 8)
  assert_eq(summary.operations, 8)
  assert_eq(summary.event_types, 8)
  assert_eq(summary.valid_fixtures, 6)
  assert_eq(summary.invalid_fixtures, 4)
  assert_eq(summary.dedupe_cases, 3)
  assert_eq(summary.advice_actions, 1)
  assert_eq(summary.automation_actions, 23)
  assert_eq(summary.active_channels, 7)
  assert_eq(summary.reserved_channels, 1)
}

///|
test "event catalog rejects duplicate keys" {
  let asyncapi = "{\"channels\":{}}"
  let manifest = "{\"contract\":\"event-catalog\",\"contract\":\"event-catalog\",\"version\":1}"
  let summary = @app.inspect_event_catalog(asyncapi, manifest)
  assert_true(summary is None)
}

///|
test "event catalog rejects a wrong contract name" {
  let asyncapi = "{\"channels\":{},\"operations\":{}}"
  let manifest = "{\"contract\":\"other\",\"version\":1}"
  let summary = @app.inspect_event_catalog(asyncapi, manifest)
  assert_true(summary is None)
}

///|
test "event catalog rejects unknown delivery or status" {
  let manifest = "{\"contract\":\"event-catalog\",\"version\":1}"
  let unknown_delivery = "{\"channels\":{\"x\":{\"x-xh-delivery\":\"batch\",\"x-xh-status\":\"active\"}},\"operations\":{}}"
  assert_true(@app.inspect_event_catalog(unknown_delivery, manifest) is None)
  let unknown_status = "{\"channels\":{\"x\":{\"x-xh-delivery\":\"automation\",\"x-xh-status\":\"draft\"}},\"operations\":{}}"
  assert_true(@app.inspect_event_catalog(unknown_status, manifest) is None)
}
