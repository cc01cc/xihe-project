///|
async fn main {
  let fixture = match @env.get_env_var("XH_MOON_CP_EVENT_FIXTURE") {
    Some(value) if value != "" => value
    _ => "../../../spec/events/fixtures/manifest.json"
  }
  let output = match @env.get_env_var("XH_MOON_CP_EVENT_RESULT") {
    Some(value) if value != "" => value
    _ => "conformance/results/event-automation.json"
  }
  let text = @fs.read_file(fixture).text()
  let results = match @app.run_automation_contract(text) {
    Some(value) => value
    None =>
      @app.automation_fixture_failure(
        "shared event-catalog manifest is missing, malformed or has an unsupported version",
      )
  }
  let json = @app.automation_results_json(results)
  @fs.write_file(output, json, create_mode=CreateOrTruncate)
  let mut pass = 0
  let mut skip = 0
  let mut fail = 0
  for result in results {
    if result.status == "PASS" {
      pass += 1
    } else if result.status == "SKIP" {
      skip += 1
    } else {
      fail += 1
    }
  }
  println(
    "event automation total=\{results.length()} pass=\{pass} skip=\{skip} fail=\{fail} result=\{output}",
  )
  if fail > 0 {
    @env.exit(1)
  }
}
