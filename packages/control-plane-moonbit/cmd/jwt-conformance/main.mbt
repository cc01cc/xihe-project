///|
async fn main {
  let fixture = match @env.get_env_var("XH_MOON_CP_JWT_FIXTURE") {
    Some(value) if value != "" => value
    _ => "../../../spec/fixtures/auth-policy/jwt-vectors.json"
  }
  let output = match @env.get_env_var("XH_MOON_CP_JWT_RESULT") {
    Some(value) if value != "" => value
    _ => "conformance/results/jwt-fixtures.json"
  }
  let text = @fs.read_file(fixture).text()
  let results = @app.run_fixture(text)
  let json = @app.results_json(results)
  @fs.write_file(output, json, create_mode=CreateOrTruncate)
  let fail = results
    .iter()
    .filter(fn(result) {
      result.expected != result.actual ||
      (result.expected == "reject" && result.expected_reason != result.reason)
    })
    .count()
  println(
    "jwt fixtures total=\{results.length()} fail=\{fail} result=\{output}",
  )
  if fail > 0 {
    @env.exit(1)
  }
}
